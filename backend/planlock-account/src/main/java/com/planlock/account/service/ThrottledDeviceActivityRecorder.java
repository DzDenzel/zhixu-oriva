package com.planlock.account.service;

import com.planlock.account.mapper.DeviceMapper;
import com.planlock.common.auth.DeviceActivityRecorder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基于有界并发缓存的设备活跃节流记录器：按 {@code (userId, deviceId)} 隔离，
 * 同一属主与设备每 60 秒至多执行一次 {@code last_online_at} 更新；满载且无过期条目时跳过新设备本轮采样。
 */
@Slf4j
@Component
public class ThrottledDeviceActivityRecorder implements DeviceActivityRecorder {

    static final Duration THROTTLE_WINDOW = Duration.ofSeconds(60);
    static final int MAX_CACHE_SIZE = 10_000;

    record DeviceKey(long userId, long deviceId) {
    }

    private final DeviceMapper deviceMapper;
    private final Clock clock;
    private final ConcurrentHashMap<DeviceKey, Instant> lastTouched = new ConcurrentHashMap<>();
    private final Object admissionLock = new Object();
    private final AtomicInteger pruneScans = new AtomicInteger(0);
    private Instant nextPruneAllowedAt = Instant.MIN;

    @Autowired
    public ThrottledDeviceActivityRecorder(DeviceMapper deviceMapper) {
        this(deviceMapper, Clock.systemDefaultZone());
    }

    ThrottledDeviceActivityRecorder(DeviceMapper deviceMapper, Clock clock) {
        this.deviceMapper = deviceMapper;
        this.clock = clock;
    }

    @Override
    public void recordActivity(Long userId, Long deviceId) {
        if (userId == null || deviceId == null) {
            return;
        }
        DeviceKey key = new DeviceKey(userId, deviceId);
        Instant now = clock.instant();
        Instant cutoff = now.minus(THROTTLE_WINDOW);

        boolean[] handledExisting = {false};
        boolean[] shouldTouch = {false};
        lastTouched.computeIfPresent(key, (k, prev) -> {
            handledExisting[0] = true;
            if (!prev.isAfter(cutoff)) {
                shouldTouch[0] = true;
                return now;
            }
            return prev;
        });

        if (!handledExisting[0]) {
            synchronized (admissionLock) {
                if (!lastTouched.containsKey(key)
                        && lastTouched.size() >= MAX_CACHE_SIZE
                        && !now.isBefore(nextPruneAllowedAt)) {
                    pruneScans.incrementAndGet();
                    lastTouched.entrySet().removeIf(entry -> !entry.getValue().isAfter(cutoff));
                    nextPruneAllowedAt = now.plusSeconds(1);
                }
                lastTouched.compute(key, (k, prev) -> {
                    if (prev != null) {
                        if (!prev.isAfter(cutoff)) {
                            shouldTouch[0] = true;
                            return now;
                        }
                        return prev;
                    }
                    if (lastTouched.size() < MAX_CACHE_SIZE) {
                        shouldTouch[0] = true;
                        return now;
                    }
                    return null;
                });
            }
        }

        if (shouldTouch[0]) {
            try {
                int touched = deviceMapper.touch(deviceId, userId, LocalDateTime.ofInstant(now, clock.getZone()));
                if (touched <= 0) {
                    lastTouched.remove(key, now);
                }
            } catch (RuntimeException ex) {
                lastTouched.remove(key, now);
                log.warn("Failed to touch device activity: userId={}, deviceId={}, exception={}",
                        userId, deviceId, ex.getClass().getSimpleName());
            }
        }
    }

    /**
     * 解绑设备时主动移除对应属主与设备的节流缓存键，防止历史记录残留。
     */
    public void evict(Long userId, Long deviceId) {
        if (userId != null && deviceId != null) {
            lastTouched.remove(new DeviceKey(userId, deviceId));
        }
    }

    int cacheSize() {
        return lastTouched.size();
    }

    int pruneScanCount() {
        return pruneScans.get();
    }
}
