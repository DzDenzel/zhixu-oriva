package com.planlock.account.service;

import com.planlock.account.mapper.DeviceMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * ThrottledDeviceActivityRecorder 单元测试：覆盖 60s 节流窗口、属主隔离、零行更新、
 * 并发有界准入（不溢出且不提前淘汰活跃键）、满载扫描节流与解绑剔除。
 */
@ExtendWith(MockitoExtension.class)
class ThrottledDeviceActivityRecorderTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Mock
    private DeviceMapper deviceMapper;

    @Test
    void throttlesSameOwnerAndDeviceWithinSixtySecondsAndAllowsTouchAtBoundary() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T16:30:00Z"));
        Clock clock = new MutableClock(now, ZONE);
        when(deviceMapper.touch(any(), any(), any())).thenReturn(1);
        ThrottledDeviceActivityRecorder recorder = new ThrottledDeviceActivityRecorder(deviceMapper, clock);

        recorder.recordActivity(10L, 100L);
        now.set(now.get().plusSeconds(30));
        recorder.recordActivity(10L, 100L);
        now.set(now.get().plusSeconds(29));
        recorder.recordActivity(10L, 100L);

        verify(deviceMapper, times(1)).touch(eq(100L), eq(10L), any(LocalDateTime.class));

        // 到达 60s 边界时再次触发刷新
        now.set(now.get().plusSeconds(1));
        recorder.recordActivity(10L, 100L);
        verify(deviceMapper, times(2)).touch(eq(100L), eq(10L), any(LocalDateTime.class));

        // 不同设备独立计时
        recorder.recordActivity(10L, 200L);
        verify(deviceMapper, times(1)).touch(eq(200L), eq(10L), any(LocalDateTime.class));
    }

    @Test
    void zeroRowTouchUnderOldOwnerNeverSuppressesNewOwnerAndRetriesOnFailure() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T16:30:00Z"));
        ThrottledDeviceActivityRecorder recorder = new ThrottledDeviceActivityRecorder(deviceMapper, new MutableClock(now, ZONE));

        recorder.recordActivity(null, 100L);
        recorder.recordActivity(10L, null);
        verifyNoInteractions(deviceMapper);

        // 旧属主 10L 针对设备 100L 更新 0 行（例如已转绑给 20L）：既不占住缓存，也绝不抑制新属主 20L
        when(deviceMapper.touch(eq(100L), eq(10L), any(LocalDateTime.class))).thenReturn(0);
        when(deviceMapper.touch(eq(100L), eq(20L), any(LocalDateTime.class))).thenReturn(1);

        recorder.recordActivity(10L, 100L);
        assertThat(recorder.cacheSize()).isZero();
        recorder.recordActivity(20L, 100L);
        assertThat(recorder.cacheSize()).isEqualTo(1);
        verify(deviceMapper, times(1)).touch(eq(100L), eq(20L), any(LocalDateTime.class));

        // 异常后回滚该键以便后续重试
        doThrow(new RuntimeException("jdbc:mysql://secret-host/db timeout"))
                .doReturn(1)
                .when(deviceMapper).touch(eq(300L), eq(30L), any(LocalDateTime.class));

        recorder.recordActivity(30L, 300L);
        assertThat(recorder.cacheSize()).isEqualTo(1);

        recorder.recordActivity(30L, 300L);
        verify(deviceMapper, times(2)).touch(eq(300L), eq(30L), any(LocalDateTime.class));
        assertThat(recorder.cacheSize()).isEqualTo(2);
    }

    @Test
    void evictByOwnerAndDeviceClearsOnlyTargetOwnerEntry() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T16:30:00Z"));
        when(deviceMapper.touch(any(), any(), any())).thenReturn(1);
        ThrottledDeviceActivityRecorder recorder = new ThrottledDeviceActivityRecorder(deviceMapper, new MutableClock(now, ZONE));

        recorder.recordActivity(1L, 77L);
        recorder.recordActivity(1L, 77L);
        verify(deviceMapper, times(1)).touch(eq(77L), eq(1L), any(LocalDateTime.class));

        // 传入错误 userId 不会误清真实属主的节流状态
        recorder.evict(999L, 77L);
        recorder.recordActivity(1L, 77L);
        verify(deviceMapper, times(1)).touch(eq(77L), eq(1L), any(LocalDateTime.class));

        recorder.evict(1L, 77L);
        recorder.recordActivity(1L, 77L);
        verify(deviceMapper, times(2)).touch(eq(77L), eq(1L), any(LocalDateTime.class));
    }

    @Test
    void concurrentLoadStrictlyBoundsCacheDropsOverflowWithoutEvictingLiveKeysAndAvoidsRepeatedFullScans()
            throws Exception {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T16:30:00Z"));
        AtomicInteger activeKeyTouches = new AtomicInteger(0);
        when(deviceMapper.touch(any(), any(), any())).thenAnswer(inv -> {
            long did = inv.getArgument(0);
            if (did == 1L) {
                activeKeyTouches.incrementAndGet();
            }
            return 1;
        });
        ThrottledDeviceActivityRecorder recorder = new ThrottledDeviceActivityRecorder(deviceMapper, new MutableClock(now, ZONE));

        // 1. 先打满 10,000 个仍在 60s 窗口内的活跃设备（包含重点观测设备 1L）
        for (long d = 1; d <= ThrottledDeviceActivityRecorder.MAX_CACHE_SIZE; d++) {
            recorder.recordActivity(1L, d);
        }
        assertThat(recorder.cacheSize()).isEqualTo(ThrottledDeviceActivityRecorder.MAX_CACHE_SIZE);
        assertThat(activeKeyTouches.get()).isEqualTo(1);

        // 2. 同一窗口内并发涌入大量新设备 + 高频重复命中活跃设备 1L：
        //    - 容量严守 <= 10,000
        //    - 活跃设备 1L 绝不被挤出（仍保持总计 1 次写库）
        //    - 同一秒内满载拒绝仅执行 1 次全表过期扫描
        int threads = 8;
        int perThreadOverflow = 250;
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThreadOverflow; i++) {
                        recorder.recordActivity(1L, 1L);
                        recorder.recordActivity(2L, 100_000L + (long) tid * perThreadOverflow + i);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        }

        assertThat(recorder.cacheSize()).isEqualTo(ThrottledDeviceActivityRecorder.MAX_CACHE_SIZE);
        assertThat(activeKeyTouches.get()).isEqualTo(1);
        assertThat(recorder.pruneScanCount()).isEqualTo(1);

        // 3. 超过 60s 过期后，全量旧键均可清理腾位，新设备与活跃设备均可重新写入
        now.set(now.get().plusSeconds(61));
        recorder.recordActivity(2L, 999_999L);
        assertThat(recorder.cacheSize()).isEqualTo(1);
        verify(deviceMapper, times(1)).touch(eq(999_999L), eq(2L), any(LocalDateTime.class));
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> instant;
        private final ZoneId zone;

        private MutableClock(AtomicReference<Instant> instant, ZoneId zone) {
            this.instant = instant;
            this.zone = zone;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(instant, zone);
        }

        @Override
        public Instant instant() {
            return instant.get();
        }
    }
}
