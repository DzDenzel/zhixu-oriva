package com.oriva.sync.mapper;

import com.oriva.record.journal.entity.JournalEntry;
import com.oriva.schedule.entity.Schedule;
import com.oriva.sync.dto.SyncItemResult;
import com.oriva.sync.dto.SyncPlanTypeView;
import com.oriva.sync.dto.SyncPlanView;
import com.oriva.sync.dto.SyncPluginRecordView;
import com.oriva.sync.dto.SyncPushRequest;
import com.oriva.sync.dto.SyncScheduleView;
import com.oriva.sync.dto.SyncStrategyView;
import com.oriva.sync.dto.SyncUserPluginView;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 同步专用 Mapper（sync 模块）。
 */
@Mapper
public interface SyncMapper {

    int MAX_RETAINED_USER_PLUGINS = 50;
    int MAX_RETAINED_PLUGIN_RECORDS = 2_000;
    String USER_PLUGIN_COLUMNS = "id,plugin_id,version AS plugin_version,source_id,enabled,config_json,version_num AS sync_version,deleted,created_at,updated_at";
    String PLUGIN_RECORD_COLUMNS = "id,plugin_id,record_key,payload_json,version_num AS version,deleted,client_id,created_at,updated_at";

    @Select("SELECT " + USER_PLUGIN_COLUMNS + " FROM user_plugins WHERE user_id=#{userId} ORDER BY id LIMIT " + MAX_RETAINED_USER_PLUGINS)
    List<SyncUserPluginView> pullUserPlugins(@Param("userId") Long userId);

    @Select("SELECT " + PLUGIN_RECORD_COLUMNS + " FROM plugin_records WHERE user_id=#{userId} ORDER BY id LIMIT " + MAX_RETAINED_PLUGIN_RECORDS)
    List<SyncPluginRecordView> pullPluginRecords(@Param("userId") Long userId);

    @Select("SELECT id FROM users WHERE id=#{userId} FOR UPDATE")
    Long lockPluginSyncUser(@Param("userId") Long userId);

    @Select("SELECT id FROM user_plugins WHERE user_id=#{userId} AND deleted=TRUE "
            + "AND updated_at < CURRENT_TIMESTAMP - INTERVAL 30 DAY ORDER BY updated_at,id LIMIT " + MAX_RETAINED_USER_PLUGINS)
    List<Long> expiredUserPluginIds(@Param("userId") Long userId);

    @Select("SELECT id FROM plugin_records WHERE user_id=#{userId} AND deleted=TRUE "
            + "AND updated_at < CURRENT_TIMESTAMP - INTERVAL 30 DAY ORDER BY updated_at,id LIMIT " + MAX_RETAINED_PLUGIN_RECORDS)
    List<Long> expiredPluginRecordIds(@Param("userId") Long userId);

    String DELETE_EXPIRED_PLUGIN_ROWS = " WHERE user_id=#{userId} AND deleted=TRUE "
            + "AND updated_at &lt; CURRENT_TIMESTAMP - INTERVAL 30 DAY AND id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>";

    @Delete("<script>DELETE FROM user_plugins" + DELETE_EXPIRED_PLUGIN_ROWS)
    void purgeExpiredUserPlugins(@Param("userId") Long userId, @Param("ids") List<Long> ids);

    @Delete("<script>DELETE FROM plugin_records" + DELETE_EXPIRED_PLUGIN_ROWS)
    void purgeExpiredPluginRecords(@Param("userId") Long userId, @Param("ids") List<Long> ids);

    record PluginStorageUsage(long rowCount, long payloadBytes) {}

