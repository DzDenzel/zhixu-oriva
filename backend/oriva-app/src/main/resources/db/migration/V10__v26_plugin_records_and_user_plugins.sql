CREATE TABLE user_plugins (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    plugin_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version VARCHAR(128) NOT NULL,
    source_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    enabled BOOLEAN NOT NULL,
    config_json TEXT NULL,
    version_num BIGINT NOT NULL DEFAULT 1,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_plugins_uid_pid (user_id, plugin_id),
    CONSTRAINT fk_user_plugins_user FOREIGN KEY (user_id) REFERENCES users(id),
    CONSTRAINT chk_user_plugins_config CHECK (JSON_VALID(config_json) AND OCTET_LENGTH(config_json) <= 16384)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE plugin_records (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    plugin_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    record_key VARCHAR(128) COLLATE utf8mb4_0900_bin NOT NULL,
    payload_json TEXT NOT NULL,
    version_num BIGINT NOT NULL DEFAULT 0,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    client_id VARCHAR(64) COLLATE utf8mb4_0900_bin NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_plugin_records_uid_pid_key (user_id, plugin_id, record_key),
    KEY idx_plugin_records_quota (user_id, plugin_id, deleted),
    CONSTRAINT fk_plugin_records_user FOREIGN KEY (user_id) REFERENCES users(id),
    CONSTRAINT chk_plugin_records_payload CHECK (JSON_VALID(payload_json) AND OCTET_LENGTH(payload_json) <= 16384)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
