package com.oriva.app.sse;

import com.oriva.common.auth.DevicePresenceChecker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongConsumer;

/**
 * 跨节点原子 SSE 连接租约与配额管理器（Redis Lua ZSET + 单机 {@link AtomicLeaseRegistry} 回退）。
 */
@Component
public class SseLeaseManager implements DevicePresenceChecker {

    private static final Logger log = LoggerFactory.getLogger(SseLeaseManager.class);

    public static final long LEASE_TTL_MS = 60_000L;
    public static final int MAX_APR_PER_USER = 3;
    public static final int MAX_PER_APR_REQUEST = 2;
    public static final int MAX_TOTAL_PER_USER = 16;
    public static final int MAX_FULL_PER_DEVICE = 3;

    private static final String KEY_APR_PREFIX = "oriva:sse:conn:apr:";
    private static final String KEY_USER_PREFIX = "oriva:sse:conn:user:";
    private static final String KEY_DEV_PREFIX = "oriva:sse:conn:dev:";
    private static final String KEY_PRESENCE_PREFIX = "oriva:sse:presence:";

    private static final DefaultRedisScript<List> ACQUIRE_PENDING_SCRIPT = new DefaultRedisScript<>("""
            local aprKey = KEYS[1]
            local userKey = KEYS[2]
            local nowMs = tonumber(ARGV[1])
            local cutoff = nowMs - tonumber(ARGV[2])
            local member = ARGV[3]
            local aprPrefix = ARGV[4]
            local maxAprUser = tonumber(ARGV[5])
            local maxPerApr = tonumber(ARGV[6])
            local maxUser = tonumber(ARGV[7])
            local ttlSec = tonumber(ARGV[8])

            redis.call('ZREMRANGEBYSCORE', aprKey, '-inf', cutoff)
            redis.call('ZREMRANGEBYSCORE', userKey, '-inf', cutoff)

            if redis.call('ZCARD', aprKey) >= maxAprUser then
                return {'DENY', ''}
            end
            local aprMembers = redis.call('ZRANGE', aprKey, 0, -1)
            local sameAprCount = 0
            for _, m in ipairs(aprMembers) do
                if string.sub(m, 1, #aprPrefix) == aprPrefix then
                    sameAprCount = sameAprCount + 1
                end
            end
            if sameAprCount >= maxPerApr then
                return {'DENY', ''}
            end
            if redis.call('ZCARD', userKey) >= maxUser then
                return {'DENY', ''}
            end

            redis.call('ZADD', aprKey, nowMs, member)
            redis.call('EXPIRE', aprKey, ttlSec)
            redis.call('ZADD', userKey, nowMs, member)
            redis.call('EXPIRE', userKey, ttlSec)
            return {'OK', ''}
            """, List.class);

    private static final DefaultRedisScript<List> ACQUIRE_FULL_SCRIPT = new DefaultRedisScript<>("""
            local userKey = KEYS[1]
            local devKey = KEYS[2]
            local presenceKey = KEYS[3]
            local nowMs = tonumber(ARGV[1])
            local cutoff = nowMs - tonumber(ARGV[2])
            local connId = ARGV[3]
            local maxUser = tonumber(ARGV[4])
            local maxDev = tonumber(ARGV[5])
            local ttlSec = tonumber(ARGV[6])

            redis.call('ZREMRANGEBYSCORE', userKey, '-inf', cutoff)
            redis.call('ZREMRANGEBYSCORE', devKey, '-inf', cutoff)

            local evicted = ''
            local devCount = redis.call('ZCARD', devKey)
            if devCount >= maxDev then
                local popped = redis.call('ZPOPMIN', devKey, 1)
                if popped ~= nil and #popped >= 1 then
                    evicted = popped[1]
                    redis.call('ZREM', userKey, evicted)
                end
            end
            if redis.call('ZCARD', userKey) >= maxUser then
                return {'DENY', ''}
            end

            redis.call('ZADD', userKey, nowMs, connId)
            redis.call('EXPIRE', userKey, ttlSec)
            redis.call('ZADD', devKey, nowMs, connId)
            redis.call('EXPIRE', devKey, ttlSec)
            redis.call('SET', presenceKey, connId, 'EX', ttlSec)
            return {'OK', evicted}
            """, List.class);

