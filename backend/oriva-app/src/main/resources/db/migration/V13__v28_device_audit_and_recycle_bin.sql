-- ORIVA v2.8.0: 设备登录审计、ECDSA P-256 公钥 PoP、4b 新设备审批单、跨端回收站与防复活墓碑

-- 1. users 表新增不可逆的「首台设备免批已消费」单向标记（解绑最后一台设备绝不回退为 0，封死空设备绕过）
ALTER TABLE users
  ADD COLUMN initial_device_claimed TINYINT(1) NOT NULL DEFAULT 0 COMMENT '首台设备免批配额是否已永久消费（1=已消费，解绑设备永不重置）' AFTER security_answer_hash;

UPDATE users u
SET u.initial_device_claimed = 1
WHERE u.phone IS NOT NULL
   OR u.email IS NOT NULL
   OR u.password_hash IS NOT NULL
   OR EXISTS (SELECT 1 FROM devices d WHERE d.user_id = u.id);

-- 2. devices 表追加设备绑定公钥（ECDSA P-256 PoP）、最近登录时间、来源 IP、粗略位置与审批溯源列
ALTER TABLE devices
  ADD COLUMN device_public_key VARCHAR(256) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '设备非对称公钥（ECDSA P-256 X.509 SPKI DER Base64，用于登录持有证明 PoP）' AFTER device_uid,
  ADD COLUMN last_login_at DATETIME NULL COMMENT '最近一次凭据登录成功时间' AFTER last_online_at,
  ADD COLUMN last_login_ip VARCHAR(64) NULL COMMENT '最近一次登录来源 IP（经受信反代链解析）' AFTER last_login_at,
  ADD COLUMN last_login_location VARCHAR(80) NULL COMMENT '最近一次登录粗略位置（纯本地分类/离线库，零外发）' AFTER last_login_ip,
  ADD COLUMN approved_at DATETIME NULL COMMENT '设备获准绑定时间' AFTER last_login_location,
  ADD COLUMN approved_by_device_id BIGINT NULL COMMENT '批准该设备入网的受信任设备 ID（首台/应急验证为空）' AFTER approved_at;

UPDATE devices
SET last_login_at = COALESCE(last_online_at, created_at),
    approved_at = created_at
WHERE last_login_at IS NULL;

