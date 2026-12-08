package com.oriva.account.mapper;

import com.oriva.account.entity.Device;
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
 * devices 表 Mapper。
 */
@Mapper
public interface DeviceMapper {

    @Select("SELECT * FROM devices WHERE id = #{id}")
    Device findById(@Param("id") Long id);

    @Select("SELECT * FROM devices WHERE id = #{id} FOR UPDATE")
    Device findByIdForUpdate(@Param("id") Long id);

    @Select("SELECT * FROM devices WHERE device_uid = #{deviceUid} LIMIT 1")
    Device findByDeviceUid(@Param("deviceUid") String deviceUid);

    @Select("SELECT * FROM devices WHERE user_id = #{userId}")
    List<Device> findByUserId(@Param("userId") Long userId);

    @Select("SELECT * FROM devices WHERE user_id = #{userId} ORDER BY id FOR UPDATE")
    List<Device> findByUserIdForUpdate(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM devices WHERE user_id = #{userId}")
    int countByUserId(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) > 0 FROM devices WHERE id = #{deviceId} AND user_id = #{userId}")
    boolean existsOwnedDevice(@Param("userId") Long userId, @Param("deviceId") Long deviceId);

    @Insert("INSERT INTO devices(user_id, device_name, device_name_auto, platform, device_uid, device_public_key, is_primary, last_online_at, last_login_at, last_login_ip, last_login_location, approved_at, approved_by_device_id) "
            + "VALUES(#{userId}, #{deviceName}, #{deviceNameAuto}, #{platform}, #{deviceUid}, #{devicePublicKey}, #{isPrimary}, #{lastOnlineAt}, #{lastLoginAt}, #{lastLoginIp}, #{lastLoginLocation}, #{approvedAt}, #{approvedByDeviceId})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(Device device);

    @Update("UPDATE devices SET device_name = #{deviceName}, device_name_auto = #{deviceNameAuto}, platform = #{platform}, "
            + "is_primary = #{isPrimary}, last_online_at = #{lastOnlineAt}, last_login_at = COALESCE(#{lastLoginAt}, last_login_at), "
            + "last_login_ip = COALESCE(#{lastLoginIp}, last_login_ip), last_login_location = COALESCE(#{lastLoginLocation}, last_login_location), "
            + "approved_at = COALESCE(#{approvedAt}, approved_at), approved_by_device_id = COALESCE(#{approvedByDeviceId}, approved_by_device_id) "
            + "WHERE id = #{id} AND user_id = #{userId}")
    int updateOwned(Device device);

    @Update("UPDATE devices SET user_id = #{device.userId}, device_name = #{device.deviceName}, "
            + "device_name_auto = #{device.deviceNameAuto}, platform = #{device.platform}, "
            + "is_primary = #{device.isPrimary}, last_online_at = #{device.lastOnlineAt}, "
            + "device_public_key = COALESCE(#{device.devicePublicKey}, device_public_key), "
            + "last_login_at = COALESCE(#{device.lastLoginAt}, last_login_at), "
            + "last_login_ip = COALESCE(#{device.lastLoginIp}, last_login_ip), "
            + "last_login_location = COALESCE(#{device.lastLoginLocation}, last_login_location), "
            + "approved_at = COALESCE(#{device.approvedAt}, approved_at), "
            + "approved_by_device_id = #{device.approvedByDeviceId} "
            + "WHERE id = #{device.id} AND user_id = #{fromUserId}")
    int transferOwned(@Param("device") Device device, @Param("fromUserId") Long fromUserId);

    @Update("UPDATE devices SET device_public_key = #{publicKey} "
            + "WHERE id = #{id} AND user_id = #{userId} AND device_public_key IS NULL")
    int bindPublicKeyIfNull(@Param("id") Long id, @Param("userId") Long userId, @Param("publicKey") String publicKey);

    @Update("UPDATE devices SET last_online_at = #{at} WHERE id = #{id} AND user_id = #{userId}")
    int touch(@Param("id") Long id, @Param("userId") Long userId, @Param("at") LocalDateTime at);

    @Update("UPDATE devices SET last_online_at = #{at}, last_login_at = #{at}, last_login_ip = #{ip}, "
            + "last_login_location = #{location} WHERE id = #{id} AND user_id = #{userId}")
    int recordLoginAudit(@Param("id") Long id,
                         @Param("userId") Long userId,
                         @Param("at") LocalDateTime at,
                         @Param("ip") String ip,
                         @Param("location") String location);

    @Update("UPDATE devices SET device_name = #{deviceName}, device_name_auto = 1 WHERE id = #{id} AND user_id = #{userId}")
    int updateDeviceName(@Param("id") Long id, @Param("userId") Long userId, @Param("deviceName") String deviceName);

    @Update("UPDATE devices SET is_primary = 0 WHERE user_id = #{userId}")
    int clearPrimary(@Param("userId") Long userId);

    @Update("UPDATE devices SET is_primary = 1 WHERE id = #{id} AND user_id = #{userId}")
    int setPrimary(@Param("id") Long id, @Param("userId") Long userId);

    @Delete("DELETE FROM devices WHERE id = #{id} AND user_id = #{userId}")
    int deleteOwned(@Param("id") Long id, @Param("userId") Long userId);
}
