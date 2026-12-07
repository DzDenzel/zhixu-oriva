package com.oriva.common.auth;

/**
 * 实时设备 SSE 在线租约查询 SPI（由 {@code oriva-app} 实现，{@code oriva-account} 可选消费）。
 */
public interface DevicePresenceChecker {

    boolean hasOnlineSsePresence(long userId, long deviceId);
}
