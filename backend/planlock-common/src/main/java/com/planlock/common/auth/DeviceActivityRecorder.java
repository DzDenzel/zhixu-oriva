package com.planlock.common.auth;

/**
 * 已认证设备活跃记录器：用于在请求鉴权通过后异步或节流刷新设备在线状态。
 */
public interface DeviceActivityRecorder {

    /**
     * 记录已认证设备的活跃访问。
     *
     * @param userId   当前认证用户 ID
     * @param deviceId 当前认证设备 ID
     */
    void recordActivity(Long userId, Long deviceId);
}
