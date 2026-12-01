package com.planlock.account.service;

import com.planlock.account.entity.Device;
import com.planlock.account.mapper.DeviceMapper;
import com.planlock.account.mapper.UserMapper;
import com.planlock.common.BusinessException;
import com.planlock.common.ErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 设备管理服务（account 模块）。
 */
@Service
public class DeviceService {

    private static final long ONLINE_WINDOW_MINUTES = 5;

    private final DeviceMapper deviceMapper;
    private final UserMapper userMapper;

    @Autowired
    public DeviceService(DeviceMapper deviceMapper, UserMapper userMapper) {
        this.deviceMapper = deviceMapper;
        this.userMapper = userMapper;
    }

    DeviceService(DeviceMapper deviceMapper) {
        this(deviceMapper, null);
    }

    public List<Device> list(Long userId) {
        List<Device> devices = deviceMapper.findByUserId(userId);
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(ONLINE_WINDOW_MINUTES);
        for (Device device : devices) {
            device.setOnline(device.getLastOnlineAt() != null && device.getLastOnlineAt().isAfter(threshold));
        }
        return devices;
    }

    @Transactional
    public void setPrimary(Long userId, Long deviceId) {
        if (userMapper != null) {
            userMapper.findByIdForUpdate(userId);
        }
        List<Device> owned = deviceMapper.findByUserIdForUpdate(userId);
        Device target = null;
        if (owned != null) {
            for (Device candidate : owned) {
                if (candidate != null && deviceId.equals(candidate.getId())) {
                    target = candidate;
                    break;
                }
            }
        }
        if (target == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
        deviceMapper.clearPrimary(userId);
        if (deviceMapper.setPrimary(deviceId, userId) != 1) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
    }

    @Transactional
    public void unbind(Long userId, Long deviceId) {
        if (userMapper != null) {
            userMapper.findByIdForUpdate(userId);
        }
        Device device = deviceMapper.findByIdForUpdate(deviceId);
        if (device == null || !device.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
        if (deviceMapper.deleteOwned(deviceId, userId) != 1) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
    }
}
