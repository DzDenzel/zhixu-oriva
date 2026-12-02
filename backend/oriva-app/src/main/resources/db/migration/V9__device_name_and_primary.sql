-- BUG-149: 清理历史多主设备冲突，扩展 device_name 容量至 80，增加自动命名来源标记与数据库级唯一主设备生成列约束。
UPDATE devices d
JOIN (
    SELECT user_id, MIN(id) AS keep_id
    FROM devices
    WHERE is_primary = 1
    GROUP BY user_id
    HAVING COUNT(*) > 1
) dup ON d.user_id = dup.user_id AND d.id <> dup.keep_id
SET d.is_primary = 0
WHERE d.is_primary = 1;

ALTER TABLE devices
  MODIFY COLUMN device_name VARCHAR(80) NULL COMMENT '设备名',
  ADD COLUMN device_name_auto TINYINT(1) NOT NULL DEFAULT 1 COMMENT '设备名是否允许随客户端登录/保活自动刷新' AFTER device_name,
  ADD COLUMN primary_user_id BIGINT GENERATED ALWAYS AS (IF(is_primary = 1, user_id, NULL)) STORED COMMENT '主设备归属用户唯一键生成列' AFTER is_primary,
  ADD UNIQUE KEY uk_devices_primary_user (primary_user_id);

-- 来源不明的历史具体设备名统一保守设为手动锁定，避免新版本登录静默覆盖历史自定义名。
UPDATE devices
SET device_name_auto = 0
WHERE device_name IS NOT NULL
  AND TRIM(device_name) <> ''
  AND (LOWER(TRIM(device_name)) COLLATE utf8mb4_0900_bin) NOT IN ('android', 'unknown', 'web', '知序 web 数字站', '知序 web');
