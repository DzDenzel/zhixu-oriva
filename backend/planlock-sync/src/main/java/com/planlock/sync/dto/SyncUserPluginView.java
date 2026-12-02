package com.planlock.sync.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.time.LocalDateTime;

@Data
public class SyncUserPluginView {
    @JsonIgnore
    private Long id;
    private String pluginId;
    private String pluginVersion;
    private String sourceId;
    private boolean enabled;
    private String configJson;
    private long syncVersion;
    private boolean deleted;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
