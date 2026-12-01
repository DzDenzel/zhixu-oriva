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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * ThrottledDeviceActivityRecorder 单元测试：覆盖 60s 节流窗口、独立设备隔离、解绑剔除、有界淘汰与异常降级。
 */
@ExtendWith(MockitoExtension.class)
class ThrottledDeviceActivityRecorderTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Mock
    private DeviceMapper deviceMapper;

    @Test
    void throttlesSameDeviceWithinSixtySecondsAndAllowsTouchAtBoundary() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T16:30:00Z"));
        Clock clock = new MutableClock(now, ZONE);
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
    void ignoresNullIdsAndRetriesAfterDatabaseFailure() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T16:30:00Z"));
        ThrottledDeviceActivityRecorder recorder = new ThrottledDeviceActivityRecorder(deviceMapper, new MutableClock(now, ZONE));

        recorder.recordActivity(null, 100L);
        recorder.recordActivity(10L, null);
        verifyNoInteractions(deviceMapper);

        doThrow(new RuntimeException("db timeout"))
                .doReturn(1)
                .when(deviceMapper).touch(eq(100L), eq(10L), any(LocalDateTime.class));

        recorder.recordActivity(10L, 100L);
        assertThat(recorder.cacheSize()).isZero();

        recorder.recordActivity(10L, 100L);
        verify(deviceMapper, times(2)).touch(eq(100L), eq(10L), any(LocalDateTime.class));
        assertThat(recorder.cacheSize()).isEqualTo(1);
    }

    @Test
    void evictRemovesDeviceAndCacheStaysBoundedAboveTenThousandEntries() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T16:30:00Z"));
        ThrottledDeviceActivityRecorder recorder = new ThrottledDeviceActivityRecorder(deviceMapper, new MutableClock(now, ZONE));

        recorder.recordActivity(1L, 77L);
        recorder.recordActivity(1L, 77L);
        verify(deviceMapper, times(1)).touch(eq(77L), eq(1L), any(LocalDateTime.class));

        recorder.evict(77L);
        recorder.recordActivity(1L, 77L);
        verify(deviceMapper, times(2)).touch(eq(77L), eq(1L), any(LocalDateTime.class));

        for (long i = 1; i <= ThrottledDeviceActivityRecorder.MAX_CACHE_SIZE + 250; i++) {
            recorder.recordActivity(1L, 10_000L + i);
        }
        assertThat(recorder.cacheSize()).isLessThanOrEqualTo(ThrottledDeviceActivityRecorder.MAX_CACHE_SIZE);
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