    private static final DefaultRedisScript<Long> RELEASE_PENDING_SCRIPT = new DefaultRedisScript<>("""
            local aprKey = KEYS[1]
            local userKey = KEYS[2]
            local member = ARGV[1]

            redis.call('ZREM', aprKey, member)
            redis.call('ZREM', userKey, member)
            return 1
            """, Long.class);

    private static final DefaultRedisScript<Long> RELEASE_FULL_SCRIPT = new DefaultRedisScript<>("""
            local userKey = KEYS[1]
            local devKey = KEYS[2]
            local presenceKey = KEYS[3]
            local connId = ARGV[1]
            local nowMs = tonumber(ARGV[2])
            local cutoff = nowMs - tonumber(ARGV[3])

            redis.call('ZREM', userKey, connId)
            redis.call('ZREM', devKey, connId)
            redis.call('ZREMRANGEBYSCORE', devKey, '-inf', cutoff)
            if redis.call('ZCARD', devKey) == 0 then
                redis.call('DEL', presenceKey)
            end
            return 1
            """, Long.class);

    private static final DefaultRedisScript<Long> REFRESH_PENDING_SCRIPT = new DefaultRedisScript<>("""
            local aprKey = KEYS[1]
            local userKey = KEYS[2]
            local nowMs = tonumber(ARGV[1])
            local cutoff = nowMs - tonumber(ARGV[2])
            local member = ARGV[3]
            local ttlSec = tonumber(ARGV[4])

            local aprScore = redis.call('ZSCORE', aprKey, member)
            local userScore = redis.call('ZSCORE', userKey, member)
            if not aprScore or not userScore then
                return 0
            end
            if tonumber(aprScore) < cutoff or tonumber(userScore) < cutoff then
                return 0
            end

            redis.call('ZADD', aprKey, nowMs, member)
            redis.call('EXPIRE', aprKey, ttlSec)
            redis.call('ZADD', userKey, nowMs, member)
            redis.call('EXPIRE', userKey, ttlSec)
            return 1
            """, Long.class);

