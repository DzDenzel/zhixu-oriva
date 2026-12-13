package com.oriva.account.service;

import com.oriva.account.dto.BindPublicKeyRequest;
import com.oriva.account.entity.Device;
import com.oriva.account.mapper.DeviceMapper;
import com.oriva.account.mapper.UserMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.CoarseLocationResolver;
import com.oriva.common.ErrorCode;
import com.oriva.common.SseEventPublisher;
import com.oriva.common.auth.EcdsaPopVerifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
    private final ThrottledDeviceActivityRecorder activityRecorder;
    private final LoginChallengeService loginChallengeService;
    private final SseEventPublisher sseEventPublisher;

    @Autowired
    public DeviceService(DeviceMapper deviceMapper,
                         UserMapper userMapper,
                         @Autowired(required = false) ThrottledDeviceActivityRecorder activityRecorder,
                         @Autowired(required = false) LoginChallengeService loginChallengeService,
                         @Autowired(required = false) SseEventPublisher sseEventPublisher) {
        this.deviceMapper = deviceMapper;
        this.userMapper = userMapper;
        this.activityRecorder = activityRecorder;
        this.loginChallengeService = loginChallengeService;
        this.sseEventPublisher = sseEventPublisher;
    }

    public DeviceService(DeviceMapper deviceMapper,
                         UserMapper userMapper,
                         ThrottledDeviceActivityRecorder activityRecorder) {
        this(deviceMapper, userMapper, activityRecorder, null, null);
    }

    public DeviceService(DeviceMapper deviceMapper, UserMapper userMapper) {
        this(deviceMapper, userMapper, null, null, null);
    }

    DeviceService(DeviceMapper deviceMapper) {
        this(deviceMapper, null, null, null, null);
    }

    public List<Device> list(Long userId) {
        List<Device> devices = deviceMapper.findByUserId(userId);
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(ONLINE_WINDOW_MINUTES);
        for (Device device : devices) {
            device.setOnline(device.getLastOnlineAt() != null && device.getLastOnlineAt().isAfter(threshold));
            if (device.getLastLoginIp() != null) {
                device.setLastLoginIp(CoarseLocationResolver.maskIpForDisplay(device.getLastLoginIp()));
            }
            if (device.getLastLoginLocation() == null && device.getLastLoginIp() != null) {
                device.setLastLoginLocation(CoarseLocationResolver.resolveLocation(device.getLastLoginIp()));
            }
        }
        return devices;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void setPrimary(Long userId, Long deviceId) {
        if (userMapper != null) {
            userMapper.findByIdForUpdate(userId);
        }
        Device target = deviceMapper.findByIdForUpdate(deviceId);
        if (target == null || !userId.equals(target.getUserId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
        deviceMapper.clearPrimary(userId);
        if (deviceMapper.setPrimary(deviceId, userId) != 1) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void setPrimary(Long userId, Long actorDeviceId, Long deviceId) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (actorDeviceId == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅主设备可执行解绑或变更主设备操作");
        }
        if (userMapper != null) {
            userMapper.findByIdForUpdate(userId);
        }
        List<Device> owned = deviceMapper.findByUserIdForUpdate(userId);
        assertCanOperateDevices(owned, actorDeviceId);
        Device target = owned.stream()
                .filter(d -> deviceId != null && deviceId.equals(d.getId()))
                .findFirst()
                .orElse(null);
        if (target == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
        deviceMapper.clearPrimary(userId);
        if (deviceMapper.setPrimary(deviceId, userId) != 1) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
    }

    /**
     * 解绑设备：严禁重置 users.initial_device_claimed 为 0；事务提交后广播 SSE device.revoked 跨节点立即断流。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void unbind(Long userId, Long deviceId) {
        if (userMapper != null) {
            userMapper.findByIdForUpdate(userId);
        }
        Device device = deviceMapper.findByIdForUpdate(deviceId);
        if (device == null || !device.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
        deleteOwnedAndNotify(userId, deviceId);
    }

    /**
     * 主设备校验解绑设备：严禁重置 users.initial_device_claimed 为 0；事务提交后广播 SSE device.revoked 跨节点立即断流。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void unbind(Long userId, Long actorDeviceId, Long deviceId) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (actorDeviceId == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅主设备可执行解绑或变更主设备操作");
        }
        if (userMapper != null) {
            userMapper.findByIdForUpdate(userId);
        }
        List<Device> owned = deviceMapper.findByUserIdForUpdate(userId);
        assertCanOperateDevices(owned, actorDeviceId);
        Device target = owned.stream()
                .filter(d -> deviceId != null && deviceId.equals(d.getId()))
                .findFirst()
                .orElse(null);
        if (target == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
        if (Boolean.TRUE.equals(target.getIsPrimary()) && owned.size() > 1) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "请先将主设备权限转移给其他设备，再解绑当前主设备");
        }
        deleteOwnedAndNotify(userId, deviceId);
    }

    private void assertCanOperateDevices(List<Device> owned, Long actorDeviceId) {
        boolean actorOwned = owned != null && owned.stream().anyMatch(d -> actorDeviceId.equals(d.getId()));
        if (!actorOwned) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "当前设备会话无效");
        }
        Device primary = owned.stream()
                .filter(d -> Boolean.TRUE.equals(d.getIsPrimary()))
                .findFirst()
                .orElse(null);
        if (primary == null && owned.size() > 1) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "账号主设备状态异常，请先通过管理员恢复主设备权限");
        }
        if (primary != null && !primary.getId().equals(actorDeviceId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅主设备可执行解绑或变更主设备操作");
        }
    }

    private void deleteOwnedAndNotify(Long userId, Long deviceId) {
        if (deviceMapper.deleteOwned(deviceId, userId) != 1) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
        if (activityRecorder != null) {
            activityRecorder.evict(userId, deviceId);
        }
        if (sseEventPublisher != null) {
            runAfterCommit(() -> sseEventPublisher.publishDeviceRevoked(userId, deviceId, "UNBOUND_BY_USER"));
        }
    }

    /**
     * 存量已登录设备平滑补绑 ECDSA P-256 公钥（仅允许 device_public_key IS NULL 首次写入或同钥幂等确认；不同公钥返 1409）。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void bindCurrentDevicePublicKey(Long userId, Long deviceId, BindPublicKeyRequest req) {
        if (userId == null || deviceId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        String normalizedKey = EcdsaPopVerifier.normalizeAndValidatePublicKey(req.getDevicePublicKey());
        if (normalizedKey == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "设备公钥格式无效");
        }
        if (userMapper != null) {
            userMapper.findByIdForUpdate(userId);
        }
        Device device = deviceMapper.findByIdForUpdate(deviceId);
        if (device == null || !userId.equals(device.getUserId()) || device.getDeviceUid() == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (device.getDevicePublicKey() != null && !device.getDevicePublicKey().isBlank()) {
            if (device.getDevicePublicKey().equals(normalizedKey)) {
                return;
            }
            throw new BusinessException(ErrorCode.VERSION_CONFLICT, "设备已绑定其他密钥，不可直接覆写");
        }
        if (loginChallengeService == null) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "挑战服务不可用");
        }
        String nonce = loginChallengeService.consumeChallengeNonce(req.getChallengeId(), device.getDeviceUid());
        if (nonce == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备密钥挑战已失效，请重试");
        }
        String canonicalPayload = "ORIVA-BIND-KEY-V1\n"
                + userId + "\n"
                + device.getId() + "\n"
                + device.getDeviceUid() + "\n"
                + req.getChallengeId().trim() + "\n"
                + nonce;
        if (!EcdsaPopVerifier.verify(normalizedKey, canonicalPayload, req.getDeviceSignature())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "设备私钥持有证明验签失败");
        }
        if (deviceMapper.bindPublicKeyIfNull(device.getId(), userId, normalizedKey) != 1) {
            Device reloaded = deviceMapper.findByIdForUpdate(deviceId);
            if (reloaded != null && normalizedKey.equals(reloaded.getDevicePublicKey())) {
                return;
            }
            throw new BusinessException(ErrorCode.VERSION_CONFLICT, "设备已绑定其他密钥，不可直接覆写");
        }
    }

    private static void runAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }
}
