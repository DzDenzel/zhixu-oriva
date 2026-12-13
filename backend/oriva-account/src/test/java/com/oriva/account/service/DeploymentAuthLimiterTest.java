package com.oriva.account.service;

import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DeploymentAuthLimiter 单元测试（覆盖可信代理链解析、账号键归一化、单槽 Hash-Tag、毫秒级 PTTL、15 分钟滚动滑窗阶梯冷却与并发安全 succeeded）。
 */
@ExtendWith(MockitoExtension.class)
class DeploymentAuthLimiterTest {

    @Mock
    private StringRedisTemplate redis;

    private final AtomicLong clockMillis = new AtomicLong(1_700_000_000_000L);
    private DeploymentAuthLimiter limiter;

    @BeforeEach
    void setUp() {
        limiter = new DeploymentAuthLimiter(redis, clockMillis::get);
        RequestContextHolder.resetRequestAttributes();
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void sourceKeyFallsBackToUnknownWithoutServletContext() {
        String key = limiter.sourceKey();

        assertThat(key).startsWith("deployment:auth:source:");
        assertThat(key.substring("deployment:auth:source:".length())).matches("[0-9a-f]{64}");
    }

    @Test
    void sourceKeyIgnoresForwardedHeaderWhenNoTrustedProxiesConfigured() {
        MockHttpServletRequest directReq = new MockHttpServletRequest();
        directReq.setRemoteAddr("203.0.113.10");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(directReq));
        String directKey = limiter.sourceKey();

        MockHttpServletRequest spoofedReq = new MockHttpServletRequest();
        spoofedReq.setRemoteAddr("203.0.113.10");
        spoofedReq.addHeader("X-Forwarded-For", "198.51.100.7");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(spoofedReq));
        String spoofedKey = limiter.sourceKey();

