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
import java.util.List;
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
        List<String> keys = DeploymentAuthLimiter.readKeys("k1");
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
        List<String> srcRead = DeploymentAuthLimiter.readKeys("src");
        List<String> accRead = DeploymentAuthLimiter.readKeys("acc");
        List<String> srcSlot = List.of("{src}:fail", "{src}:lock", "{src}:tier", "{src}:seq");
        List<String> accSlot = List.of("{acc}:fail", "{acc}:lock", "{acc}:tier", "{acc}:seq");
        assertSingleHashTag(srcRead);
        assertSingleHashTag(accRead);
        assertSingleHashTag(srcSlot);
        assertSingleHashTag(accSlot);

        // Both unlocked -> reserves on each slot individually
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(srcRead), any(Object[].class))).thenReturn(0L);
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(accRead), any(Object[].class))).thenReturn(0L);
        when(redis.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(srcSlot), any(Object[].class))).thenReturn("r:1:src");
        when(redis.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(accSlot), any(Object[].class))).thenReturn("r:1:acc");
        assertThat(limiter.reserve("src", "acc"))
                .isEqualTo(new DeploymentAuthLimiter.Reservation("src", "acc", "r:1:src", "r:1:acc"));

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
    void rollsBackSourceReservationWhenAccountCapacityChangesAfterPreflight() {
        var sourceSlot = DeploymentAuthLimiter.slotKeys("src");
        var accountSlot = DeploymentAuthLimiter.slotKeys("acc");
        var sourceFail = List.of("{src}:fail");
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(DeploymentAuthLimiter.readKeys("src")),
                any(Object[].class))).thenReturn(0L);
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(DeploymentAuthLimiter.readKeys("acc")),
                any(Object[].class))).thenReturn(0L);
        when(redis.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(sourceSlot), any(Object[].class)))
                .thenReturn("r:1:src");
        when(redis.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(accountSlot), any(Object[].class)))
                .thenReturn("-60");
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(sourceFail), eq("r:1:src"))).thenReturn(1L);

        assertThatThrownBy(() -> limiter.reserve("src", "acc"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 1 分钟后重试");
        verify(redis).execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(sourceFail), eq("r:1:src"));
    }

    @Test
    void succeededUsesSingleSlotConditionalClearLuaAndNeverCallsRawRedisDelete() {
        List<String> srcSlot = DeploymentAuthLimiter.readKeys("src");
        List<String> accSlot = DeploymentAuthLimiter.readKeys("acc");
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
    @EnabledIfEnvironmentVariable(named = "F37_ENABLED", matches = "true")
    void realRedisSeparatesReservationsFromStrikesAndPreservesRollingCooldowns() {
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
        String otherSource = "deployment:auth:source:f37other";
        String otherAccount = "deployment:auth:account:id:992818";
        String failKey = "{" + src + "}:fail";
        String lockKey = "{" + src + "}:lock";
        String accountLock = "{" + acc + "}:lock";
        String tierKey = "{" + src + "}:tier";
        try {
            for (int i = 0; i < 4; i++) {
                realLimiter.confirmFailure(realLimiter.reserve(src, acc));
            }
            var fifth = realLimiter.reserve(src, acc);
            assertThat(template.opsForZSet().zCard(failKey)).isEqualTo(5L);
            assertThat(template.hasKey(lockKey)).isFalse();
            assertThat(template.hasKey(tierKey)).isFalse();
            assertThatThrownBy(() -> realLimiter.reserve(src, acc))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("登录尝试过多，请 1 分钟后重试");
            realLimiter.releaseReservation(fifth);
            for (int i = 0; i < 3; i++) {
                realLimiter.releaseReservation(realLimiter.reserve(src, acc));
            }
            assertThat(template.opsForZSet().zCard(failKey)).isEqualTo(4L);
            assertThat(template.hasKey(lockKey)).isFalse();
            assertThat(template.hasKey(tierKey)).isFalse();

            fifth = realLimiter.reserve(src, acc);
            realLimiter.confirmFailure(fifth);
            realLimiter.confirmFailure(fifth);
            assertThat(template.opsForZSet().zCard(failKey)).isEqualTo(5L);
            assertThat(template.opsForValue().get(lockKey)).isEqualTo("60");
            // A verified request or success cleanup leaves a concurrently installed lock intact.
            var overlapping = realLimiter.reserve(otherSource, otherAccount);
            template.opsForValue().set("{" + otherSource + "}:lock", "60", Duration.ofMinutes(1));
            realLimiter.releaseReservation(overlapping);
            realLimiter.succeeded(src, acc);
            assertThat(template.hasKey("{" + otherSource + "}:lock")).isTrue();
            assertThat(template.hasKey(lockKey)).isTrue();
            assertThat(template.opsForValue().get(tierKey)).isEqualTo("1");
            assertThat(template.opsForZSet().zCard(failKey)).isEqualTo(5L);

            template.expire(lockKey, 900L, TimeUnit.MILLISECONDS);
            assertThatThrownBy(() -> realLimiter.check(src))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("登录尝试过多，请 1 秒后重试");

            for (long cooldown : List.of(120L, 300L, 900L)) {
                template.delete(List.of(lockKey, accountLock));
                realClock.addAndGet(60_000L);
                var retry = realLimiter.reserve(src, acc);
                assertThat(template.hasKey(lockKey)).isFalse();
                assertThatThrownBy(() -> realLimiter.reserve(src, acc)).isInstanceOf(BusinessException.class);
                realLimiter.confirmFailure(retry);
                assertThat(template.opsForValue().get(lockKey)).isEqualTo(Long.toString(cooldown));
            }

            template.delete(List.of(lockKey, accountLock));
            realClock.addAndGet(Duration.ofMinutes(15).toMillis() + 1L);
            var inFlight = realLimiter.reserve(src, acc);
            realLimiter.succeeded(realLimiter.reserve(src, acc));
            realLimiter.confirmFailure(inFlight);
            assertThat(template.opsForZSet().zCard(failKey)).isEqualTo(1L);
            assertThat(template.hasKey(tierKey)).isFalse();
        } finally {
            try {
                for (String principal : List.of(src, acc, otherSource, otherAccount)) {
                    template.delete(DeploymentAuthLimiter.slotKeys(principal));
                }
            } finally {
                factory.destroy();
            }
        }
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
