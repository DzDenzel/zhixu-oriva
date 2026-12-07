package com.oriva.account.service;

import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;

/**
 * 验证码服务：Redis 存储（常规 5 分钟 + 60 秒限频；审批兜底 OTP 使用独立命名空间且严禁任何日志输出）。
 */
@Slf4j
@Service
public class VerificationCodeService {

    private static final String KEY_PREFIX = "verify:";
    private static final String LIMIT_PREFIX = "verify:limit:";
    private static final String APPROVAL_KEY_PREFIX = "verify:approval:";
    private static final String APPROVAL_LIMIT_USER_PREFIX = "verify:approval:limit:user:";
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final Duration LIMIT_TTL = Duration.ofSeconds(60);

    private final StringRedisTemplate redis;
    private final ApprovalOtpSender approvalOtpSender;
    private final SecureRandom random = new SecureRandom();

    public VerificationCodeService(StringRedisTemplate redis) {
        this(redis, null);
    }

    @Autowired
    public VerificationCodeService(StringRedisTemplate redis,
                                   @Autowired(required = false) ApprovalOtpSender approvalOtpSender) {
        this.redis = redis;
        this.approvalOtpSender = approvalOtpSender;
    }

    public boolean isApprovalOtpDeliveryConfigured() {
        return approvalOtpSender != null && approvalOtpSender.isDeliveryConfigured();
    }

    public String issue(String account) {
        String limitKey = LIMIT_PREFIX + account;
        if (Boolean.TRUE.equals(redis.hasKey(limitKey))) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "发送过于频繁，请稍后再试");
        }
        String code = String.format("%06d", random.nextInt(1_000_000));
        redis.opsForValue().set(KEY_PREFIX + account, code, TTL);
        redis.opsForValue().set(limitKey, "1", LIMIT_TTL);
        log.info("[DEV] verification code issued for account {}: {}", account, code);
        return code;
    }

    public boolean verify(String account, String code) {
        if (account == null || code == null) {
            return false;
        }
        String stored = redis.opsForValue().get(KEY_PREFIX + account);
        return stored != null && stored.equals(code);
    }

    /**
     * 审批兜底 OTP 发送（独立命名空间 + 按 userId 60 秒冷却 + 严禁向任何日志输出 code 明文）。
     */
    public void issueForApproval(Long userId, String requestId, String boundContact) {
        if (!isApprovalOtpDeliveryConfigured()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "当前实例未配置验证码投递通道");
        }
        if (userId == null || requestId == null || requestId.isBlank() || boundContact == null || boundContact.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "账号未绑定可用于兜底验证的联系方式");
        }
        String limitKey = APPROVAL_LIMIT_USER_PREFIX + userId;
        if (Boolean.TRUE.equals(redis.hasKey(limitKey))) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "验证码发送过于频繁，请稍后再试");
        }
        String code = String.format("%06d", random.nextInt(1_000_000));
        String hash = hashApprovalOtp(requestId, code);
        redis.opsForValue().set(APPROVAL_KEY_PREFIX + requestId, hash, TTL);
        redis.opsForValue().set(limitKey, "1", LIMIT_TTL);
        approvalOtpSender.sendApprovalCode(boundContact, requestId, code);
    }

    /**
     * 无锁预检审批 OTP（不消费，供阶段一失败计次前校验）。
     */
    public boolean matchesForApproval(String requestId, String code) {
        if (requestId == null || code == null || redis == null) {
            return false;
        }
        String storedHash = redis.opsForValue().get(APPROVAL_KEY_PREFIX + requestId);
        if (storedHash == null || storedHash.isBlank()) {
            return false;
        }
        String expectedHash = hashApprovalOtp(requestId, code);
        return MessageDigest.isEqual(
                storedHash.getBytes(StandardCharsets.UTF_8),
                expectedHash.getBytes(StandardCharsets.UTF_8)
        );
    }

    /**
     * 阶段二写事务内单次原子校验并删除审批 OTP（GETDEL 语义）。
     */
    public boolean verifyAndConsumeForApproval(String requestId, String code) {
        if (requestId == null || code == null || redis == null) {
            return false;
        }
        String storedHash = redis.opsForValue().getAndDelete(APPROVAL_KEY_PREFIX + requestId);
        if (storedHash == null || storedHash.isBlank()) {
            return false;
        }
        String expectedHash = hashApprovalOtp(requestId, code);
        return MessageDigest.isEqual(
                storedHash.getBytes(StandardCharsets.UTF_8),
                expectedHash.getBytes(StandardCharsets.UTF_8)
        );
    }

    public static String hashApprovalOtp(String requestId, String code) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((requestId + ":otp:" + code).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
