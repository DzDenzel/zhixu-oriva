package com.planlock.account.mapper;

import com.planlock.account.entity.Device;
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

    @Select("SELECT * FROM devices WHERE device_uid = #{deviceUid} LIMIT 1 FOR UPDATE")
    Device findByDeviceUidForUpdate(@Param("deviceUid") String deviceUid);

    @Select("SELECT * FROM devices WHERE user_id = #{userId}")
    List<Device> findByUserId(@Param("userId") Long userId);

    @Select("SELECT * FROM devices WHERE user_id = #{userId} FOR UPDATE")
    List<Device> findByUserIdForUpdate(@Param("userId") Long userId);

    @Insert("INSERT INTO devices(user_id, device_name, device_name_auto, platform, device_uid, is_primary, last_online_at) "
            + "VALUES(#{userId}, #{deviceName}, #{deviceNameAuto}, #{platform}, #{deviceUid}, #{isPrimary}, #{lastOnlineAt})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(Device device);

    @Update("UPDATE devices SET device_name = #{deviceName}, device_name_auto = #{deviceNameAuto}, platform = #{platform}, "
            + "is_primary = #{isPrimary}, last_online_at = #{lastOnlineAt} WHERE id = #{id} AND user_id = #{userId}")
    int updateOwned(Device device);

    @Update("UPDATE devices SET user_id = #{device.userId}, device_name = #{device.deviceName}, "
            + "device_name_auto = #{device.deviceNameAuto}, platform = #{device.platform}, "
            + "is_primary = #{device.isPrimary}, last_online_at = #{device.lastOnlineAt} "
            + "WHERE id = #{device.id} AND user_id = #{fromUserId}")
    int transferOwned(@Param("device") Device device, @Param("fromUserId") Long fromUserId);

    @Update("UPDATE devices SET last_online_at = #{at} WHERE id = #{id} AND user_id = #{userId}")
    int touch(@Param("id") Long id, @Param("userId") Long userId, @Param("at") LocalDateTime at);

    @Update("UPDATE devices SET device_name = #{deviceName}, device_name_auto = 1 WHERE id = #{id} AND user_id = #{userId}")
    int updateDeviceName(@Param("id") Long id, @Param("userId") Long userId, @Param("deviceName") String deviceName);

    @Update("UPDATE devices SET is_primary = 0 WHERE user_id = #{userId}")
    int clearPrimary(@Param("userId") Long userId);

    @Update("UPDATE devices SET is_primary = 1 WHERE id = #{id} AND user_id = #{userId}")
    int setPrimary(@Param("id") Long id, @Param("userId") Long userId);

    @Delete("DELETE FROM devices WHERE id = #{id} AND user_id = #{userId}")
    int deleteOwned(@Param("id") Long id, @Param("userId") Long userId);
}
