-- BUG-149: 扩展 devices.device_name 容量至 80 字符并清理历史多主设备冲突，确保每账号至多一台主设备。
ALTER TABLE devices MODIFY COLUMN device_name VARCHAR(80) NULL COMMENT '设备名';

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
