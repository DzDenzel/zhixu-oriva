package com.oriva.common.auth;

/**
 * 实时设备在册校验 SPI（由 {@code oriva-account} 实现，{@code oriva-common} / {@code oriva-app} 消费）。
 */
public interface DeviceOwnershipVerifier {

    boolean existsOwnedDevice(Long userId, Long deviceId);
}