    @Select("SELECT COUNT(*) AS row_count, COALESCE(SUM(OCTET_LENGTH(config_json)),0) AS payload_bytes "
            + "FROM user_plugins WHERE user_id=#{userId}")
    PluginStorageUsage userPluginUsage(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) AS row_count, COALESCE(SUM(OCTET_LENGTH(payload_json)),0) AS payload_bytes "
            + "FROM plugin_records WHERE user_id=#{userId}")
    PluginStorageUsage pluginRecordUsage(@Param("userId") Long userId);

    @Select("SELECT " + USER_PLUGIN_COLUMNS + " FROM user_plugins WHERE user_id=#{userId} AND plugin_id=#{p.pluginId}")
    SyncUserPluginView findUserPlugin(@Param("userId") Long userId, @Param("p") SyncPushRequest.UserPluginItem item);

    @Select("SELECT " + PLUGIN_RECORD_COLUMNS + " FROM plugin_records WHERE user_id=#{userId} AND plugin_id=#{p.pluginId} AND record_key=#{p.recordKey}")
    SyncPluginRecordView findPluginRecord(@Param("userId") Long userId, @Param("p") SyncPushRequest.PluginRecordItem item);

    @Select("SELECT COUNT(*) FROM plugin_records WHERE user_id=#{userId} AND plugin_id=#{pluginId} AND deleted=FALSE")
    int countActivePluginRecords(@Param("userId") Long userId, @Param("pluginId") String pluginId);

    @Select("SELECT COUNT(*) FROM plugin_records WHERE user_id=#{userId} AND plugin_id=#{pluginId}")
    int countRetainedPluginRecords(@Param("userId") Long userId, @Param("pluginId") String pluginId);

    @Insert("INSERT INTO user_plugins(user_id,plugin_id,version,source_id,enabled,config_json,deleted) "
            + "VALUES(#{userId},#{p.pluginId},#{p.pluginVersion},#{p.sourceId},#{p.enabled},#{p.configJson},#{p.deleted})")
    int insertUserPlugin(@Param("userId") Long userId, @Param("p") SyncPushRequest.UserPluginItem item);

    @Update("UPDATE user_plugins SET version=#{p.pluginVersion},source_id=#{p.sourceId},enabled=#{p.enabled},config_json=#{p.configJson}, "
            + "deleted=#{p.deleted},version_num=version_num+1 "
            + "WHERE user_id=#{userId} AND plugin_id=#{p.pluginId} AND version_num=#{p.baseVersion}")
    int updateUserPlugin(@Param("userId") Long userId, @Param("p") SyncPushRequest.UserPluginItem item);

    @Insert("INSERT INTO plugin_records(user_id,plugin_id,record_key,payload_json,deleted,client_id) "
            + "VALUES(#{userId},#{p.pluginId},#{p.recordKey},#{p.payloadJson},#{p.deleted},#{p.clientId})")
    int insertPluginRecord(@Param("userId") Long userId, @Param("p") SyncPushRequest.PluginRecordItem item);

    @Update("UPDATE plugin_records SET payload_json=#{p.payloadJson},deleted=#{p.deleted},client_id=#{p.clientId},version_num=version_num+1 "
            + "WHERE user_id=#{userId} AND plugin_id=#{p.pluginId} AND record_key=#{p.recordKey} AND version_num=#{p.baseVersion}")
    int updatePluginRecord(@Param("userId") Long userId, @Param("p") SyncPushRequest.PluginRecordItem item);

    @Select("SELECT type_key,user_id,name,color,version,deleted FROM plan_types WHERE user_id=#{userId} ORDER BY type_key")
    List<SyncPlanTypeView> pullPlanTypes(@Param("userId") Long userId);

    @Insert("INSERT INTO plan_types(user_id,type_key,name,color,version,deleted,mutation_id) VALUES(#{userId},#{t.typeKey},#{t.name},#{t.color},0,#{t.deleted},#{t.mutationId}) "
            + "ON DUPLICATE KEY UPDATE version=IF(mutation_id=VALUES(mutation_id),version,version+1), "
            + "name=IF(deleted=1 OR mutation_id=VALUES(mutation_id),name,VALUES(name)),color=IF(deleted=1 OR mutation_id=VALUES(mutation_id),color,VALUES(color)),deleted=IF(mutation_id=VALUES(mutation_id),deleted,GREATEST(deleted,VALUES(deleted))),mutation_id=VALUES(mutation_id)")
    int upsertPlanType(@Param("userId") Long userId, @Param("t") SyncPushRequest.PlanTypeItem item);

    @Select("SELECT version FROM plan_types WHERE user_id=#{userId} AND type_key=#{key} FOR UPDATE")
    Long planTypeVersion(@Param("userId") Long userId, @Param("key") String key);

    @Update("UPDATE plans p JOIN plan_types t ON p.user_id=t.user_id AND p.type=t.type_key SET p.type='其他',p.version=p.version+1 WHERE t.user_id=#{userId} AND t.type_key=#{key} AND t.deleted=1")
    int reassignDeletedPlanType(@Param("userId") Long userId, @Param("key") String key);

    @Select("SELECT deleted FROM plan_types WHERE user_id=#{userId} AND type_key=#{key} FOR SHARE")
    Integer isDeletedPlanType(@Param("userId") Long userId, @Param("key") String key);

    // ---- pull ----

    @Select("SELECT id, client_id, user_id, name, type, start_time, end_time, repeat_rule, color, icon, "
            + "remind_advance_min, remind_methods, status, version, ended_occurrence_date, status_log, deleted_at, updated_at "
            + "FROM plans WHERE user_id = #{userId} AND deleted_at IS NULL ORDER BY id")
    List<SyncPlanView> pullPlans(@Param("userId") Long userId);

    @Select("SELECT id, client_id, user_id, name, type, start_time, end_time, repeat_rule, color, icon, "
            + "remind_advance_min, remind_methods, status, version, ended_occurrence_date, status_log, deleted_at, updated_at "
            + "FROM plans WHERE user_id = #{userId} AND deleted_at IS NOT NULL ORDER BY deleted_at DESC, id DESC")
    List<SyncPlanView> pullDeletedPlans(@Param("userId") Long userId);

    @Select("SELECT s.id, s.client_id, s.user_id, s.title, s.start_date, s.start_time, s.end_date, s.end_time, "
            + "s.all_day, s.location, s.location_lat, s.location_lon, s.note, s.remind_advance_min, s.repeat_rule, "
            + "CASE WHEN lp.id IS NOT NULL THEN s.linked_plan_id ELSE NULL END AS linked_plan_id, "
            + "s.tz_id, s.status, s.version, s.deleted_at, s.created_at, s.updated_at "
            + "FROM schedules s LEFT JOIN plans lp ON lp.id = s.linked_plan_id AND lp.deleted_at IS NULL "
            + "WHERE s.user_id = #{userId} AND s.deleted_at IS NULL ORDER BY s.start_date, s.start_time, s.id")
    List<SyncScheduleView> pullSchedules(@Param("userId") Long userId);

    @Select("SELECT id, client_id, user_id, title, start_date, start_time, end_date, end_time, all_day, location, location_lat, location_lon, "
            + "note, remind_advance_min, repeat_rule, linked_plan_id, tz_id, status, version, deleted_at, created_at, updated_at "
            + "FROM schedules WHERE user_id = #{userId} AND deleted_at IS NOT NULL ORDER BY deleted_at DESC, id DESC")
    List<SyncScheduleView> pullDeletedSchedules(@Param("userId") Long userId);

    @Select("SELECT s.id, s.plan_id, s.blacklist_apps, s.whitelist_apps, s.auto_dnd, s.notify_silence, s.version, s.updated_at "
            + "FROM plan_strategies s JOIN plans p ON s.plan_id = p.id WHERE p.user_id = #{userId} AND p.deleted_at IS NULL")
    List<SyncStrategyView> pullStrategies(@Param("userId") Long userId);

    @Select("SELECT s.id, s.plan_id, s.blacklist_apps, s.whitelist_apps, s.auto_dnd, s.notify_silence, s.version, s.updated_at "
            + "FROM plan_strategies s JOIN plans p ON s.plan_id = p.id WHERE p.user_id = #{userId} AND p.deleted_at IS NOT NULL")
    List<SyncStrategyView> pullDeletedStrategies(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM execution_records e JOIN plans p ON e.plan_id = p.id WHERE p.user_id = #{userId} AND p.deleted_at IS NULL")
    int countExecutions(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM violation_records v JOIN plans p ON v.plan_id = p.id WHERE p.user_id = #{userId} AND p.deleted_at IS NULL")
    int countViolations(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM unlock_records u JOIN plans p ON u.plan_id = p.id WHERE p.user_id = #{userId} AND p.deleted_at IS NULL")
    int countUnlocks(@Param("userId") Long userId);

    // ---- 墓碑 ----

    @Select("SELECT COUNT(1) FROM creation_tombstones WHERE user_id = #{userId} AND entity_type = #{entityType} AND client_id = #{clientId} FOR SHARE")
    int countCreationTombstone(@Param("userId") Long userId,
                               @Param("entityType") String entityType,
                               @Param("clientId") String clientId);

    @Insert("INSERT INTO creation_tombstones(user_id, entity_type, client_id, target_id, purged_at) "
            + "VALUES(#{userId}, #{entityType}, #{clientId}, #{targetId}, CURRENT_TIMESTAMP(3)) "
            + "ON DUPLICATE KEY UPDATE target_id = creation_tombstones.target_id")
    int insertCreationTombstone(@Param("userId") Long userId,
                                @Param("entityType") String entityType,
                                @Param("clientId") String clientId,
                                @Param("targetId") Long targetId);

    // ---- push：计划 ----

    @Select("SELECT COUNT(*) FROM plans WHERE id = #{id} AND user_id = #{userId} AND deleted_at IS NULL")
    int countOwnedPlan(@Param("id") Long id, @Param("userId") Long userId);

    @Select("SELECT * FROM plans WHERE id = #{id} AND user_id = #{userId} FOR UPDATE")
    SyncPlanView findPlanByIdForUpdate(@Param("userId") Long userId, @Param("id") Long id);

    @Select("SELECT * FROM plans WHERE user_id = #{userId} AND client_id = #{clientId} FOR UPDATE")
    SyncPlanView findPlanByClientIdForUpdate(@Param("userId") Long userId, @Param("clientId") String clientId);

    @Insert("INSERT INTO plans(user_id, client_id, name, type, start_time, end_time, repeat_rule, color, icon, "
            + "remind_advance_min, remind_methods, status, version, ended_occurrence_date, status_log) "
            + "VALUES(#{userId}, #{p.clientId}, #{p.name}, #{p.type}, #{p.startTime}, #{p.endTime}, #{p.repeatRule}, "
            + "#{p.color}, #{p.icon}, #{p.remindAdvanceMin}, #{p.remindMethods}, #{p.status}, 0, #{p.endedOccurrenceDate}, #{p.statusLog}) "
            + "ON DUPLICATE KEY UPDATE id=LAST_INSERT_ID(id)")
    @Options(useGeneratedKeys = true, keyProperty = "p.id")
    int insertPlan(@Param("userId") Long userId, @Param("p") SyncPushRequest.PlanItem p);

    @Insert("INSERT INTO plans(user_id, client_id, name, type, start_time, end_time, repeat_rule, color, icon, "
            + "remind_advance_min, remind_methods, status, version, ended_occurrence_date, status_log, deleted_at) "
            + "VALUES(#{userId}, #{p.clientId}, #{p.name}, #{p.type}, #{p.startTime}, #{p.endTime}, #{p.repeatRule}, "
            + "#{p.color}, #{p.icon}, #{p.remindAdvanceMin}, #{p.remindMethods}, #{p.status}, 0, #{p.endedOccurrenceDate}, #{p.statusLog}, CURRENT_TIMESTAMP(3)) "
            + "ON DUPLICATE KEY UPDATE id=LAST_INSERT_ID(id)")
    @Options(useGeneratedKeys = true, keyProperty = "p.id")
    int insertTrashedPlan(@Param("userId") Long userId, @Param("p") SyncPushRequest.PlanItem p);

    @Update("UPDATE plans SET name = #{p.name}, type = #{p.type}, start_time = #{p.startTime}, "
            + "end_time = #{p.endTime}, repeat_rule = #{p.repeatRule}, color = #{p.color}, icon = #{p.icon}, "
            + "remind_advance_min = #{p.remindAdvanceMin}, remind_methods = #{p.remindMethods}, "
            + "status = #{p.status}, ended_occurrence_date = COALESCE(#{p.endedOccurrenceDate}, ended_occurrence_date), status_log = COALESCE(#{p.statusLog}, status_log), version = version + 1 "
            + "WHERE id = #{p.id} AND user_id = #{userId} AND version = #{p.baseVersion} AND deleted_at IS NULL")
    int updatePlan(@Param("userId") Long userId, @Param("p") SyncPushRequest.PlanItem p);

    @Update("UPDATE plans SET deleted_at = CURRENT_TIMESTAMP(3), version = version + 1 "
            + "WHERE id = #{id} AND user_id = #{userId} AND version = #{baseVersion} AND deleted_at IS NULL")
    int trashPlanWithVersion(@Param("userId") Long userId, @Param("id") Long id, @Param("baseVersion") Long baseVersion);

    @Update("UPDATE plans SET deleted_at = CURRENT_TIMESTAMP(3), version = version + 1 "
            + "WHERE id = #{id} AND user_id = #{userId} AND deleted_at IS NULL")
    int trashPlanDirect(@Param("userId") Long userId, @Param("id") Long id);

    @Update("UPDATE plans SET deleted_at = NULL, type = #{resolvedType}, version = version + 1 "
            + "WHERE id = #{id} AND user_id = #{userId} AND version = #{baseVersion} AND deleted_at IS NOT NULL")
    int restorePlanWithVersion(@Param("userId") Long userId, @Param("id") Long id,
                               @Param("baseVersion") Long baseVersion, @Param("resolvedType") String resolvedType);

    @Delete("DELETE p, s FROM plans p LEFT JOIN plan_strategies s ON s.plan_id = p.id "
            + "WHERE p.id = #{id} AND p.user_id = #{userId} AND p.deleted_at IS NOT NULL")
    int purgeTrashedPlan(@Param("userId") Long userId, @Param("id") Long id);

    // ---- push：日程 ----

    @Select("SELECT COUNT(*) FROM schedules WHERE id=#{id} AND user_id=#{userId} AND deleted_at IS NULL")
    int countOwnedSchedule(@Param("id") Long id,@Param("userId") Long userId);

    @Select("SELECT * FROM schedules WHERE id=#{id} AND user_id=#{userId} FOR UPDATE")
    Schedule findScheduleByIdForUpdate(@Param("userId") Long userId, @Param("id") Long id);

    @Select("SELECT * FROM schedules WHERE user_id=#{userId} AND client_id=#{clientId} FOR UPDATE")
    Schedule findScheduleByClientIdForUpdate(@Param("userId") Long userId, @Param("clientId") String clientId);

    @Insert("INSERT INTO schedules(user_id,client_id,title,start_date,start_time,end_date,end_time,all_day,location,location_lat,location_lon,note,remind_advance_min,repeat_rule,linked_plan_id,tz_id,status,version) "
            + "VALUES(#{userId},#{s.clientId},#{s.title},#{s.startDate},#{s.startTime},#{s.endDate},#{s.endTime},#{s.allDay},#{s.location},#{s.locationLat},#{s.locationLon},#{s.note},#{s.remindAdvanceMin},#{s.repeatRule},#{s.linkedPlanId},#{s.tzId},#{s.status},0) "
            + "ON DUPLICATE KEY UPDATE id=LAST_INSERT_ID(id)")
    @Options(useGeneratedKeys = true, keyProperty = "s.id")
    int insertSchedule(@Param("userId") Long userId,@Param("s") SyncPushRequest.ScheduleItem s);

    @Insert("INSERT INTO schedules(user_id,client_id,title,start_date,start_time,end_date,end_time,all_day,location,location_lat,location_lon,note,remind_advance_min,repeat_rule,linked_plan_id,tz_id,status,version,deleted_at) "
            + "VALUES(#{userId},#{s.clientId},#{s.title},#{s.startDate},#{s.startTime},#{s.endDate},#{s.endTime},#{s.allDay},#{s.location},#{s.locationLat},#{s.locationLon},#{s.note},#{s.remindAdvanceMin},#{s.repeatRule},#{s.linkedPlanId},#{s.tzId},#{s.status},0,CURRENT_TIMESTAMP(3)) "
            + "ON DUPLICATE KEY UPDATE id=LAST_INSERT_ID(id)")
    @Options(useGeneratedKeys = true, keyProperty = "s.id")
    int insertTrashedSchedule(@Param("userId") Long userId,@Param("s") SyncPushRequest.ScheduleItem s);

    @Update("UPDATE schedules SET title=#{s.title},start_date=#{s.startDate},start_time=#{s.startTime},end_date=#{s.endDate},end_time=#{s.endTime},all_day=#{s.allDay},location=#{s.location},location_lat=#{s.locationLat},location_lon=#{s.locationLon},note=#{s.note},remind_advance_min=#{s.remindAdvanceMin},repeat_rule=#{s.repeatRule},linked_plan_id=#{s.linkedPlanId},tz_id=#{s.tzId},status=#{s.status},version=version+1 "
            + "WHERE id=#{s.id} AND user_id=#{userId} AND version=#{s.baseVersion} AND deleted_at IS NULL")
    int updateSchedule(@Param("userId") Long userId,@Param("s") SyncPushRequest.ScheduleItem s);

    @Update("UPDATE schedules SET deleted_at=CURRENT_TIMESTAMP(3), version=version+1 "
            + "WHERE id=#{id} AND user_id=#{userId} AND version=#{baseVersion} AND deleted_at IS NULL")
    int trashScheduleWithVersion(@Param("userId") Long userId, @Param("id") Long id, @Param("baseVersion") Long baseVersion);

    @Update("UPDATE schedules SET deleted_at=CURRENT_TIMESTAMP(3), version=version+1 "
            + "WHERE id=#{id} AND user_id=#{userId} AND deleted_at IS NULL")
    int trashScheduleDirect(@Param("userId") Long userId, @Param("id") Long id);

    @Update("UPDATE schedules SET deleted_at=NULL, version=version+1 "
            + "WHERE id=#{id} AND user_id=#{userId} AND version=#{baseVersion} AND deleted_at IS NOT NULL")
    int restoreScheduleWithVersion(@Param("userId") Long userId, @Param("id") Long id, @Param("baseVersion") Long baseVersion);

    @Delete("DELETE FROM schedules WHERE id=#{id} AND user_id=#{userId} AND deleted_at IS NOT NULL")
    int purgeTrashedSchedule(@Param("userId") Long userId, @Param("id") Long id);

    // ---- 锁读身份 ----

    @Select("SELECT id,version,client_id,deleted_at FROM plans WHERE id=#{id} AND user_id=#{userId} FOR UPDATE")
    SyncItemResult planIdentity(@Param("userId") Long userId,@Param("id") Long id);

    @Select("SELECT id,version,client_id,deleted_at FROM schedules WHERE id=#{id} AND user_id=#{userId} FOR UPDATE")
    SyncItemResult scheduleIdentity(@Param("userId") Long userId,@Param("id") Long id);

    @Select("SELECT s.id,s.version FROM plan_strategies s JOIN plans p ON p.id=s.plan_id WHERE s.plan_id=#{planId} AND p.user_id=#{userId} FOR UPDATE OF s")
    SyncItemResult strategyIdentity(@Param("userId") Long userId,@Param("planId") Long planId);

    // ---- push：策略 ----

    @Select("SELECT COUNT(*) FROM plan_strategies WHERE plan_id = #{planId}")
    int countStrategy(@Param("planId") Long planId);

    @Insert("INSERT INTO plan_strategies(plan_id, blacklist_apps, whitelist_apps, auto_dnd, notify_silence, version) "
            + "SELECT #{s.planId}, #{s.blacklistApps}, #{s.whitelistApps}, #{s.autoDnd}, #{s.notifySilence}, 0 "
            + "FROM plans WHERE id = #{s.planId} AND deleted_at IS NULL FOR SHARE")
    int insertStrategy(@Param("s") SyncPushRequest.StrategyItem s);

    @Update("UPDATE plan_strategies SET blacklist_apps = #{s.blacklistApps}, whitelist_apps = #{s.whitelistApps}, "
            + "auto_dnd = COALESCE(#{s.autoDnd}, auto_dnd), notify_silence = COALESCE(#{s.notifySilence}, notify_silence), version = version + 1 "
            + "WHERE plan_id = #{s.planId} AND version = #{s.baseVersion}")
    int updateStrategy(@Param("s") SyncPushRequest.StrategyItem s);

    // ---- 日常记录 ----

    @Select("SELECT id, client_id, user_id, entry_date, mood, tags, content, status, deleted_at, purged_at, version, created_at, updated_at "
            + "FROM journal_entries WHERE user_id = #{userId} "
            + "AND (status = 1 OR deleted_at IS NOT NULL OR purged_at >= CURRENT_TIMESTAMP(3) - INTERVAL 30 DAY) "
            + "ORDER BY entry_date DESC, id DESC")
    List<JournalEntry> pullJournalEntries(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM journal_entries WHERE id = #{id} AND user_id = #{userId} AND status = 1 AND deleted_at IS NULL")
    int countOwnedJournal(@Param("id") Long id, @Param("userId") Long userId);

    @Select("SELECT * FROM journal_entries WHERE id = #{id} AND user_id = #{userId} FOR UPDATE")
    JournalEntry findJournalByIdForUpdate(@Param("userId") Long userId, @Param("id") Long id);

    @Select("SELECT * FROM journal_entries WHERE user_id = #{userId} AND client_id = #{clientId} FOR UPDATE")
    JournalEntry findJournalByClientIdForUpdate(@Param("userId") Long userId, @Param("clientId") String clientId);

    @Insert("INSERT INTO journal_entries(user_id, client_id, entry_date, mood, tags, content, status, version) "
            + "VALUES(#{userId}, #{j.clientId}, #{j.entryDate}, #{j.mood}, #{tagsJson}, #{j.content}, #{j.status}, 0) "
            + "ON DUPLICATE KEY UPDATE id = LAST_INSERT_ID(id)")
    @Options(useGeneratedKeys = true, keyProperty = "j.id")
    int insertJournal(@Param("userId") Long userId, @Param("j") SyncPushRequest.JournalItem j, @Param("tagsJson") String tagsJson);

    @Insert("INSERT INTO journal_entries(user_id, client_id, entry_date, mood, tags, content, status, deleted_at, purged_at, version) "
            + "VALUES(#{userId}, #{j.clientId}, #{j.entryDate}, #{j.mood}, #{tagsJson}, #{j.content}, 0, CURRENT_TIMESTAMP(3), NULL, 0) "
            + "ON DUPLICATE KEY UPDATE id = LAST_INSERT_ID(id)")
    @Options(useGeneratedKeys = true, keyProperty = "j.id")
    int insertTrashedJournal(@Param("userId") Long userId, @Param("j") SyncPushRequest.JournalItem j, @Param("tagsJson") String tagsJson);

    @Update("UPDATE journal_entries "
            + "SET entry_date = COALESCE(#{j.entryDate}, entry_date), "
            + "mood = CASE WHEN #{j.status} = 0 THEN mood ELSE #{j.mood} END, "
            + "tags = CASE WHEN #{j.status} = 0 THEN tags ELSE #{tagsJson} END, "
            + "content = CASE WHEN #{j.status} = 0 THEN content ELSE #{j.content} END, "
            + "status = #{j.status}, "
            + "deleted_at = CASE WHEN #{j.status} = 0 THEN CURRENT_TIMESTAMP(3) ELSE deleted_at END, "
            + "version = version + 1 "
            + "WHERE id = #{j.id} AND user_id = #{userId} AND version = #{j.baseVersion} "
            + "AND deleted_at IS NULL AND purged_at IS NULL AND (#{j.status} = 0 OR status = 1)")
    int updateJournal(@Param("userId") Long userId, @Param("j") SyncPushRequest.JournalItem j, @Param("tagsJson") String tagsJson);

    @Update("UPDATE journal_entries SET status = 0, deleted_at = CURRENT_TIMESTAMP(3), version = version + 1 "
            + "WHERE id = #{id} AND user_id = #{userId} AND status = 1 AND deleted_at IS NULL")
    int trashJournalDirect(@Param("userId") Long userId, @Param("id") Long id);

    @Update("UPDATE journal_entries SET status = 1, deleted_at = NULL, version = version + 1 "
            + "WHERE id = #{id} AND user_id = #{userId} AND version = #{baseVersion} AND deleted_at IS NOT NULL AND purged_at IS NULL")
    int restoreJournalWithVersion(@Param("userId") Long userId, @Param("id") Long id, @Param("baseVersion") Long baseVersion);

    @Update("UPDATE journal_entries SET status = 0, deleted_at = NULL, purged_at = CURRENT_TIMESTAMP(3), "
            + "content = '', mood = NULL, tags = NULL, version = version + 1 "
            + "WHERE id = #{id} AND user_id = #{userId} AND deleted_at IS NOT NULL")
    int purgeTrashedJournal(@Param("userId") Long userId, @Param("id") Long id);

    @Select("SELECT id, version, client_id, status, deleted_at FROM journal_entries WHERE id = #{id} AND user_id = #{userId} FOR UPDATE")
    SyncItemResult journalIdentity(@Param("userId") Long userId, @Param("id") Long id);
}
