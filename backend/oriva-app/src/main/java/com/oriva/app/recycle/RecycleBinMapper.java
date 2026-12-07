package com.oriva.app.recycle;

import com.oriva.plan.entity.Plan;
import com.oriva.record.journal.entity.JournalEntry;
import com.oriva.schedule.entity.Schedule;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 回收站专用 Mapper（30 天惰性清理/全局 GC、列表、恢复与彻底删除）。
 */
@Mapper
public interface RecycleBinMapper {

    // ---- 用户级 30 天超期惰性清理 ----

    @Select("SELECT * FROM plans WHERE user_id = #{userId} AND deleted_at IS NOT NULL AND deleted_at <= CURRENT_TIMESTAMP(3) - INTERVAL 30 DAY FOR UPDATE")
    List<Plan> findExpiredPlansForUser(@Param("userId") Long userId);

    @Select("SELECT * FROM schedules WHERE user_id = #{userId} AND deleted_at IS NOT NULL AND deleted_at <= CURRENT_TIMESTAMP(3) - INTERVAL 30 DAY FOR UPDATE")
    List<Schedule> findExpiredSchedulesForUser(@Param("userId") Long userId);

    @Select("SELECT * FROM journal_entries WHERE user_id = #{userId} AND deleted_at IS NOT NULL AND deleted_at <= CURRENT_TIMESTAMP(3) - INTERVAL 30 DAY FOR UPDATE")
    List<JournalEntry> findExpiredJournalsForUser(@Param("userId") Long userId);

    // ---- 回收站列表与加锁 ----

    @Select("SELECT * FROM plans WHERE user_id = #{userId} AND deleted_at IS NOT NULL ORDER BY deleted_at DESC, id DESC")
    List<Plan> findTrashedPlans(@Param("userId") Long userId);

    @Select("SELECT * FROM schedules WHERE user_id = #{userId} AND deleted_at IS NOT NULL ORDER BY deleted_at DESC, id DESC")
    List<Schedule> findTrashedSchedules(@Param("userId") Long userId);

    @Select("SELECT * FROM journal_entries WHERE user_id = #{userId} AND status = 0 AND deleted_at IS NOT NULL AND purged_at IS NULL ORDER BY deleted_at DESC, id DESC")
    List<JournalEntry> findTrashedJournals(@Param("userId") Long userId);

    @Select("SELECT * FROM plans WHERE user_id = #{userId} AND deleted_at IS NOT NULL FOR UPDATE")
    List<Plan> findTrashedPlansForUpdate(@Param("userId") Long userId);

    @Select("SELECT * FROM schedules WHERE user_id = #{userId} AND deleted_at IS NOT NULL FOR UPDATE")
    List<Schedule> findTrashedSchedulesForUpdate(@Param("userId") Long userId);

    @Select("SELECT * FROM journal_entries WHERE user_id = #{userId} AND status = 0 AND deleted_at IS NOT NULL AND purged_at IS NULL FOR UPDATE")
    List<JournalEntry> findTrashedJournalsForUpdate(@Param("userId") Long userId);

    @Select("SELECT * FROM plans WHERE id = #{id} AND user_id = #{userId} FOR UPDATE")
    Plan findPlanForUpdate(@Param("userId") Long userId, @Param("id") Long id);

    @Select("SELECT * FROM schedules WHERE id = #{id} AND user_id = #{userId} FOR UPDATE")
    Schedule findScheduleForUpdate(@Param("userId") Long userId, @Param("id") Long id);

    @Select("SELECT * FROM journal_entries WHERE id = #{id} AND user_id = #{userId} FOR UPDATE")
    JournalEntry findJournalForUpdate(@Param("userId") Long userId, @Param("id") Long id);

    // ---- 恢复与彻删 ----

    @Select("SELECT deleted FROM plan_types WHERE user_id = #{userId} AND type_key = #{key} FOR SHARE")
    Integer isDeletedPlanType(@Param("userId") Long userId, @Param("key") String key);

    @Update("UPDATE plans SET deleted_at = NULL, type = #{resolvedType}, version = version + 1 "
            + "WHERE id = #{id} AND user_id = #{userId} AND deleted_at IS NOT NULL")
    int restorePlan(@Param("userId") Long userId, @Param("id") Long id, @Param("resolvedType") String resolvedType);

    @Update("UPDATE schedules SET deleted_at = NULL, version = version + 1 "
            + "WHERE id = #{id} AND user_id = #{userId} AND deleted_at IS NOT NULL")
    int restoreSchedule(@Param("userId") Long userId, @Param("id") Long id);

    @Update("UPDATE journal_entries SET status = 1, deleted_at = NULL, version = version + 1 "
            + "WHERE id = #{id} AND user_id = #{userId} AND deleted_at IS NOT NULL AND purged_at IS NULL")
    int restoreJournal(@Param("userId") Long userId, @Param("id") Long id);

    @Insert("INSERT INTO creation_tombstones(user_id, entity_type, client_id, target_id, purged_at) "
            + "VALUES(#{userId}, #{entityType}, #{clientId}, #{targetId}, CURRENT_TIMESTAMP(3)) "
            + "ON DUPLICATE KEY UPDATE target_id = creation_tombstones.target_id")
    int insertCreationTombstone(@Param("userId") Long userId,
                                @Param("entityType") String entityType,
                                @Param("clientId") String clientId,
                                @Param("targetId") Long targetId);

    @Delete("DELETE p, s FROM plans p LEFT JOIN plan_strategies s ON s.plan_id = p.id "
            + "WHERE p.id = #{id} AND p.user_id = #{userId} AND p.deleted_at IS NOT NULL")
    int purgePlan(@Param("userId") Long userId, @Param("id") Long id);

    @Delete("DELETE FROM schedules WHERE id = #{id} AND user_id = #{userId} AND deleted_at IS NOT NULL")
    int purgeSchedule(@Param("userId") Long userId, @Param("id") Long id);

    @Update("UPDATE journal_entries SET status = 0, deleted_at = NULL, purged_at = CURRENT_TIMESTAMP(3), "
            + "content = '', mood = NULL, tags = NULL, version = version + 1 "
            + "WHERE id = #{id} AND user_id = #{userId} AND deleted_at IS NOT NULL")
    int purgeJournal(@Param("userId") Long userId, @Param("id") Long id);

    // ---- 定时全局 GC ----

    @Select("SELECT * FROM plans WHERE deleted_at IS NOT NULL AND deleted_at <= CURRENT_TIMESTAMP(3) - INTERVAL 30 DAY LIMIT 500 FOR UPDATE")
    List<Plan> findGlobalExpiredPlans();

    @Select("SELECT * FROM schedules WHERE deleted_at IS NOT NULL AND deleted_at <= CURRENT_TIMESTAMP(3) - INTERVAL 30 DAY LIMIT 500 FOR UPDATE")
    List<Schedule> findGlobalExpiredSchedules();

    @Select("SELECT * FROM journal_entries WHERE deleted_at IS NOT NULL AND deleted_at <= CURRENT_TIMESTAMP(3) - INTERVAL 30 DAY LIMIT 500 FOR UPDATE")
    List<JournalEntry> findGlobalExpiredJournals();

    @Delete("DELETE FROM journal_entries WHERE status = 0 AND deleted_at IS NULL AND purged_at IS NOT NULL AND purged_at < CURRENT_TIMESTAMP(3) - INTERVAL 30 DAY LIMIT 1000")
    int gcExpiredJournalTombstones();
}
