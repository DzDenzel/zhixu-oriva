package com.oriva.app.setup;

import com.oriva.account.dto.*;
import com.oriva.account.entity.*;
import com.oriva.account.mapper.*;
import com.oriva.account.service.AuthService;
import com.oriva.common.BusinessException;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.context.request.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DeploymentAuthLimitTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(RegistrationPolicyTest.Config.class)
            .withPropertyValues("oriva.deployment.enabled=true");

    @AfterEach void clearRequest() { RequestContextHolder.resetRequestAttributes(); }
    private void source(String address) {
        var request = new MockHttpServletRequest(); request.setRemoteAddr(address);
        request.addHeader("X-Forwarded-For", UUID.randomUUID().toString());
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }
    @SuppressWarnings("unchecked")
    private Map<String, Object> storage(StringRedisTemplate redis) {
        Map<String, Object> state = new java.util.concurrent.ConcurrentHashMap<>();
        long[] steps = {60L, 120L, 300L, 900L};
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(call -> {
            RedisScript<Long> script = call.getArgument(0); List<String> keys = call.getArgument(1);
            // Enforce single-principal hash tag invariant on every Redis Lua execution
            String firstTag = keys.getFirst().substring(keys.getFirst().indexOf('{') + 1, keys.getFirst().indexOf('}'));
            assertThat(firstTag).isNotBlank();
            for (String k : keys) {
                assertThat(k.substring(k.indexOf('{') + 1, k.indexOf('}'))).isEqualTo(firstTag);
            }
            String body = script.getScriptAsString();
            synchronized (state) {
                String failKey = keys.get(0);
                String lockKey = keys.get(1);
                Long lockSec = (Long) state.get(lockKey);
                if (body.contains("ZADD")) {
                    if (lockSec != null && lockSec > 0L) return -lockSec;
                    Deque<Long> zset = (Deque<Long>) state.computeIfAbsent(failKey, k -> new ArrayDeque<Long>());
                    zset.addLast(System.currentTimeMillis());
                    if (zset.size() >= 5) {
                        String tierKey = keys.get(2);
                        long tier = ((Long) state.getOrDefault(tierKey, 0L)) + 1L;
                        state.put(tierKey, tier);
                        long cooldown = steps[(int) Math.min(tier, steps.length) - 1];
                        state.put(lockKey, cooldown);
                    }
                    return 0L;
                }
                if (body.contains("DEL")) {
                    if (lockSec == null) {
                        state.remove(failKey);
                        state.remove(keys.get(2));
                        state.remove(keys.get(3));
                    }
                    return 0L;
                }
                if (lockSec != null && lockSec > 0L) return -lockSec;
                Deque<Long> zset = (Deque<Long>) state.get(failKey);
                return zset == null ? 0L : (long) zset.size();
            }
        });
        return state;
    }
    private LoginRequest login(String account, String password) {
        var req = new LoginRequest(); req.setAccount(account); req.setPassword(password);
        req.setDeviceUid("device"); req.setPlatform("android"); return req;
    }
    private String sourceKey(org.springframework.context.ApplicationContext ctx, String remote, String forwarded) {
        var request = new MockHttpServletRequest(); request.setRemoteAddr(remote);
        if (forwarded != null) request.addHeader("X-Forwarded-For", forwarded);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        return ctx.getBean(com.oriva.account.service.DeploymentAuthLimiter.class).sourceKey();
    }
    @Test void explicitProxyUsesNearestUntrustedHopAndIgnoresForgedPrefix() {
        runner.withPropertyValues("oriva.deployment.trusted-proxies=127.0.0.1,::1").run(ctx -> {
            String expected = sourceKey(ctx, "192.0.2.8", null);
            assertThat(sourceKey(ctx, "127.0.0.1", "203.0.113.99, 192.0.2.8, ::1")).isEqualTo(expected);
            assertThat(sourceKey(ctx, "127.0.0.1", "203.0.113.42, 192.0.2.8, ::1")).isEqualTo(expected);
            assertThat(sourceKey(ctx, "192.0.2.8", "203.0.113.99")).isEqualTo(expected);
        });
    }
    @Test void noConfiguredProxyKeepsRemoteAddressEvenForLoopback() {
        runner.run(ctx -> assertThat(sourceKey(ctx,"127.0.0.1","192.0.2.8"))
                .isEqualTo(sourceKey(ctx,"127.0.0.1",null)));
    }
    @Test void malformedOrOversizedForwardedChainFallsBackWithoutDnsLookup() {
        runner.withPropertyValues("oriva.deployment.trusted-proxies=127.0.0.1").run(ctx -> {
            String expected = sourceKey(ctx,"127.0.0.1",null);
            for (String header : List.of("", "192.0.2.8,", "attacker.example", "1.2.3", "999.1.1.1", "fe80::1%eth0", "a".repeat(4097))) {
                assertThat(sourceKey(ctx,"127.0.0.1",header)).as(header.substring(0,Math.min(32,header.length()))).isEqualTo(expected);
            }
        });
    }
    @Test void ipv6SourceHasOneBudgetAcrossCanonicalSpellings() {
        runner.withPropertyValues("oriva.deployment.trusted-proxies=::1").run(ctx -> {
            assertThat(sourceKey(ctx,"::1","2001:db8::8")).isEqualTo(sourceKey(ctx,"2001:db8:0:0:0:0:0:8",null));
        });
    }
    private User owner(PasswordEncoder encoder) {
        var user = new User(); user.setId(42L); user.setEmail("owner@example.org");
        user.setPasswordHash(encoder.encode("valid-password"));
        user.setSecurityAnswerHash(encoder.encode("valid-answer")); return user;
    }
    @Test void accountLimitSurvivesSourceAndAccountSpellingChanges() {
        runner.run(ctx -> {
            storage(ctx.getBean(StringRedisTemplate.class));
            var users = ctx.getBean(UserMapper.class); var service = ctx.getBean(AuthService.class);
            var owner = owner(ctx.getBean(PasswordEncoder.class));
            when(users.findByAccount(anyString())).thenReturn(owner);
            for (int i = 0; i < 5; i++) {
                source("192.0.2." + i);
                assertThatThrownBy(() -> service.login(login("owner@example.org", "wrong"))).hasMessage("账号或密码错误");
            }
            source("192.0.2.100");
            assertThatThrownBy(() -> service.login(login("OWNER@example.org ", "valid-password")))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("1 分钟");
            verify(ctx.getBean(PasswordEncoder.class), never()).matches(eq("valid-password"), anyString());
            verifyNoInteractions(ctx.getBean(DeviceMapper.class));
        });
    }
    @Test void sourceLimitSurvivesAccountAndForwardedHeaderChanges() {
        runner.run(ctx -> {
            storage(ctx.getBean(StringRedisTemplate.class)); var service = ctx.getBean(AuthService.class);
            for (int i = 0; i < 5; i++) {
                source("192.0.2.1"); final int index = i;
                assertThatThrownBy(() -> service.login(login("unknown" + index, "wrong"))).hasMessage("账号或密码错误");
            }
            clearInvocations(ctx.getBean(UserMapper.class)); source("192.0.2.1");
            assertThatThrownBy(() -> service.login(login("another", "wrong"))).hasMessageContaining("1 分钟");
            verifyNoInteractions(ctx.getBean(UserMapper.class));
        });
    }
    @Test void securityAnswerFailuresSharePasswordLimit() {
        runner.run(ctx -> {
            storage(ctx.getBean(StringRedisTemplate.class)); var service = ctx.getBean(AuthService.class);
            var owner = owner(ctx.getBean(PasswordEncoder.class));
            when(ctx.getBean(UserMapper.class).findByAccount(anyString())).thenReturn(owner);
            source("192.0.2.1");
            for (int i = 0; i < 5; i++) {
                var req = new BackupPasswordResetRequest(); req.setAccount("owner@example.org"); req.setSecurityAnswer("wrong");
                assertThatThrownBy(() -> service.resetBackupPassword(req)).hasMessage("账号或密码错误");
            }
            assertThatThrownBy(() -> service.login(login("owner@example.org", "valid-password"))).hasMessageContaining("1 分钟");
            verify(ctx.getBean(UserMapper.class), never()).updateBackupPassword(any(), any(), any(), any());
        });
    }
    @Test void successfulLoginClearsBothCountersWhenUnlockedAndPreservesConcurrentLocks() {
        runner.run(ctx -> {
            var state = storage(ctx.getBean(StringRedisTemplate.class)); var service = ctx.getBean(AuthService.class);
            var owner = owner(ctx.getBean(PasswordEncoder.class));
            when(ctx.getBean(UserMapper.class).findByAccount(anyString())).thenReturn(owner);
            doAnswer(call -> { ((Device) call.getArgument(0)).setId(7L); return 1; }).when(ctx.getBean(DeviceMapper.class)).insert(any());
            source("192.0.2.1");
            assertThatThrownBy(() -> service.login(login("owner@example.org", "wrong"))).hasMessage("账号或密码错误");
            assertThat(state).isNotEmpty();
            assertThat(service.login(login("owner@example.org", "valid-password")).getUserId()).isEqualTo(42L);
            assertThat(state).isEmpty();
            verify(ctx.getBean(StringRedisTemplate.class), never()).delete(anyCollection());
        });
    }
    @Test void redisFailureDoesNotFallBackToPasswordAuthentication() {
        runner.run(ctx -> {
            when(ctx.getBean(StringRedisTemplate.class).execute(any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("unavailable"));
            source("192.0.2.1");
            assertThatThrownBy(() -> ctx.getBean(AuthService.class).login(login("owner@example.org", "valid-password")))
                    .isInstanceOf(org.springframework.data.redis.RedisConnectionFailureException.class);
            verifyNoInteractions(ctx.getBean(UserMapper.class), ctx.getBean(DeviceMapper.class));
        });
    }

    @Test void concurrentBurstCannotCompareMoreThanFivePasswords() {
        runner.run(ctx -> {
            storage(ctx.getBean(StringRedisTemplate.class));
            var encoder = ctx.getBean(PasswordEncoder.class);
            var owner = owner(encoder);
            when(ctx.getBean(UserMapper.class).findByAccount(anyString())).thenReturn(owner);
            var compared = new java.util.concurrent.atomic.AtomicInteger();
            doAnswer(call -> { compared.incrementAndGet(); Thread.sleep(300); return false; })
                    .when(encoder).matches(anyString(), anyString());
            var ready = new java.util.concurrent.CountDownLatch(20);
            var start = new java.util.concurrent.CountDownLatch(1);
            try (var workers = java.util.concurrent.Executors.newFixedThreadPool(20)) {
                java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
                for (int i = 0; i < 20; i++) futures.add(workers.submit(() -> {
                    source("192.0.2.1"); ready.countDown();
                    try {
                        start.await();
                        assertThatThrownBy(() -> ctx.getBean(AuthService.class).login(login("owner@example.org", "wrong")))
                                .isInstanceOf(BusinessException.class);
                    } catch (InterruptedException e) { throw new RuntimeException(e); }
                    finally { RequestContextHolder.resetRequestAttributes(); }
                }));
                assertThat(ready.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue(); start.countDown();
                for (var future : futures) future.get(10, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertThat(compared.get()).isEqualTo(5);
        });
    }
}
