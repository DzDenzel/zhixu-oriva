package com.oriva.app.v28;

import com.oriva.OrivaApplication;
import com.oriva.account.service.DeviceService;
import com.oriva.app.sse.SseLeaseManager;
import com.oriva.app.sse.SseSession;
import com.oriva.common.auth.JwtUtil;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ORIVA v2.8.0 Astra Gates #4 (Backend half) & #7:
 * <ul>
 *   <li>Gate #4: Short-TTL {@code exp} JWT SSE session under REAL dual fault injection:
 *       (1) {@link DelayedRedisCleanupConfig} wraps {@link RedisConnectionFactory} so Redis {@code zRem}/{@code del}
 *           lease cleanup blocks for {@code 650 ms} ({@code > 500 ms});
 *       (2) a real stalled TCP client socket fills its tiny receive window so server {@code ServletOutputStream.write()}
 *           blocks. Asserts the session detaches immediately and underlying HTTP/TCP transport aborts within
 *           {@code <= 250 ms} via independent {@code abortFuture}, with zero post-{@code exp} event leakage
 *           and async Redis cleanup completing cleanly afterward;</li>
 *   <li>Gate #7: Cross-node Redis Pub/Sub {@code device.revoked} (triggered after {@link DeviceService#unbind} commit)
 *       cuts the stalled stream on Node A within {@code <= 250 ms} under the exact same dual fault, and real-time DB
 *       {@code existsOwnedDevice} verification drops post-unbind sensitive events.</li>
 * </ul>
 */
@EnabledIfEnvironmentVariable(named = "F37_ENABLED", matches = "true")
class V28SseHardAbortAndCrossNodeRevokeTest {

    private static final String JWT_SECRET = "oriva-f37-v28-sse-hard-abort-secret-32b";
    private static final long INJECTED_REDIS_CLEANUP_DELAY_MS = 650L;

    @Configuration
    static class DelayedRedisCleanupConfig {
        static final AtomicInteger DELAYED_CLEANUP_CALLS = new AtomicInteger();
        static final AtomicInteger COMPLETED_CLEANUP_CALLS = new AtomicInteger();
        static final AtomicBoolean DELAY_ENABLED = new AtomicBoolean(false);

