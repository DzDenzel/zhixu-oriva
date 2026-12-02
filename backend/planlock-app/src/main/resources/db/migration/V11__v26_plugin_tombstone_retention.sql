-- Compact existing tombstones without extending their retention window.
UPDATE plugin_records
SET payload_json = '{}', updated_at = updated_at
WHERE deleted = TRUE AND (OCTET_LENGTH(payload_json) <> 2 OR CAST(payload_json AS BINARY) <> '{}');

UPDATE user_plugins
SET config_json = NULL, updated_at = updated_at
WHERE deleted = TRUE AND config_json IS NOT NULL;

ALTER TABLE plugin_records
    ADD KEY idx_plugin_records_pull (user_id, id),
    ADD KEY idx_plugin_records_expiry (user_id, deleted, updated_at, id),
    ADD CONSTRAINT chk_plugin_records_tombstone CHECK (
        deleted = FALSE OR (OCTET_LENGTH(payload_json) = 2 AND CAST(payload_json AS BINARY) = '{}')
    );

ALTER TABLE user_plugins
    ADD KEY idx_user_plugins_pull (user_id, id),
    ADD KEY idx_user_plugins_expiry (user_id, deleted, updated_at, id),
    ADD CONSTRAINT chk_user_plugins_tombstone CHECK (deleted = FALSE OR config_json IS NULL);
