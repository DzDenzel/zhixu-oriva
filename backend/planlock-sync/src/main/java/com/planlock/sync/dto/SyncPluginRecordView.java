package com.planlock.sync.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.time.LocalDateTime;

@Data
public class SyncPluginRecordView {
    @JsonIgnore
    private Long id;
    private String pluginId;
    private String recordKey;
    private String payloadJson;
    private long version;
    private boolean deleted;
    private String clientId;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
