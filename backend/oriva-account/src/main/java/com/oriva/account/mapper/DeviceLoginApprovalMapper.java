package com.oriva.account.mapper;

import com.oriva.account.entity.DeviceLoginApproval;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * device_login_approvals 表 Mapper。
 */
@Mapper
public interface DeviceLoginApprovalMapper {

    @Insert("INSERT INTO device_login_approvals(request_id, user_id, device_uid, device_public_key, device_name, platform, "
            + "login_ip, coarse_location, verification_code_hash, decision_nonce, pending_token_jti, guest_user_id, status, expires_at) "
            + "VALUES(#{requestId}, #{userId}, #{deviceUid}, #{devicePublicKey}, #{deviceName}, #{platform}, "
            + "#{loginIp}, #{coarseLocation}, #{verificationCodeHash}, #{decisionNonce}, #{pendingTokenJti}, #{guestUserId}, #{status}, #{expiresAt})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(DeviceLoginApproval approval);

    @Select("SELECT * FROM device_login_approvals WHERE request_id = #{requestId} LIMIT 1")
    DeviceLoginApproval findByRequestId(@Param("requestId") String requestId);

    @Select("SELECT * FROM device_login_approvals WHERE request_id = #{requestId} FOR UPDATE")
    DeviceLoginApproval findByRequestIdForUpdate(@Param("requestId") String requestId);

    @Select("SELECT * FROM device_login_approvals WHERE user_id = #{userId} AND status = 'PENDING' AND expires_at > CURRENT_TIMESTAMP ORDER BY created_at DESC")
    List<DeviceLoginApproval> findPendingByUserId(@Param("userId") Long userId);

    @Select("SELECT * FROM device_login_approvals WHERE user_id = #{userId} AND status = 'PENDING' ORDER BY id FOR UPDATE")
    List<DeviceLoginApproval> findPendingByUserIdForUpdate(@Param("userId") Long userId);

    @Select("SELECT expires_at FROM device_login_approvals "
            + "WHERE user_id = #{userId} AND request_id = #{requestId} AND pending_token_jti = #{jti} "
            + "AND status = 'PENDING' AND expires_at > CURRENT_TIMESTAMP LIMIT 1")
    LocalDateTime findPendingApprovalExpiresAt(@Param("userId") Long userId,
                                               @Param("requestId") String requestId,
                                               @Param("jti") String jti);

    @Update("UPDATE device_login_approvals SET status = 'EXPIRED', resolved_at = CURRENT_TIMESTAMP "
            + "WHERE user_id = #{userId} AND status = 'PENDING' AND expires_at <= CURRENT_TIMESTAMP")
    int expireTimedOutPendingForUser(@Param("userId") Long userId);

    @Update("UPDATE device_login_approvals SET status = 'EXPIRED', resolved_at = CURRENT_TIMESTAMP "
            + "WHERE user_id = #{userId} AND device_uid = #{deviceUid} AND status = 'PENDING'")
    int expireOldPendingForDevice(@Param("userId") Long userId, @Param("deviceUid") String deviceUid);

    @Update("UPDATE device_login_approvals SET status = 'EXPIRED', resolved_at = CURRENT_TIMESTAMP "
            + "WHERE user_id = #{userId} AND status = 'PENDING'")
    int expireAllPendingForUser(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM device_login_approvals "
            + "WHERE user_id = #{userId} AND status = 'PENDING' AND expires_at > CURRENT_TIMESTAMP")
    int countActivePendingForUser(@Param("userId") Long userId);

    @Update("UPDATE device_login_approvals "
            + "SET status = #{status}, approver_device_id = #{approverDeviceId}, approval_method = #{method}, resolved_at = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND status = 'PENDING' AND expires_at > CURRENT_TIMESTAMP")
    int resolvePendingCas(@Param("id") Long id,
                          @Param("status") String status,
                          @Param("approverDeviceId") Long approverDeviceId,
                          @Param("method") String method);

    @Update("UPDATE device_login_approvals "
            + "SET status = 'CLAIMED', approved_device_id = #{approvedDeviceId}, claimed_at = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND status = 'APPROVED' AND expires_at > CURRENT_TIMESTAMP")
    int claimApprovedCas(@Param("id") Long id, @Param("approvedDeviceId") Long approvedDeviceId);

    @Update("UPDATE device_login_approvals "
            + "SET status = IF(decision_attempts + 1 >= 3, 'DENIED', status), "
            + "resolved_at = IF(decision_attempts + 1 >= 3, CURRENT_TIMESTAMP, resolved_at), "
            + "decision_attempts = decision_attempts + 1 "
            + "WHERE id = #{id} AND status = 'PENDING' AND expires_at > CURRENT_TIMESTAMP")
    int incrementDecisionAttemptsCas(@Param("id") Long id);

    @Update("UPDATE device_login_approvals "
            + "SET status = IF(fallback_attempts + 1 >= 5, 'DENIED', status), "
            + "resolved_at = IF(fallback_attempts + 1 >= 5, CURRENT_TIMESTAMP, resolved_at), "
            + "fallback_attempts = fallback_attempts + 1 "
            + "WHERE id = #{id} AND status = 'PENDING' AND expires_at > CURRENT_TIMESTAMP")
    int incrementFallbackAttemptsCas(@Param("id") Long id);

    @Delete("DELETE FROM device_login_approvals WHERE created_at < CURRENT_TIMESTAMP - INTERVAL 7 DAY LIMIT 1000")
    int cleanupExpiredOlderThan7Days();
}