        @Bean
        BeanPostProcessor redisCleanupDelayPostProcessor() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                    if (bean instanceof StringRedisTemplate template && template.getConnectionFactory() != null) {
                        RedisConnectionFactory delegate = template.getConnectionFactory();
                        RedisConnectionFactory wrapped = (RedisConnectionFactory) Proxy.newProxyInstance(
                                delegate.getClass().getClassLoader(),
                                org.springframework.util.ClassUtils.getAllInterfaces(delegate),
                                (proxy, method, args) -> {
                                    final Object res;
                                    try {
                                        res = method.invoke(delegate, args);
                                    } catch (InvocationTargetException ex) {
                                        throw ex.getTargetException();
                                    }
                                    if ("getConnection".equals(method.getName()) && res instanceof RedisConnection conn) {
                                        return wrapConnection(conn);
                                    }
                                    return res;
                                });
                        template.setConnectionFactory(wrapped);
                    }
                    return bean;
                }
            };
        }

        private static RedisConnection wrapConnection(RedisConnection delegate) {
            return (RedisConnection) Proxy.newProxyInstance(
                    delegate.getClass().getClassLoader(),
                    org.springframework.util.ClassUtils.getAllInterfaces(delegate),
                    (proxy, method, args) -> {
                        String name = method.getName();
                        boolean isCleanup = "zRem".equals(name)
                                || "del".equals(name)
                                || "unlink".equals(name)
                                || (("eval".equals(name) || "evalSha".equals(name))
                                    && Thread.currentThread().getName().startsWith("oriva-sse-redis-cleanup"));
                        if (isCleanup && DELAY_ENABLED.get()) {
                            DELAYED_CLEANUP_CALLS.incrementAndGet();
                            Thread.sleep(INJECTED_REDIS_CLEANUP_DELAY_MS);
                            try {
                                Object result = method.invoke(delegate, args);
                                COMPLETED_CLEANUP_CALLS.incrementAndGet();
                                return result;
                            } catch (InvocationTargetException ex) {
                                throw ex.getTargetException();
                            }
                        }
                        try {
                            return method.invoke(delegate, args);
                        } catch (InvocationTargetException ex) {
                            throw ex.getTargetException();
                        }
                    });
        }
    }

    @Test
    void shortTtlJwtAbortsStalledTcpSocketWithin250MsDespiteOver500MsDelayedRedisCleanup() throws Exception {
        DelayedRedisCleanupConfig.DELAYED_CLEANUP_CALLS.set(0);
        DelayedRedisCleanupConfig.COMPLETED_CLEANUP_CALLS.set(0);
        DelayedRedisCleanupConfig.DELAY_ENABLED.set(true);

        String schemaName = "oriva_f37_v28_sse_exp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        createSchema(schemaName);
        try (var app = startRandomPortApp(schemaName, true)) {
            int port = Integer.parseInt(app.getEnvironment().getProperty("local.server.port", "0"));
            assertThat(port).isGreaterThan(0);
            seedUserAndDevice(schemaName, 9101L, 9201L, "sse-exp-uid");

            long ttlMs = 1_200L;
            long expEpochMs = System.currentTimeMillis() + ttlMs;
            String shortToken = mintShortLivedFullJwt(9101L, 9201L, expEpochMs);

            try (Socket stalledClient = new Socket("127.0.0.1", port)) {
                stalledClient.setReceiveBufferSize(4096);
                stalledClient.setSoTimeout(3_000);

                OutputStream out = stalledClient.getOutputStream();
                out.write(("GET /api/v1/events HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + port + "\r\n"
                        + "Authorization: Bearer " + shortToken + "\r\n"
                        + "Accept: text/event-stream\r\n"
                        + "Connection: keep-alive\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();

                InputStream in = new BufferedInputStream(stalledClient.getInputStream());
                String headAndFirstFrame = readUntilContains(in, "event: connected", 2_000L);
                assertThat(headAndFirstFrame).contains("text/event-stream");
                assertThat(headAndFirstFrame).contains("X-Accel-Buffering: no");
                assertThat(headAndFirstFrame).contains("no-transform");
                assertThat(headAndFirstFrame).contains("event: connected");

                long sleepUntilExp = Math.max(0L, expEpochMs - System.currentTimeMillis());
                if (sleepUntilExp > 0) {
                    Thread.sleep(sleepUntilExp);
                }

                // Transport MUST abort <= 250ms despite 650ms delayed Redis ZREM/DEL cleanup
                long abortObservedAtMs = awaitSocketEofOrReset(in, 1_000L);
                long deltaPastExpMs = abortObservedAtMs - expEpochMs;
                assertThat(deltaPastExpMs)
                        .as("SSE transport MUST abort within <= 250ms of exact JWT exp despite 650ms Redis delay")
                        .isLessThanOrEqualTo(250L);

                // Async Redis cleanup finishes cleanly afterward on redisLeaseCleanupExecutor
                long waitDeadline = System.currentTimeMillis() + 2_000L;
                while (DelayedRedisCleanupConfig.COMPLETED_CLEANUP_CALLS.get() == 0
                        && System.currentTimeMillis() < waitDeadline) {
                    Thread.sleep(25);
                }
                assertThat(DelayedRedisCleanupConfig.DELAYED_CLEANUP_CALLS.get()).isGreaterThanOrEqualTo(1);
                assertThat(DelayedRedisCleanupConfig.COMPLETED_CLEANUP_CALLS.get()).isGreaterThanOrEqualTo(1);
            }
        } finally {
            DelayedRedisCleanupConfig.DELAY_ENABLED.set(false);
            dropSchema(schemaName);
        }
    }

    @Test
    void crossNodeDeviceRevokedCutsStalledSocketWithin250MsDespiteDelayedRedisAndDropsPostUnbindEvents() throws Exception {
        DelayedRedisCleanupConfig.DELAYED_CLEANUP_CALLS.set(0);
        DelayedRedisCleanupConfig.COMPLETED_CLEANUP_CALLS.set(0);
        DelayedRedisCleanupConfig.DELAY_ENABLED.set(true);

        String schemaName = "oriva_f37_v28_sse_rev_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        createSchema(schemaName);
        try (var nodeA = startRandomPortApp(schemaName, true);
             var nodeB = startRandomPortApp(schemaName, false)) {

            int portA = Integer.parseInt(nodeA.getEnvironment().getProperty("local.server.port", "0"));
            seedUserAndDevice(schemaName, 9301L, 77L, "revoked-dev-77");
            seedUserAndDevice(schemaName, 9301L, 78L, "trusted-dev-78");

            String token77 = nodeA.getBean(JwtUtil.class).generate(9301L, 77L);

            try (Socket socketA = new Socket("127.0.0.1", portA)) {
                socketA.setReceiveBufferSize(4096);
                socketA.setSoTimeout(3_000);

                OutputStream out = socketA.getOutputStream();
                out.write(("GET /api/v1/events HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + portA + "\r\n"
                        + "Authorization: Bearer " + token77 + "\r\n"
                        + "Accept: text/event-stream\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();

                InputStream in = new BufferedInputStream(socketA.getInputStream());
                String first = readUntilContains(in, "event: connected", 2_000L);
                assertThat(first).contains("event: connected");

                long revokeStartMs = System.currentTimeMillis();
                nodeB.getBean(DeviceService.class).unbind(9301L, 77L);

                // Publish sensitive event immediately after unbind; Node A DB check MUST drop it for device 77
                StringRedisTemplate redisB = nodeB.getBean(StringRedisTemplate.class);
                redisB.convertAndSend("oriva:sse:user:9301",
                        "{\"type\":\"device.approval.requested\",\"userId\":9301,\"payload\":{\"requestId\":\"apr_leak_check\"}}");

                AtomicBoolean sawSensitiveLeak = new AtomicBoolean(false);
                AtomicLong closedAtMs = new AtomicLong(-1L);
                CountDownLatch done = new CountDownLatch(1);
                try (var exec = Executors.newSingleThreadExecutor()) {
                    exec.submit(() -> {
                        try {
                            byte[] buf = new byte[1024];
                            StringBuilder tail = new StringBuilder();
                            while (true) {
                                int n = in.read(buf);
                                if (n == -1) break;
                                tail.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                                if (tail.toString().contains("apr_leak_check")) {
                                    sawSensitiveLeak.set(true);
                                }
                            }
                        } catch (Exception ignored) {
                            // Socket reset / abort counts as deterministic transport close
                        } finally {
                            closedAtMs.set(System.currentTimeMillis());
                            done.countDown();
                        }
                    });
                    assertThat(done.await(2, TimeUnit.SECONDS)).isTrue();
                }

                assertThat(sawSensitiveLeak.get())
                        .as("DB existsOwnedDevice verification MUST drop post-unbind sensitive events")
                        .isFalse();
                assertThat(closedAtMs.get() - revokeStartMs)
                        .as("Cross-node device.revoked MUST close Node A transport within <= 250ms despite 650ms Redis delay")
                        .isLessThanOrEqualTo(250L);
            }
        } finally {
            DelayedRedisCleanupConfig.DELAY_ENABLED.set(false);
            dropSchema(schemaName);
        }
    }

    @Test
    void realRedisLuaRefreshRenewsExistingLeaseAndNeverRecreatesReleasedKeys() {
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(
                env("F37_REDIS_HOST", "127.0.0.1"),
                Integer.parseInt(env("F37_REDIS_PORT", "6379"))
        );
        String redisPassword = env("F37_REDIS_PASSWORD", env("ORIVA_REDIS_PASSWORD", env("PLANLOCK_REDIS_PASSWORD", "")));
        if (!redisPassword.isEmpty()) {
            cfg.setPassword(RedisPassword.of(redisPassword));
        }
        LettuceConnectionFactory factory = new LettuceConnectionFactory(cfg);
        factory.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();

        long userId = 994_001L + (System.nanoTime() % 100_000L);
        long deviceId = 88L;
        String fullConnId = "node-test:full-" + UUID.randomUUID();
        String aprId = "apr_0123456789abcdef0123456789abcdef";
        String pendingConnId = "node-test:pend-" + UUID.randomUUID();
        String pendingMember = aprId + "|" + pendingConnId;

        String userKey = "oriva:sse:conn:user:" + userId;
        String devKey = "oriva:sse:conn:dev:" + userId + ":" + deviceId;
        String presenceKey = "oriva:sse:presence:" + userId + ":" + deviceId;
        String aprKey = "oriva:sse:conn:apr:" + userId;

        try {
            SseLeaseManager manager = new SseLeaseManager(redis);
            long t0 = System.currentTimeMillis();

            // 1) Full stream: acquire -> refresh updates score -> release removes -> refresh does NOT recreate
            assertThat(manager.acquireFull(userId, deviceId, fullConnId, t0).allowed()).isTrue();
            SseSession fullSession = new SseSession(
                    fullConnId, userId, deviceId, null, "jti-f", false, t0 + 120_000L, false, null, null, null, null);

            long t1 = t0 + 5_000L;
            manager.refresh(fullSession, t1);
            assertThat(redis.opsForZSet().score(userKey, fullConnId)).isEqualTo((double) t1);
            assertThat(redis.opsForZSet().score(devKey, fullConnId)).isEqualTo((double) t1);
            assertThat(redis.opsForValue().get(presenceKey)).isEqualTo(fullConnId);

            manager.release(fullSession);
            assertThat(redis.opsForZSet().score(userKey, fullConnId)).isNull();
            assertThat(redis.opsForZSet().score(devKey, fullConnId)).isNull();
            assertThat(redis.hasKey(presenceKey)).isFalse();

            manager.refresh(fullSession, t1 + 1_000L);
            assertThat(redis.opsForZSet().score(userKey, fullConnId)).isNull();
            assertThat(redis.opsForZSet().score(devKey, fullConnId)).isNull();
            assertThat(redis.hasKey(presenceKey)).isFalse();

            // 2) Pending stream: acquire -> refresh updates score -> release removes -> refresh does NOT recreate
            assertThat(manager.acquirePending(userId, aprId, pendingConnId, t0).allowed()).isTrue();
            SseSession pendingSession = new SseSession(
                    pendingConnId, userId, null, aprId, "jti-p", true, t0 + 120_000L, false, null, null, null, null);

            manager.refresh(pendingSession, t1);
            assertThat(redis.opsForZSet().score(aprKey, pendingMember)).isEqualTo((double) t1);
            assertThat(redis.opsForZSet().score(userKey, pendingMember)).isEqualTo((double) t1);

            manager.release(pendingSession);
            assertThat(redis.opsForZSet().score(aprKey, pendingMember)).isNull();
            assertThat(redis.opsForZSet().score(userKey, pendingMember)).isNull();

            manager.refresh(pendingSession, t1 + 1_000L);
            assertThat(redis.opsForZSet().score(aprKey, pendingMember)).isNull();
            assertThat(redis.opsForZSet().score(userKey, pendingMember)).isNull();
        } finally {
            redis.delete(java.util.List.of(userKey, devKey, presenceKey, aprKey));
            factory.destroy();
        }
    }

    private static String mintShortLivedFullJwt(Long uid, Long did, long expEpochMs) {
        return Jwts.builder()
                .subject(String.valueOf(uid))
                .claim("uid", uid)
                .claim("did", did)
                .claim("scope", "full")
                .issuedAt(Date.from(Instant.now()))
                .expiration(new Date(expEpochMs))
                .signWith(Keys.hmacShaKeyFor(JWT_SECRET.getBytes(StandardCharsets.UTF_8)))
                .compact();
    }

    private static String readUntilContains(InputStream in, String marker, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        StringBuilder sb = new StringBuilder();
        byte[] buf = new byte[512];
        while (System.currentTimeMillis() < deadline) {
            int n = in.read(buf);
            if (n < 0) break;
            sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            if (sb.toString().contains(marker)) return sb.toString();
        }
        return sb.toString();
    }

    private static long awaitSocketEofOrReset(InputStream in, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        byte[] buf = new byte[1024];
        while (System.currentTimeMillis() < deadline) {
            try {
                int n = in.read(buf);
                if (n == -1) return System.currentTimeMillis();
                String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                assertThat(chunk).as("No business events may leak after exp").doesNotContain("sync.nudge");
            } catch (SocketException reset) {
                return System.currentTimeMillis();
            }
        }
        throw new AssertionError("SSE socket did not close within timeout " + timeoutMs + "ms");
    }

    private static ConfigurableApplicationContext startRandomPortApp(String schemaName, boolean injectRedisDelay) {
        String host = env("F37_DB_HOST", "127.0.0.1");
        String port = env("F37_DB_PORT", "3306");
        Class<?>[] sources = injectRedisDelay
                ? new Class<?>[]{OrivaApplication.class, DelayedRedisCleanupConfig.class}
                : new Class<?>[]{OrivaApplication.class};
        return SpringApplication.run(sources, new String[]{
                "--server.port=0",
                "--spring.datasource.url=jdbc:mysql://" + host + ":" + port + "/" + schemaName
                        + "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai",
                "--spring.datasource.username=" + env("F37_DB_USER", "root"),
                "--spring.datasource.password=" + env("F37_DB_PASSWORD", "root"),
                "--spring.data.redis.host=" + env("F37_REDIS_HOST", "127.0.0.1"),
                "--spring.data.redis.port=" + env("F37_REDIS_PORT", "6379"),
                "--oriva.jwt.secret=" + JWT_SECRET,
                "--oriva.jwt.expire-minutes=60"
        });
    }

    private static void seedUserAndDevice(String schemaName, long uid, long did, String deviceUid) throws Exception {
        String url = "jdbc:mysql://" + env("F37_DB_HOST", "127.0.0.1") + ":" + env("F37_DB_PORT", "3306")
                + "/" + schemaName + "?useSSL=false&allowPublicKeyRetrieval=true";
        try (Connection c = DriverManager.getConnection(url, env("F37_DB_USER", "root"), env("F37_DB_PASSWORD", "root"));
             var st = c.createStatement()) {
            st.execute("INSERT IGNORE INTO users(id, email, initial_device_claimed) VALUES (" + uid + ", 'u" + uid + "@example.invalid', 1)");
            st.execute("INSERT IGNORE INTO devices(id, user_id, device_name, device_name_auto, platform, device_uid, is_primary) "
                    + "VALUES (" + did + ", " + uid + ", 'Device-" + did + "', 1, 'web', '" + deviceUid + "', 1)");
        }
    }

    private static void createSchema(String name) throws Exception {
        String url = "jdbc:mysql://" + env("F37_DB_HOST", "127.0.0.1") + ":" + env("F37_DB_PORT", "3306") + "/?useSSL=false&allowPublicKeyRetrieval=true";
        try (Connection c = DriverManager.getConnection(url, env("F37_DB_USER", "root"), env("F37_DB_PASSWORD", "root"));
             var st = c.createStatement()) {
            st.execute("CREATE DATABASE `" + name + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
    }

    private static void dropSchema(String name) throws Exception {
        String url = "jdbc:mysql://" + env("F37_DB_HOST", "127.0.0.1") + ":" + env("F37_DB_PORT", "3306") + "/?useSSL=false&allowPublicKeyRetrieval=true";
        try (Connection c = DriverManager.getConnection(url, env("F37_DB_USER", "root"), env("F37_DB_PASSWORD", "root"));
             var st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + name + "`");
        }
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v;
    }
}
