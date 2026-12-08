package com.oriva.app.sse;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.ServletResponseWrapper;
import jakarta.servlet.http.HttpServletResponse;

import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 单个鉴权 SSE 会话状态机（有界异步队列 32 帧 / 128 KiB、零轮询迟滞精确截止定时器、独立 <=250ms 硬断流）。
 */
public final class SseSession {

    public static final int MAX_QUEUE_FRAMES = 32;
    public static final int MAX_QUEUE_BYTES = 128 * 1024;
    public static final long TERMINAL_WRITE_TIMEOUT_MS = 150L;
    public static final long HARD_ABORT_CAP_MS = 180L;
    public static final long SLOW_CONSUMER_WRITE_TIMEOUT_MS = 5_000L;

    private final String connId;
    private final long userId;
    private final Long deviceId;
    private final String apr;
    private final String tokenJti;
    private final boolean pendingApproval;
    private final long hardExpiresAtMs;
    private final boolean ttlLimitedByRotation;
    private final AsyncContext asyncContext;
    private final HttpServletResponse response;
    private final OutputStream outputStream;

    private record QueuedFrame(byte[] bytes, Runnable onWriteSuccess) {
    }

    private final Object queueLock = new Object();
    private final ArrayDeque<QueuedFrame> queue = new ArrayDeque<>();
    private int queuedBytes = 0;
    private boolean writeLoopScheduled = false;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean transportAborted = new AtomicBoolean(false);
    private final AtomicBoolean nodeSlotReleased = new AtomicBoolean(false);
    private final AtomicBoolean cleanupDispatched = new AtomicBoolean(false);

    private volatile boolean writeInProgress = false;
    private volatile Future<?> activeWriteFuture;
    private volatile ScheduledFuture<?> deadlineFuture;
    private volatile ScheduledFuture<?> abortFuture;
    private volatile SseTransportAbortedException abortedException;

    private final Runnable onHardCloseCallback;

    public SseSession(
            String connId,
            long userId,
            Long deviceId,
            String apr,
            String tokenJti,
            boolean pendingApproval,
            long hardExpiresAtMs,
            boolean ttlLimitedByRotation,
            AsyncContext asyncContext,
            HttpServletResponse response,
            OutputStream outputStream,
            Runnable onHardCloseCallback) {
        this.connId = connId;
        this.userId = userId;
        this.deviceId = deviceId;
        this.apr = apr;
        this.tokenJti = tokenJti;
        this.pendingApproval = pendingApproval;
        this.hardExpiresAtMs = hardExpiresAtMs;
        this.ttlLimitedByRotation = ttlLimitedByRotation;
        this.asyncContext = asyncContext;
        this.response = response;
        this.outputStream = outputStream;
        this.onHardCloseCallback = onHardCloseCallback;
    }

    public String getConnId() { return connId; }
    public long getUserId() { return userId; }
    public Long getDeviceId() { return deviceId; }
    public String getApr() { return apr; }
    public String getTokenJti() { return tokenJti; }
    public boolean isPendingApproval() { return pendingApproval; }
    public long getHardExpiresAtMs() { return hardExpiresAtMs; }
    public boolean isTtlLimitedByRotation() { return ttlLimitedByRotation; }
    public boolean isClosed() { return closed.get(); }
    public boolean isTransportAborted() { return transportAborted.get(); }
    public SseTransportAbortedException getAbortedException() { return abortedException; }

    public boolean markNodeSlotReleased() {
        return nodeSlotReleased.compareAndSet(false, true);
    }

    public boolean markCleanupDispatched() {
        return cleanupDispatched.compareAndSet(false, true);
    }

    public void resetCleanupDispatched() {
        cleanupDispatched.set(false);
    }

    public void setDeadlineFuture(ScheduledFuture<?> future) {
        this.deadlineFuture = future;
    }

    public void cancelDeadlineFuture() {
        ScheduledFuture<?> f = this.deadlineFuture;
        if (f != null) {
            f.cancel(false);
        }
    }

    /**
     * 入队帧并异步刷流；过期、已关闭或队列溢出时触发立即断流。
     */
    public boolean enqueueFrame(String frameText, ExecutorService writerExecutor,
                                ScheduledExecutorService abortScheduler, SseHub hub) {
        return enqueueFrame(frameText, writerExecutor, abortScheduler, hub, null);
    }

