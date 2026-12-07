package com.oriva.sync.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * 全量拉取响应：计划、日程、策略、账号类型（含墓碑）、记录摘要及 v2.8 回收站快照。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SyncPullResponse {

    private List<SyncPlanView> plans;
    private List<SyncScheduleView> schedules;
    private List<SyncStrategyView> strategies;
    private Map<String, Integer> recordCounts;
    private List<SyncPlanTypeView> planTypes;
    private List<SyncJournalView> journals;
    private List<SyncUserPluginView> userPlugins;
    private List<SyncPluginRecordView> pluginRecords;
    private List<SyncPlanView> deletedPlans;
    private List<SyncStrategyView> deletedStrategies;
    private List<SyncScheduleView> deletedSchedules;
}
