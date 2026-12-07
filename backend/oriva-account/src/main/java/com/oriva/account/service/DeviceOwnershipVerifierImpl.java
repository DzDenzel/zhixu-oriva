package com.oriva.account.service;

import com.oriva.account.mapper.DeviceLoginApprovalMapper;
import com.oriva.account.mapper.DeviceMapper;
import com.oriva.common.auth.DeviceOwnershipVerifier;
import com.oriva.common.auth.PendingApprovalVerifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * {@code oriva-common} 实时设备在册校验与待审批令牌 DB 校验 SPI 实现。
 */
@Component
public class DeviceOwnershipVerifierImpl implements DeviceOwnershipVerifier, PendingApprovalVerifier {

    private final DeviceMapper deviceMapper;
    private final DeviceLoginApprovalMapper approvalMapper;

    @Autowired
    public DeviceOwnershipVerifierImpl(DeviceMapper deviceMapper, DeviceLoginApprovalMapper approvalMapper) {
        this.deviceMapper = deviceMapper;
        this.approvalMapper = approvalMapper;
    }

    @Override
    public boolean existsOwnedDevice(Long userId, Long deviceId) {
        if (userId == null || deviceId == null) {
            return false;
        }
        return deviceMapper.existsOwnedDevice(userId, deviceId);
    }

    @Override
    public Long findPendingApprovalExpiresAtMs(Long userId, String requestId, String pendingTokenJti) {
        if (userId == null || requestId == null || pendingTokenJti == null) {
            return null;
        }
        LocalDateTime expiresAt = approvalMapper.findPendingApprovalExpiresAt(userId, requestId, pendingTokenJti);
        if (expiresAt == null) {
            return null;
        }
        return expiresAt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
}
