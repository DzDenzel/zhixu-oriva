package com.oriva.account.service;

import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DeploymentAuthLimiter 单元测试（覆盖可信代理链解析、账号键归一化、阶梯冷却、限流阈值与 fail-closed）。
 */
@ExtendWith(MockitoExtension.class)
class DeploymentAuthLimiterTest {

    @Mock
    private StringRedisTemplate redis;

    private DeploymentAuthLimiter limiter;

    @BeforeEach
    void setUp() {
        limiter = new DeploymentAuthLimiter(redis);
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
    void checkAllowsBelowLimitBlocksAtFiveOrActiveLockAndFailsClosedOnNull() {
        List<String> keys = List.of("k1", "k1:lock");

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys))).thenReturn(4L);
        assertThatCode(() -> limiter.check("k1")).doesNotThrowAnyException();

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys))).thenReturn(5L);
        assertThatThrownBy(() -> limiter.check("k1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ErrorCode.INVALID_PARAM.getCode()))
                .hasMessage("登录尝试过多，请 1 分钟后重试");

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys))).thenReturn(-120L);
        assertThatThrownBy(() -> limiter.check("k1"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 2 分钟后重试");

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys))).thenReturn(-45L);
        assertThatThrownBy(() -> limiter.check("k1"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 45 秒后重试");

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys))).thenReturn(null);
        assertThatThrownBy(() -> limiter.check("k1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void reserveAllowsZeroBlocksNegativeWithDynamicCooldownAndFailsClosedOnNull() {
        List<String> keys = List.of("src", "acc", "src:lock", "acc:lock", "src:tier", "acc:tier");

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys))).thenReturn(0L);
        assertThatCode(() -> limiter.reserve("src", "acc")).doesNotThrowAnyException();

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys))).thenReturn(-300L);
        assertThatThrownBy(() -> limiter.reserve("src", "acc"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ErrorCode.INVALID_PARAM.getCode()))
                .hasMessage("登录尝试过多，请 5 分钟后重试");

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys))).thenReturn(-900L);
        assertThatThrownBy(() -> limiter.reserve("src", "acc"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 15 分钟后重试");

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(keys))).thenReturn(null);
        assertThatThrownBy(() -> limiter.reserve("src", "acc"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void succeededClearsCountersLocksAndStrikeTiers() {
        limiter.succeeded("src", "acc");

        verify(redis).delete(List.of("src", "acc", "src:lock", "acc:lock", "src:tier", "acc:tier"));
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
    @SuppressWarnings("unchecked")
    void steppedCooldownEscalatesAndResetsOnSucceeded() {
        Map<String, Long> counts = new ConcurrentHashMap<>();
        Map<String, Long> locks = new ConcurrentHashMap<>();
        long[] steps = {60L, 120L, 300L, 900L};

        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), ArgumentMatchers.anyList()))
                .thenAnswer(inv -> {
                    RedisScript<Long> script = inv.getArgument(0);
                    List<String> keys = inv.getArgument(1);
                    String body = script.getScriptAsString();
                    // Assert strictly declared-KEYS Lua scripts (no string concatenation key synthesis)
                    assertThat(body).doesNotContain(".. ':lock'").doesNotContain(".. ':tier'");
                    if (body.contains("INCR")) {
                        long maxWait = 0L;
                        for (int i = 2; i <= 3; i++) {
                            maxWait = Math.max(maxWait, locks.getOrDefault(keys.get(i), 0L));
                        }
                        if (maxWait > 0L) return -maxWait;
                        for (int i = 0; i <= 1; i++) {
                            long c = counts.merge(keys.get(i), 1L, Long::sum);
                            if (c >= 5L) {
                                long tier = counts.merge(keys.get(i + 4), 1L, Long::sum);
                                long cooldown = steps[(int) Math.min(tier, steps.length) - 1];
                                locks.put(keys.get(i + 2), cooldown);
                                counts.remove(keys.get(i));
                            }
                        }
                        return 0L;
                    }
                    long maxWait = 0L;
                    long maxCount = 0L;
                    for (int i = 0; i < keys.size(); i += 2) {
                        maxCount = Math.max(maxCount, counts.getOrDefault(keys.get(i), 0L));
                        maxWait = Math.max(maxWait, locks.getOrDefault(keys.get(i + 1), 0L));
                    }
                    return maxWait > 0L ? -maxWait : maxCount;
                });
        doAnswer(inv -> {
            for (String key : (Collection<String>) inv.getArgument(0)) {
                counts.remove(key);
                locks.remove(key);
            }
            return 6L;
        }).when(redis).delete(anyCollection());

        String[] expectedMessages = {
                "登录尝试过多，请 1 分钟后重试",
                "登录尝试过多，请 2 分钟后重试",
                "登录尝试过多，请 5 分钟后重试",
                "登录尝试过多，请 15 分钟后重试",
                "登录尝试过多，请 15 分钟后重试"
        };
        for (String expected : expectedMessages) {
            for (int i = 0; i < 5; i++) {
                limiter.reserve("src", "acc");
            }
            assertThatThrownBy(() -> limiter.check("src"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage(expected);
            assertThatThrownBy(() -> limiter.reserve("src", "acc"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage(expected);
            // Simulate cooldown lock TTL expiring before next round
            locks.clear();
        }

        // Successful login clears counters, locks, and strike tiers back to tier 1 (1 minute)
        limiter.succeeded("src", "acc");
        for (int i = 0; i < 5; i++) {
            limiter.reserve("src", "acc");
        }
        assertThatThrownBy(() -> limiter.check("src"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("登录尝试过多，请 1 分钟后重试");
    }
}
