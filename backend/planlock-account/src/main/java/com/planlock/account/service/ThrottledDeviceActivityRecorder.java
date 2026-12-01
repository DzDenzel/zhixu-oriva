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
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 基于有界并发缓存的设备活跃节流记录器：同一设备每 60 秒至多执行一次 {@code last_online_at} 更新。
 */
@Slf4j
@Component
public class ThrottledDeviceActivityRecorder implements DeviceActivityRecorder {

    static final Duration THROTTLE_WINDOW = Duration.ofSeconds(60);
    static final int MAX_CACHE_SIZE = 10_000;

    private final DeviceMapper deviceMapper;
    private final Clock clock;
    private final ConcurrentHashMap<Long, Instant> lastTouched = new ConcurrentHashMap<>();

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
        Instant now = clock.instant();
        Instant cutoff = now.minus(THROTTLE_WINDOW);
        if (lastTouched.size() >= MAX_CACHE_SIZE && !lastTouched.containsKey(deviceId)) {
            pruneStaleEntries(cutoff);
        }
        boolean[] shouldTouch = {false};
        lastTouched.compute(deviceId, (id, prev) -> {
            if (prev == null || !prev.isAfter(cutoff)) {
                shouldTouch[0] = true;
                return now;
            }
            return prev;
        });
        if (shouldTouch[0]) {
            try {
                deviceMapper.touch(deviceId, userId, LocalDateTime.ofInstant(now, clock.getZone()));
            } catch (RuntimeException ex) {
                lastTouched.remove(deviceId, now);
                log.warn("Failed to touch device activity: userId={}, deviceId={}", userId, deviceId, ex);
            }
        }
    }

    /**
     * 解绑设备时主动移除对应节流缓存键，防止历史记录残留或误抑制同 ID 复用。
     */
    public void evict(Long deviceId) {
        if (deviceId != null) {
            lastTouched.remove(deviceId);
        }
    }

    int cacheSize() {
        return lastTouched.size();
    }

    private void pruneStaleEntries(Instant cutoff) {
        lastTouched.entrySet().removeIf(entry -> !entry.getValue().isAfter(cutoff));
        if (lastTouched.size() >= MAX_CACHE_SIZE) {
            int toRemove = lastTouched.size() - MAX_CACHE_SIZE + 1;
            Iterator<Map.Entry<Long, Instant>> iterator = lastTouched.entrySet().iterator();
            while (toRemove > 0 && iterator.hasNext()) {
                iterator.next();
                iterator.remove();
                toRemove--;
            }
        }
    }
}