    /**
     * 入队帧并异步刷流；仅在底层 write 与 flush 成功且会话仍未关闭后执行 {@code onWriteSuccess}。
     */
    public boolean enqueueFrame(String frameText, ExecutorService writerExecutor,
                                ScheduledExecutorService abortScheduler, SseHub hub,
                                Runnable onWriteSuccess) {
        if (closed.get()) {
            return false;
        }
        // Pre-enqueue expiry gate
        if (System.currentTimeMillis() >= hardExpiresAtMs) {
            hub.terminateSessionHard(this, ttlLimitedByRotation ? "ttl_rotate" : "token_expired");
            return false;
        }
        byte[] bytes = frameText.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_QUEUE_BYTES) {
            hub.terminateSessionHard(this, "frame_too_large");
            return false;
        }
        boolean scheduleWriter = false;
        synchronized (queueLock) {
            if (closed.get()) {
                return false;
            }
            if (queue.size() >= MAX_QUEUE_FRAMES || queuedBytes + bytes.length > MAX_QUEUE_BYTES) {
                scheduleWriter = false;
            } else {
                queue.addLast(new QueuedFrame(bytes, onWriteSuccess));
                queuedBytes += bytes.length;
                if (!writeLoopScheduled) {
                    writeLoopScheduled = true;
                    scheduleWriter = true;
                }
                if (scheduleWriter) {
                    scheduleDrainTask(writerExecutor, abortScheduler, hub);
                }
                return true;
            }
        }
        // Slow consumer queue full
        hub.terminateSessionHard(this, "slow_consumer_queue_full");
        return false;
    }

    private void scheduleDrainTask(ExecutorService writerExecutor, ScheduledExecutorService abortScheduler, SseHub hub) {
        activeWriteFuture = writerExecutor.submit(() -> drainQueue(abortScheduler, hub));
    }

    private void drainQueue(ScheduledExecutorService abortScheduler, SseHub hub) {
        while (!closed.get()) {
            QueuedFrame next;
            synchronized (queueLock) {
                next = queue.pollFirst();
                if (next == null) {
                    writeLoopScheduled = false;
                    return;
                }
                queuedBytes -= next.bytes().length;
            }
            // Pre-write expiry gate
            if (System.currentTimeMillis() >= hardExpiresAtMs) {
                hub.terminateSessionHard(this, ttlLimitedByRotation ? "ttl_rotate" : "token_expired");
                return;
            }
            ScheduledFuture<?> slowWatchdog = abortScheduler.schedule(
                    () -> hub.terminateSessionHard(this, "slow_consumer_write_timeout"),
                    SLOW_CONSUMER_WRITE_TIMEOUT_MS,
                    TimeUnit.MILLISECONDS
            );
            writeInProgress = true;
            boolean writeSucceeded = false;
            try {
                outputStream.write(next.bytes());
                outputStream.flush();
                writeSucceeded = true;
            } catch (Throwable ex) {
                hub.terminateSessionHard(this, "write_error");
                return;
            } finally {
                writeInProgress = false;
                slowWatchdog.cancel(false);
            }
            if (writeSucceeded && next.onWriteSuccess() != null && !closed.get()) {
                try {
                    next.onWriteSuccess().run();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 两步硬截止底层断流（绝不阻塞等待 Redis 清理，总传输切断上限 <= 250ms）。
     */
    void executeHardShutdownStep1And2(
            String reason,
            String terminalFrame,
            ExecutorService writerExecutor,
            ScheduledExecutorService abortScheduler,
            Runnable asyncRedisCleanupTask) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        cancelDeadlineFuture();
        synchronized (queueLock) {
            queue.clear();
            queuedBytes = 0;
            writeLoopScheduled = false;
        }
        if (onHardCloseCallback != null) {
            onHardCloseCallback.run();
        }
        // Arm independent <= 250ms hard transport abort watchdog BEFORE touching anything else
        abortFuture = abortScheduler.schedule(
                () -> forceAbortTransport(reason),
                HARD_ABORT_CAP_MS,
                TimeUnit.MILLISECONDS
        );
        // Dispatch Redis ZREM/DEL cleanup asynchronously (never block socket close on Redis)
        asyncRedisCleanupTask.run();

        // Step 2: if writer is busy/blocked, immediately cancel + close transport; if idle and terminal frame provided, try <= 150ms bounded write
        if (writeInProgress || terminalFrame == null) {
            forceAbortTransport(reason);
            return;
        }

        byte[] termBytes = terminalFrame.getBytes(StandardCharsets.UTF_8);
        ScheduledFuture<?> termTimeout = abortScheduler.schedule(
                () -> forceAbortTransport(reason),
                TERMINAL_WRITE_TIMEOUT_MS,
                TimeUnit.MILLISECONDS
        );
        activeWriteFuture = writerExecutor.submit(() -> {
            writeInProgress = true;
            try {
                if (!transportAborted.get()) {
                    outputStream.write(termBytes);
                    outputStream.flush();
                }
            } catch (Throwable ignored) {
                // Socket already closed or client gone.
            } finally {
                writeInProgress = false;
                termTimeout.cancel(false);
                forceAbortTransport(reason);
            }
        });
    }

    public void forceAbortTransport(String reason) {
        if (!transportAborted.compareAndSet(false, true)) {
            return;
        }
        this.abortedException = new SseTransportAbortedException(reason);
        ScheduledFuture<?> af = this.abortFuture;
        if (af != null) {
            af.cancel(false);
        }
        Future<?> wf = this.activeWriteFuture;
        if (wf != null) {
            wf.cancel(true);
        }
        closeUnderlyingTomcatSocketIfPresent(response);
        try {
            outputStream.close();
        } catch (Throwable ignored) {
        }
        try {
            if (asyncContext != null) {
                asyncContext.complete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void closeUnderlyingTomcatSocketIfPresent(ServletResponse response) {
        ServletResponse current = response;
        while (current instanceof ServletResponseWrapper wrapper) {
            current = wrapper.getResponse();
        }
        if (current == null) {
            return;
        }
        try {
            Class<?> respFacadeClass = current.getClass();
            if ("org.apache.catalina.connector.ResponseFacade".equals(respFacadeClass.getName())) {
                var field = respFacadeClass.getDeclaredField("response");
                field.setAccessible(true);
                current = (ServletResponse) field.get(current);
            }
            if (current != null && "org.apache.catalina.connector.Response".equals(current.getClass().getName())) {
                Method getCoyote = current.getClass().getMethod("getCoyoteResponse");
                Object coyoteResponse = getCoyote.invoke(current);
                if (coyoteResponse != null) {
                    Class<?> actionCodeClass = Class.forName("org.apache.coyote.ActionCode");
                    Object closeNow = Enum.valueOf((Class<Enum>) actionCodeClass, "CLOSE_NOW");
                    Method actionMethod = coyoteResponse.getClass().getMethod("action", actionCodeClass, Object.class);
                    actionMethod.invoke(coyoteResponse, closeNow, null);
                }
            }
        } catch (Throwable ignored) {
            // Non-Tomcat servlet container or mock response: OutputStream.close() + AsyncContext.complete() suffices.
        }
    }
}