        assertThat(spoofedKey).isEqualTo(directKey);
    }

    @Test
    void sourceKeyExtractsClosestUntrustedHopBehindTrustedProxies() {
        ReflectionTestUtils.setField(limiter, "trustedProxies", "127.0.0.1, 10.0.0.1");

        MockHttpServletRequest directClient = new MockHttpServletRequest();
        directClient.setRemoteAddr("198.51.100.7");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(directClient));
        String expectedClientKey = limiter.sourceKey();

        MockHttpServletRequest proxiedWithSpoofedLeft = new MockHttpServletRequest();
        proxiedWithSpoofedLeft.setRemoteAddr("127.0.0.1");
        proxiedWithSpoofedLeft.addHeader("X-Forwarded-For", "1.1.1.1, 198.51.100.7, 10.0.0.1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(proxiedWithSpoofedLeft));

        assertThat(limiter.sourceKey()).isEqualTo(expectedClientKey);
    }

    @Test
    void sourceKeyFallsBackToDirectAddressOnMalformedForwardedChain() {
        ReflectionTestUtils.setField(limiter, "trustedProxies", "127.0.0.1");

        MockHttpServletRequest directProxy = new MockHttpServletRequest();
        directProxy.setRemoteAddr("127.0.0.1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(directProxy));
        String proxyKey = limiter.sourceKey();

        MockHttpServletRequest badHeader = new MockHttpServletRequest();
        badHeader.setRemoteAddr("127.0.0.1");
        badHeader.addHeader("X-Forwarded-For", "evil.example.com, 198.51.100.7");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(badHeader));

        assertThat(limiter.sourceKey()).isEqualTo(proxyKey);
    }

    @Test
    void accountKeyNormalizesUnknownAccountAndUsesIdForKnownUser() {
        assertThat(limiter.accountKey(77L, "User@Example.com"))
                .isEqualTo("deployment:auth:account:id:77");

        String lower = limiter.accountKey(null, "user@example.com");
        String paddedUpper = limiter.accountKey(null, "  USER@EXAMPLE.COM  ");
        assertThat(lower).isEqualTo(paddedUpper);
        assertThat(lower).startsWith("deployment:auth:account:unknown:");
        assertThat(limiter.accountKey(null, null)).startsWith("deployment:auth:account:unknown:");
    }

    @Test
    void checkUsesSinglePrincipalHashTaggedKeysBlocksActiveLocksAndFailsClosedOnNull() {
        List<String> keys = List.of("{k1}:fail", "{k1}:lock");
        assertSingleHashTag(keys);

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys), any(Object[].class))).thenReturn(4L);
        assertThatCode(() -> limiter.check("k1")).doesNotThrowAnyException();

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys), any(Object[].class))).thenReturn(-120L);
        assertThatThrownBy(() -> limiter.check("k1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ErrorCode.INVALID_PARAM.getCode()))
                .hasMessage("登录尝试过多，请 2 分钟后重试");

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys), any(Object[].class))).thenReturn(-1L);
        assertThatThrownBy(() -> limiter.check("k1"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 1 秒后重试");

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys), any(Object[].class))).thenReturn(null);
        assertThatThrownBy(() -> limiter.check("k1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void reserveRunsPerPrincipalWithoutCrossSlotAndDoesNotPolluteUnlockedPrincipalWhenOtherIsLocked() {
        List<String> srcRead = List.of("{src}:fail", "{src}:lock");
        List<String> accRead = List.of("{acc}:fail", "{acc}:lock");
        List<String> srcSlot = List.of("{src}:fail", "{src}:lock", "{src}:tier", "{src}:seq");
        List<String> accSlot = List.of("{acc}:fail", "{acc}:lock", "{acc}:tier", "{acc}:seq");
        assertSingleHashTag(srcRead);
        assertSingleHashTag(accRead);
        assertSingleHashTag(srcSlot);
        assertSingleHashTag(accSlot);

        // Both unlocked -> reserves on each slot individually
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(srcRead), any(Object[].class))).thenReturn(0L);
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(accRead), any(Object[].class))).thenReturn(0L);
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(srcSlot), any(Object[].class))).thenReturn(0L);
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(accSlot), any(Object[].class))).thenReturn(0L);
        assertThatCode(() -> limiter.reserve("src", "acc")).doesNotThrowAnyException();

        // Account locked (-300s), source unlocked -> blocks BEFORE executing RESERVE_ONE on source!
        org.mockito.Mockito.reset(redis);
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(srcRead), any(Object[].class))).thenReturn(0L);
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(accRead), any(Object[].class))).thenReturn(-300L);
        assertThatThrownBy(() -> limiter.reserve("src", "acc"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ErrorCode.INVALID_PARAM.getCode()))
                .hasMessage("登录尝试过多，请 5 分钟后重试");
        verify(redis, never()).execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(srcSlot), any(Object[].class));
        verify(redis, never()).execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(accSlot), any(Object[].class));

        // Null return fails closed
        org.mockito.Mockito.reset(redis);
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(srcRead), any(Object[].class))).thenReturn(null);
        assertThatThrownBy(() -> limiter.reserve("src", "acc"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void succeededUsesSingleSlotConditionalClearLuaAndNeverCallsRawRedisDelete() {
        List<String> srcSlot = List.of("{src}:fail", "{src}:lock", "{src}:tier", "{src}:seq");
        List<String> accSlot = List.of("{acc}:fail", "{acc}:lock", "{acc}:tier", "{acc}:seq");
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(srcSlot), any(Object[].class))).thenReturn(0L);
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(accSlot), any(Object[].class))).thenReturn(0L);

        limiter.succeeded("src", "acc");

        verify(redis).execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(srcSlot), any(Object[].class));
        verify(redis).execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(accSlot), any(Object[].class));
        verify(redis, never()).delete(anyCollection());
        verify(redis, never()).delete(any(String.class));
    }

    @Test
    void formatLoginCooldownMessageFormatsMinutesAndSecondsCleanly() {
        assertThat(DeploymentAuthLimiter.formatLoginCooldownMessage(60)).isEqualTo("登录尝试过多，请 1 分钟后重试");
        assertThat(DeploymentAuthLimiter.formatLoginCooldownMessage(61)).isEqualTo("登录尝试过多，请 2 分钟后重试");
        assertThat(DeploymentAuthLimiter.formatLoginCooldownMessage(120)).isEqualTo("登录尝试过多，请 2 分钟后重试");
        assertThat(DeploymentAuthLimiter.formatLoginCooldownMessage(300)).isEqualTo("登录尝试过多，请 5 分钟后重试");
        assertThat(DeploymentAuthLimiter.formatLoginCooldownMessage(900)).isEqualTo("登录尝试过多，请 15 分钟后重试");
        assertThat(DeploymentAuthLimiter.formatLoginCooldownMessage(59)).isEqualTo("登录尝试过多，请 59 秒后重试");
        assertThat(DeploymentAuthLimiter.formatLoginCooldownMessage(1)).isEqualTo("登录尝试过多，请 1 秒后重试");
        assertThat(DeploymentAuthLimiter.formatLoginCooldownMessage(0)).isEqualTo("登录尝试过多，请 1 秒后重试");
    }

    @Test
    void rolling15MinuteZsetPreservesFailuresAcrossLocksEscalatesImmediatePostLockFailureAndProtectsActiveLockOnSucceeded() {
        installRollingZsetRedisSimulator();

        // 1. Sub-window sliding check: 4 attempts at t=0, jump 15m+1ms -> 4 attempts at t=15m+1ms stay at ZCARD=4 (unlocked)
        for (int i = 0; i < 4; i++) {
            limiter.reserve("slide-src", "slide-acc");
        }
        clockMillis.addAndGet(Duration.ofMinutes(15).toMillis() + 1L);
        for (int i = 0; i < 4; i++) {
            limiter.reserve("slide-src", "slide-acc");
        }
        assertThatCode(() -> limiter.check("slide-src", "slide-acc")).doesNotThrowAnyException();

        // 2. Stepped escalation inside rolling 15-min window WITHOUT deleting rolling ZSET on lock:
        //    First 5 failures -> tier 1 (1 min = 60s).
        for (int i = 0; i < 5; i++) {
            limiter.reserve("src", "acc");
        }
        assertThatThrownBy(() -> limiter.check("src"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 1 分钟后重试");

        // Sub-second PTTL retention: 500ms left before 60s lock expiry MUST STILL block (never reopen early at <1000ms)!
        clockMillis.addAndGet(59_500L);
        assertThatThrownBy(() -> limiter.check("src"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 1 秒后重试");
        assertThatThrownBy(() -> limiter.reserve("src", "acc"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 1 秒后重试");

        // Overlapping succeeded() while :lock is active MUST NOT clear active lock, fail ZSET, or tier!
        limiter.succeeded("src", "acc");
        assertThatThrownBy(() -> limiter.check("src"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 1 秒后重试");

        // Expire the 60s lock (t = +60s, still well inside 15-min rolling window):
        // Because rolling ZSET was NOT deleted, ONE single failed attempt immediately escalates to 2m -> 5m -> 15m!
        clockMillis.addAndGet(501L);
        assertThatCode(() -> limiter.check("src")).doesNotThrowAnyException();

        // 1st post-cooldown attempt -> immediately escalates to tier 2 (2m = 120s)
        limiter.reserve("src", "acc");
        assertThatThrownBy(() -> limiter.check("src"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 2 分钟后重试");
        assertThatThrownBy(() -> limiter.reserve("src", "acc"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 2 分钟后重试");

        // Expire 120s lock -> 1 attempt immediately escalates to tier 3 (5m = 300s)
        clockMillis.addAndGet(120_001L);
        limiter.reserve("src", "acc");
        assertThatThrownBy(() -> limiter.check("src"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 5 分钟后重试");

        // Expire 300s lock -> 1 attempt immediately escalates to tier 4 (15m = 900s)
        clockMillis.addAndGet(300_001L);
        limiter.reserve("src", "acc");
        assertThatThrownBy(() -> limiter.check("src"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 15 分钟后重试");

        // Expire 900s lock, then call succeeded() while unlocked -> clears fail ZSET and tier back to tier 1 (1m)
        clockMillis.addAndGet(900_001L);
        limiter.succeeded("src", "acc");
        for (int i = 0; i < 4; i++) {
            limiter.reserve("src", "acc");
        }
        assertThatCode(() -> limiter.check("src")).doesNotThrowAnyException();
        limiter.reserve("src", "acc");
        assertThatThrownBy(() -> limiter.check("src"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 1 分钟后重试");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "F37_ENABLED", matches = "true")
    void realRedisLuaEnforcesSubSecondPttlRollingZsetAndPreservesActiveLockOnSucceeded() {
        String host = System.getenv().getOrDefault("F37_REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("F37_REDIS_PORT", "6379"));
        var config = new RedisStandaloneConfiguration(host, port);
        config.setPassword(System.getenv().getOrDefault("F37_REDIS_PASSWORD", ""));
        var factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        var template = new StringRedisTemplate(factory);
        var realClock = new AtomicLong(1_750_000_000_000L);
        var realLimiter = new DeploymentAuthLimiter(template, realClock::get);
        String src = "deployment:auth:source:f37testsrc";
        String acc = "deployment:auth:account:id:992817";
        try {
            template.delete(DeploymentAuthLimiter.slotKeys(src));
            template.delete(DeploymentAuthLimiter.slotKeys(acc));

            for (int i = 0; i < 5; i++) {
                realLimiter.reserve(src, acc);
            }
            // Rolling ZSET MUST NOT be deleted on lock!
            assertThat(template.opsForZSet().zCard("{" + src + "}:fail")).isEqualTo(5L);
            assertThat(template.opsForZSet().zCard("{" + acc + "}:fail")).isEqualTo(5L);

            // Shrink lock TTL to 450ms (where Redis integer TTL == 0 while PTTL > 0)
            template.expire("{" + src + "}:lock", 450L, TimeUnit.MILLISECONDS);
            template.expire("{" + acc + "}:lock", 450L, TimeUnit.MILLISECONDS);
            assertThatThrownBy(() -> realLimiter.check(src))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("登录尝试过多，请 1 秒后重试");

            // Concurrent succeeded() while lock is active MUST NOT clear :lock or :tier or :fail
            realLimiter.succeeded(src, acc);
            assertThat(template.hasKey("{" + src + "}:lock")).isTrue();
            assertThat(template.opsForValue().get("{" + src + "}:tier")).isEqualTo("1");

            // Remove lock to simulate 60s expiry while rolling 15-min ZSET still holds 5 entries -> 1 attempt hits tier 2 (120s)
            template.delete(List.of("{" + src + "}:lock", "{" + acc + "}:lock"));
            realClock.addAndGet(61_000L);
            realLimiter.reserve(src, acc);
            assertThatThrownBy(() -> realLimiter.check(src))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("登录尝试过多，请 2 分钟后重试");
            assertThat(template.opsForValue().get("{" + src + "}:tier")).isEqualTo("2");
        } finally {
            try {
                template.delete(DeploymentAuthLimiter.slotKeys(src));
                template.delete(DeploymentAuthLimiter.slotKeys(acc));
            } finally {
                factory.destroy();
            }
        }
    }

    private void installRollingZsetRedisSimulator() {
        Map<String, Deque<Long>> zsets = new ConcurrentHashMap<>();
        Map<String, Long> lockExpiresAtMs = new ConcurrentHashMap<>();
        Map<String, Long> tiers = new ConcurrentHashMap<>();
        long[] steps = {60L, 120L, 300L, 900L};

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), ArgumentMatchers.anyList(), any(Object[].class)))
                .thenAnswer(inv -> {
                    RedisScript<Long> script = inv.getArgument(0);
                    List<String> keys = inv.getArgument(1);
                    String body = script.getScriptAsString();

                    assertSingleHashTag(keys);
                    assertThat(body)
                            .doesNotContain(".. ':lock'")
                            .doesNotContain(".. ':tier'")
                            .doesNotContain("'TTL'");

                    long nowMs = clockMillis.get();
                    String failKey = keys.get(0);
                    String lockKey = keys.get(1);
                    Long lockExp = lockExpiresAtMs.get(lockKey);
                    if (lockExp != null && nowMs >= lockExp) {
                        lockExpiresAtMs.remove(lockKey);
                        lockExp = null;
                    }
                    long pttl = lockExp == null ? -2L : (lockExp - nowMs);

                    if (body.contains("ZADD")) {
                        if (pttl >= 0L) {
                            return -Math.max(1L, (pttl + 999L) / 1000L);
                        }
                        long windowMs = Long.parseLong(inv.getArgument(3).toString());
                        Deque<Long> q = zsets.computeIfAbsent(failKey, k -> new ArrayDeque<>());
                        while (!q.isEmpty() && q.peekFirst() <= nowMs - windowMs) {
                            q.pollFirst();
                        }
                        q.addLast(nowMs);
                        if (q.size() >= 5) {
                            String tierKey = keys.get(2);
                            long tier = tiers.merge(tierKey, 1L, Long::sum);
                            long cooldownSec = steps[(int) Math.min(tier, steps.length) - 1];
                            lockExpiresAtMs.put(lockKey, nowMs + cooldownSec * 1000L);
                        }
                        return 0L;
                    }
                    if (body.contains("DEL")) {
                        if (pttl < 0L) {
                            zsets.remove(failKey);
                            tiers.remove(keys.get(2));
                        }
                        return 0L;
                    }
                    if (pttl >= 0L) {
                        return -Math.max(1L, (pttl + 999L) / 1000L);
                    }
                    long windowMs = Long.parseLong(inv.getArgument(3).toString());
                    Deque<Long> q = zsets.get(failKey);
                    if (q == null) {
                        return 0L;
                    }
                    while (!q.isEmpty() && q.peekFirst() <= nowMs - windowMs) {
                        q.pollFirst();
                    }
                    return (long) q.size();
                });
    }

    private static void assertSingleHashTag(List<String> keys) {
        assertThat(keys).isNotEmpty();
        String expectedTag = extractHashTag(keys.getFirst());
        assertThat(expectedTag).isNotBlank();
        for (String key : keys) {
            assertThat(extractHashTag(key))
                    .as("All keys in a single Lua call must share one Redis Cluster hash tag: %s", keys)
                    .isEqualTo(expectedTag);
        }
    }

    private static String extractHashTag(String key) {
        int open = key.indexOf('{');
        int close = open >= 0 ? key.indexOf('}', open + 1) : -1;
        assertThat(open).as("Key must contain '{' hash tag: %s", key).isGreaterThanOrEqualTo(0);
        assertThat(close).as("Key must contain non-empty '{...}' hash tag: %s", key).isGreaterThan(open + 1);
        return key.substring(open + 1, close);
    }
}