    private static final DefaultRedisScript<Long> REFRESH_FULL_SCRIPT = new DefaultRedisScript<>("""
            local userKey = KEYS[1]
            local devKey = KEYS[2]
            local presenceKey = KEYS[3]
            local nowMs = tonumber(ARGV[1])
            local cutoff = nowMs - tonumber(ARGV[2])
            local connId = ARGV[3]
            local ttlSec = tonumber(ARGV[4])

            local userScore = redis.call('ZSCORE', userKey, connId)
            local devScore = redis.call('ZSCORE', devKey, connId)
            if not userScore or not devScore then
                return 0
            end
            if tonumber(userScore) < cutoff or tonumber(devScore) < cutoff then
                return 0
            end

            redis.call('ZADD', userKey, nowMs, connId)
            redis.call('EXPIRE', userKey, ttlSec)
            redis.call('ZADD', devKey, nowMs, connId)
            redis.call('EXPIRE', devKey, ttlSec)
            redis.call('SET', presenceKey, connId, 'EX', ttlSec)
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final AtomicLeaseRegistry fallbackRegistry = new AtomicLeaseRegistry();
    private volatile LongConsumer cleanupDelayHook;

    @Autowired
    public SseLeaseManager(@Autowired(required = false) StringRedisTemplate redis) {
        this.redis = redis;
    }

    public SseLeaseManager() {
        this(null);
    }

    public void setCleanupDelayHookForTest(LongConsumer hook) {
        this.cleanupDelayHook = hook;
    }

    public LeaseAcquireResult acquirePending(long userId, String apr, String connId, long nowMs) {
        String member = apr + "|" + connId;
        if (redis != null) {
            try {
                List<?> res = redis.execute(
                        ACQUIRE_PENDING_SCRIPT,
                        List.of(KEY_APR_PREFIX + userId, KEY_USER_PREFIX + userId),
                        String.valueOf(nowMs),
                        String.valueOf(LEASE_TTL_MS),
                        member,
                        apr + "|",
                        String.valueOf(MAX_APR_PER_USER),
                        String.valueOf(MAX_PER_APR_REQUEST),
                        String.valueOf(MAX_TOTAL_PER_USER),
                        String.valueOf(LEASE_TTL_MS / 1000L)
                );
                if (res != null && !res.isEmpty()) {
                    boolean ok = "OK".equals(String.valueOf(res.get(0)));
                    return new LeaseAcquireResult(ok, null);
                }
            } catch (Exception ex) {
                log.warn("SSE acquirePending failed closed on Redis error: {}", ex.toString());
            }
            return new LeaseAcquireResult(false, null);
        }
        return fallbackRegistry.acquirePending(userId, apr, member, nowMs);
    }

    public LeaseAcquireResult acquireFull(long userId, long deviceId, String connId, long nowMs) {
        if (redis != null) {
            try {
                List<?> res = redis.execute(
                        ACQUIRE_FULL_SCRIPT,
                        List.of(
                                KEY_USER_PREFIX + userId,
                                KEY_DEV_PREFIX + userId + ":" + deviceId,
                                KEY_PRESENCE_PREFIX + userId + ":" + deviceId
                        ),
                        String.valueOf(nowMs),
                        String.valueOf(LEASE_TTL_MS),
                        connId,
                        String.valueOf(MAX_TOTAL_PER_USER),
                        String.valueOf(MAX_FULL_PER_DEVICE),
                        String.valueOf(LEASE_TTL_MS / 1000L)
                );
                if (res != null && !res.isEmpty()) {
                    boolean ok = "OK".equals(String.valueOf(res.get(0)));
                    String evicted = res.size() > 1 ? String.valueOf(res.get(1)) : null;
                    if (evicted != null && evicted.isEmpty()) {
                        evicted = null;
                    }
                    return new LeaseAcquireResult(ok, evicted);
                }
            } catch (Exception ex) {
                log.warn("SSE acquireFull failed closed on Redis error: {}", ex.toString());
            }
            return new LeaseAcquireResult(false, null);
        }
        return fallbackRegistry.acquireFull(userId, deviceId, connId, nowMs);
    }

    public void refresh(SseSession session, long nowMs) {
        if (session == null || session.isClosed()) {
            return;
        }
        if (redis != null) {
            try {
                String userKey = KEY_USER_PREFIX + session.getUserId();
                if (session.isPendingApproval()) {
                    if (session.getApr() == null) {
                        return;
                    }
                    String member = session.getApr() + "|" + session.getConnId();
                    String aprKey = KEY_APR_PREFIX + session.getUserId();
                    redis.execute(
                            REFRESH_PENDING_SCRIPT,
                            List.of(aprKey, userKey),
                            String.valueOf(nowMs),
                            String.valueOf(LEASE_TTL_MS),
                            member,
                            String.valueOf(LEASE_TTL_MS / 1000L)
                    );
                } else {
                    if (session.getDeviceId() == null) {
                        return;
                    }
                    String devKey = KEY_DEV_PREFIX + session.getUserId() + ":" + session.getDeviceId();
                    String presenceKey = KEY_PRESENCE_PREFIX + session.getUserId() + ":" + session.getDeviceId();
                    redis.execute(
                            REFRESH_FULL_SCRIPT,
                            List.of(userKey, devKey, presenceKey),
                            String.valueOf(nowMs),
                            String.valueOf(LEASE_TTL_MS),
                            session.getConnId(),
                            String.valueOf(LEASE_TTL_MS / 1000L)
                    );
                }
                return;
            } catch (Exception ignored) {
                // Redis configured: do not fall back to process-local registry.
            }
            return;
        }
        fallbackRegistry.refresh(session, nowMs);
    }

    public void release(SseSession session) {
        if (session == null) {
            return;
        }
        LongConsumer hook = this.cleanupDelayHook;
        if (hook != null) {
            hook.accept(session.getUserId());
        }
        if (redis != null) {
            try {
                String userKey = KEY_USER_PREFIX + session.getUserId();
                if (session.isPendingApproval()) {
                    String member = session.getApr() + "|" + session.getConnId();
                    redis.execute(
                            RELEASE_PENDING_SCRIPT,
                            List.of(KEY_APR_PREFIX + session.getUserId(), userKey),
                            member
                    );
                } else {
                    String devKey = KEY_DEV_PREFIX + session.getUserId() + ":" + session.getDeviceId();
                    String presenceKey = KEY_PRESENCE_PREFIX + session.getUserId() + ":" + session.getDeviceId();
                    redis.execute(
                            RELEASE_FULL_SCRIPT,
                            List.of(userKey, devKey, presenceKey),
                            session.getConnId(),
                            String.valueOf(System.currentTimeMillis()),
                            String.valueOf(LEASE_TTL_MS)
                    );
                }
            } catch (Exception ex) {
                log.warn("SSE release failed on Redis error: {}", ex.toString());
            }
            return;
        }
        fallbackRegistry.release(session);
    }

    @Override
    public boolean hasOnlineSsePresence(long userId, long deviceId) {
        return hasOnlinePresence(userId, deviceId, System.currentTimeMillis());
    }

    public boolean hasOnlinePresence(long userId, long deviceId, long nowMs) {
        if (redis != null) {
            try {
                if (Boolean.TRUE.equals(redis.hasKey(KEY_PRESENCE_PREFIX + userId + ":" + deviceId))) {
                    return true;
                }
                Long count = redis.opsForZSet().count(
                        KEY_DEV_PREFIX + userId + ":" + deviceId,
                        nowMs - LEASE_TTL_MS,
                        Double.POSITIVE_INFINITY
                );
                if (count != null && count > 0) {
                    return true;
                }
            } catch (Exception ignored) {
                // Redis configured: do not fall back to process-local registry.
            }
            return false;
        }
        return fallbackRegistry.hasOnlinePresence(userId, deviceId, nowMs);
    }

    public record LeaseAcquireResult(boolean allowed, String evictedConnId) {
    }

    /**
     * 无真实 Redis 时的同语义进程内原子租约注册表。
     */
    public static final class AtomicLeaseRegistry {
        private final Map<Long, Map<String, Long>> aprByUser = new ConcurrentHashMap<>();
        private final Map<Long, Map<String, Long>> allByUser = new ConcurrentHashMap<>();
        private final Map<String, Map<String, Long>> devByUserDevice = new ConcurrentHashMap<>();

        public synchronized LeaseAcquireResult acquirePending(long userId, String apr, String member, long nowMs) {
            long cutoff = nowMs - LEASE_TTL_MS;
            Map<String, Long> aprMap = aprByUser.computeIfAbsent(userId, k -> new ConcurrentHashMap<>());
            Map<String, Long> userMap = allByUser.computeIfAbsent(userId, k -> new ConcurrentHashMap<>());
            purgeExpired(aprMap, cutoff);
            purgeExpired(userMap, cutoff);
            if (aprMap.size() >= MAX_APR_PER_USER) {
                return new LeaseAcquireResult(false, null);
            }
            String prefix = apr + "|";
            long sameApr = aprMap.keySet().stream().filter(m -> m.startsWith(prefix)).count();
            if (sameApr >= MAX_PER_APR_REQUEST || userMap.size() >= MAX_TOTAL_PER_USER) {
                return new LeaseAcquireResult(false, null);
            }
            aprMap.put(member, nowMs);
            userMap.put(member, nowMs);
            return new LeaseAcquireResult(true, null);
        }

        public synchronized LeaseAcquireResult acquireFull(long userId, long deviceId, String connId, long nowMs) {
            long cutoff = nowMs - LEASE_TTL_MS;
            Map<String, Long> userMap = allByUser.computeIfAbsent(userId, k -> new ConcurrentHashMap<>());
            Map<String, Long> devMap = devByUserDevice.computeIfAbsent(userId + ":" + deviceId, k -> new ConcurrentHashMap<>());
            purgeExpired(userMap, cutoff);
            purgeExpired(devMap, cutoff);

            String evicted = null;
            if (devMap.size() >= MAX_FULL_PER_DEVICE) {
                evicted = devMap.entrySet().stream()
                        .min(Comparator.comparingLong(Map.Entry::getValue))
                        .map(Map.Entry::getKey)
                        .orElse(null);
                if (evicted != null) {
                    devMap.remove(evicted);
                    userMap.remove(evicted);
                }
            }
            if (userMap.size() >= MAX_TOTAL_PER_USER) {
                return new LeaseAcquireResult(false, null);
            }
            userMap.put(connId, nowMs);
            devMap.put(connId, nowMs);
            return new LeaseAcquireResult(true, evicted);
        }

        public synchronized void refresh(SseSession session, long nowMs) {
            if (session == null || session.isClosed()) {
                return;
            }
            long cutoff = nowMs - LEASE_TTL_MS;
            Map<String, Long> userMap = allByUser.get(session.getUserId());
            if (userMap == null) {
                return;
            }
            if (session.isPendingApproval()) {
                String member = session.getApr() + "|" + session.getConnId();
                Map<String, Long> aprMap = aprByUser.get(session.getUserId());
                if (aprMap == null) {
                    return;
                }
                Long aprScore = aprMap.get(member);
                Long userScore = userMap.get(member);
                if (aprScore != null && userScore != null && aprScore >= cutoff && userScore >= cutoff) {
                    aprMap.put(member, nowMs);
                    userMap.put(member, nowMs);
                }
            } else {
                Map<String, Long> devMap = devByUserDevice.get(session.getUserId() + ":" + session.getDeviceId());
                if (devMap == null) {
                    return;
                }
                Long devScore = devMap.get(session.getConnId());
                Long userScore = userMap.get(session.getConnId());
                if (devScore != null && userScore != null && devScore >= cutoff && userScore >= cutoff) {
                    devMap.put(session.getConnId(), nowMs);
                    userMap.put(session.getConnId(), nowMs);
                }
            }
        }

        public synchronized void release(SseSession session) {
            Map<String, Long> userMap = allByUser.get(session.getUserId());
            if (session.isPendingApproval()) {
                String member = session.getApr() + "|" + session.getConnId();
                Map<String, Long> aprMap = aprByUser.get(session.getUserId());
                if (aprMap != null) {
                    aprMap.remove(member);
                }
                if (userMap != null) {
                    userMap.remove(member);
                }
            } else {
                Map<String, Long> devMap = devByUserDevice.get(session.getUserId() + ":" + session.getDeviceId());
                if (devMap != null) {
                    devMap.remove(session.getConnId());
                }
                if (userMap != null) {
                    userMap.remove(session.getConnId());
                }
            }
        }

        public synchronized boolean hasOnlinePresence(long userId, long deviceId, long nowMs) {
            Map<String, Long> devMap = devByUserDevice.get(userId + ":" + deviceId);
            if (devMap == null) {
                return false;
            }
            purgeExpired(devMap, nowMs - LEASE_TTL_MS);
            return !devMap.isEmpty();
        }

        private static void purgeExpired(Map<String, Long> map, long cutoff) {
            map.entrySet().removeIf(entry -> entry.getValue() < cutoff);
        }
    }
}
