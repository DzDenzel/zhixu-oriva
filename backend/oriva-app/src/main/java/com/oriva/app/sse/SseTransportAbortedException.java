package com.oriva.app.sse;

/**
 * 底层 SSE 传输强断异常（用于超时/吊销/驱逐时向异步上下文或测试钩子显式标定强断原因）。
 */
public class SseTransportAbortedException extends RuntimeException {

    private final String reason;

    public SseTransportAbortedException(String reason) {
        super("SSE transport aborted: " + reason);
        this.reason = reason;
    }

    public String getReason() {
        return reason;
    }
}