-- 3. 新设备登录二次确认短期状态与 7 天安全审计表（含持久化失败尝试计数与暂存公钥）
CREATE TABLE device_login_approvals (
  id                     BIGINT       NOT NULL AUTO_INCREMENT,
  request_id             VARCHAR(48)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '公开审批单号 apr_<32hex>',
  user_id                BIGINT       NOT NULL COMMENT '目标账号 ID',
  device_uid             VARCHAR(100) NOT NULL COMMENT '待登录设备唯一标识',
  device_public_key      VARCHAR(256) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '待绑定设备已验签 ECDSA P-256 公钥（仅在 /claim 原子绑设备时落入 devices）',
  device_name            VARCHAR(80)  NULL COMMENT '归一化设备名称',
  platform               VARCHAR(20)  NOT NULL COMMENT 'android / ios / web',
  login_ip               VARCHAR(64)  NULL COMMENT '登录来源 IP',
  coarse_location        VARCHAR(80)  NULL COMMENT '登录来源粗略位置',
  verification_code_hash CHAR(64)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '6 位核对码 SHA-256(requestId:code)',
  decision_nonce         VARCHAR(48)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '仅下发给受信任设备的防重放/防 CSRF 令牌',
  pending_token_jti      VARCHAR(48)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '绑定待审批短期 JWT 的唯一 jti',
  guest_user_id          BIGINT       NULL COMMENT '登录前关联的本机匿名游客 userId（仅在 /claim 绑设备后返回 merge 提示）',
  status                 VARCHAR(20)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / APPROVED / DENIED / EXPIRED / CLAIMED',
  decision_attempts      INT          NOT NULL DEFAULT 0 COMMENT '受信任端 /decision 核对码/nonce 累计失败次数（>=3 立即作废为 DENIED）',
  fallback_attempts      INT          NOT NULL DEFAULT 0 COMMENT '兜底通道 OTP/控制台累计校验失败次数（>=5 立即作废为 DENIED）',
  approver_device_id     BIGINT       NULL COMMENT '执行允许/拒绝的已绑定设备 ID',
  approval_method        VARCHAR(24)  CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT 'TRUSTED_DEVICE / ACCOUNT_OTP / ADMIN_CONSOLE',
  approved_device_id     BIGINT       NULL COMMENT '仅在 /claim 事务完成 bindDevice 后回填的 devices.id',
  expires_at             DATETIME     NOT NULL COMMENT 'PENDING/APPROVED 可认领截止时间（默认 +5 分钟）',
  resolved_at            DATETIME     NULL COMMENT '允许/拒绝时间（此时绝不写 devices 表）',
  claimed_at             DATETIME     NULL COMMENT '新设备调用 /claim 原子绑设备并签发正式 JWT 时间（严格单次消费）',
  created_at             DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at             DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_login_approvals_req (request_id),
  KEY idx_login_approvals_user_status (user_id, status, expires_at),
  KEY idx_login_approvals_cleanup (created_at),
  CONSTRAINT fk_login_approvals_user FOREIGN KEY (user_id) REFERENCES users(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='新设备登录审批单';

-- 4. 计划、日程、日常记录统一追加回收站软删除服务端时间戳 deleted_at（毫秒精度 DATETIME(3)，严格使用数据库服务端时钟）
ALTER TABLE plans
  ADD COLUMN deleted_at DATETIME(3) NULL DEFAULT NULL COMMENT '移入回收站服务端时间（NULL=正常活跃，非空=回收站软删）' AFTER status_log,
  ADD KEY idx_plans_user_deleted (user_id, deleted_at, id);

ALTER TABLE schedules
  ADD COLUMN deleted_at DATETIME(3) NULL DEFAULT NULL COMMENT '移入回收站服务端时间（NULL=正常活跃，非空=回收站软删）' AFTER status,
  ADD KEY idx_schedules_user_deleted (user_id, deleted_at, start_date, id);

ALTER TABLE journal_entries
  ADD COLUMN deleted_at DATETIME(3) NULL DEFAULT NULL COMMENT '移入回收站服务端时间（status=0且非空=回收站可恢复；status=0且NULL=已彻底删除同步墓碑）' AFTER status,
  ADD COLUMN purged_at DATETIME(3) NULL DEFAULT NULL COMMENT '彻底删除服务端时间（保留30天供离线端拉取status=0墓碑，期满物理GC后由creation_tombstones永久防复活）' AFTER deleted_at,
  ADD KEY idx_journal_user_deleted (user_id, status, deleted_at, entry_date, id),
  ADD KEY idx_journal_purged_gc (status, deleted_at, purged_at);

-- 5. 彻底删除实体创建幂等永久防复活墓碑索引表
CREATE TABLE creation_tombstones (
  user_id     BIGINT      NOT NULL COMMENT '所属用户 ID',
  entity_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '实体类型枚举：PLAN / SCHEDULE / JOURNAL',
  client_id   VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL COMMENT '客户端稳定创建幂等键（精确对齐 V3/V8 二进制排序规则）',
  target_id   BIGINT      NOT NULL COMMENT '原实体服务端主键 ID（未落库离线直删墓碑记 0）',
  purged_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '彻底删除服务端时间',
  PRIMARY KEY (user_id, entity_type, client_id),
  KEY idx_creation_tombstones_purged (purged_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='彻底删除实体创建幂等永久防复活墓碑';

-- 6. 存量已删除日常记录（status = 0）历史墓碑回填与正文脱敏清理
INSERT IGNORE INTO creation_tombstones (user_id, entity_type, client_id, target_id, purged_at)
SELECT user_id, 'JOURNAL', client_id, id, COALESCE(updated_at, created_at)
FROM journal_entries
WHERE status = 0 AND client_id IS NOT NULL;

UPDATE journal_entries
SET purged_at = COALESCE(updated_at, created_at),
    content = '',
    mood = NULL,
    tags = NULL
WHERE status = 0 AND purged_at IS NULL;
