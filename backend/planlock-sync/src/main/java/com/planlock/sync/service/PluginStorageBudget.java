package com.planlock.sync.service;

import com.planlock.common.BusinessException;
import com.planlock.common.ErrorCode;
import com.planlock.sync.mapper.SyncMapper;

final class PluginStorageBudget {
    private static final long MAX_PAYLOAD_BYTES = 4L * 1024 * 1024;

    private long userPluginRows;
    private long pluginRecordRows;
    private long payloadBytes;

    PluginStorageBudget(SyncMapper.PluginStorageUsage userPlugins, SyncMapper.PluginStorageUsage pluginRecords) {
        userPluginRows = userPlugins.rowCount();
        pluginRecordRows = pluginRecords.rowCount();
        payloadBytes = userPlugins.payloadBytes() + pluginRecords.payloadBytes();
    }

    void checkUserPluginWrite(boolean newRow, int addedBytes) {
        if (newRow && userPluginRows >= SyncMapper.MAX_RETAINED_USER_PLUGINS) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "每个账号最多保留 50 条插件安装记录（含已删除记录）");
        }
        checkPayloadBytes(newRow, addedBytes);
    }

    void checkPluginRecordWrite(boolean newRow, int addedBytes) {
        if (newRow && pluginRecordRows >= SyncMapper.MAX_RETAINED_PLUGIN_RECORDS) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "每个账号最多保留 2000 条插件数据（含已删除记录）");
        }
        checkPayloadBytes(newRow, addedBytes);
    }

    private void checkPayloadBytes(boolean newRow, int addedBytes) {
        // An over-budget V10 account can recover through in-place writes that do not add payload.
        if ((newRow || addedBytes > 0) && payloadBytes + addedBytes > MAX_PAYLOAD_BYTES) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "每个账号的插件数据与配置合计不能超过 4 MiB");
        }
    }

    void wroteUserPlugin(boolean newRow, int addedBytes) {
        if (newRow) {
            userPluginRows++;
        }
        payloadBytes += addedBytes;
    }

    void wrotePluginRecord(boolean newRow, int addedBytes) {
        if (newRow) {
            pluginRecordRows++;
        }
        payloadBytes += addedBytes;
    }
}
