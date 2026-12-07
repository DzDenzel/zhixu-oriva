package com.oriva.app.recycle;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.SseEventPublisher;
import com.oriva.common.auth.UserContext;
import com.oriva.plan.dto.PlanResponse;
import com.oriva.plan.dto.RemindMethods;
import com.oriva.plan.dto.RepeatRule;
import com.oriva.plan.entity.Plan;
import com.oriva.record.journal.JournalRules;
import com.oriva.record.journal.dto.JournalResponse;
import com.oriva.record.journal.entity.JournalEntry;
import com.oriva.schedule.dto.ScheduleResponse;
import com.oriva.schedule.entity.Schedule;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 跨端回收站服务：30 天服务端时钟超期清理、列表查询、单条恢复、单条彻删与一键清空。
 */
@Service
public class RecycleBinService {

    public static final int RETENTION_DAYS = 30;

    private final RecycleBinMapper mapper;
    private final ObjectMapper objectMapper;
    private final SseEventPublisher sseEventPublisher;

    @Autowired
    public RecycleBinService(
            RecycleBinMapper mapper,
            ObjectMapper objectMapper,
            @Autowired(required = false) SseEventPublisher sseEventPublisher) {
        this.mapper = mapper;
        this.objectMapper = objectMapper;
        this.sseEventPublisher = sseEventPublisher;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RecycleBinView listAndPurgeExpired(Long userId) {
        purgeExpiredForUser(userId);
        List<PlanResponse> plans = mapper.findTrashedPlans(userId).stream()
                .map(this::toPlanResponse)
                .toList();
        List<ScheduleResponse> schedules = mapper.findTrashedSchedules(userId).stream()
                .map(this::toScheduleResponse)
                .toList();
        List<JournalResponse> journals = mapper.findTrashedJournals(userId).stream()
                .map(this::toJournalResponse)
                .toList();
        return new RecycleBinView(RETENTION_DAYS, plans, schedules, journals);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Object restore(Long userId, String kind, Long id, Long baseVersion) {
        if ("plans".equals(kind)) {
            Plan row = mapper.findPlanForUpdate(userId, id);
            if (row == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
            }
            if (row.getDeletedAt() == null) {
                return toPlanResponse(row);
            }
            if (baseVersion != null && !Objects.equals(baseVersion, row.getVersion())) {
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            String resolvedType = row.getType();
            if (resolvedType != null && resolvedType.startsWith("custom:")
                    && Integer.valueOf(1).equals(mapper.isDeletedPlanType(userId, resolvedType))) {
                resolvedType = "其他";
            }
            mapper.restorePlan(userId, id, resolvedType);
            notifySyncNudge(userId, "plans", "recycle_bin");
            return toPlanResponse(mapper.findPlanForUpdate(userId, id));
        }
        if ("schedules".equals(kind)) {
            Schedule row = mapper.findScheduleForUpdate(userId, id);
            if (row == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
            }
            if (row.getDeletedAt() == null) {
                return toScheduleResponse(row);
            }
            if (baseVersion != null && !Objects.equals(baseVersion, row.getVersion())) {
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            mapper.restoreSchedule(userId, id);
            notifySyncNudge(userId, "schedules", "recycle_bin");
            return toScheduleResponse(mapper.findScheduleForUpdate(userId, id));
        }
        if ("journals".equals(kind)) {
            JournalEntry row = mapper.findJournalForUpdate(userId, id);
            if (row == null || (Integer.valueOf(0).equals(row.getStatus()) && row.getDeletedAt() == null)) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日常记录不存在");
            }
            if (row.getDeletedAt() == null && Integer.valueOf(1).equals(row.getStatus())) {
                return toJournalResponse(row);
            }
            if (baseVersion != null && !Objects.equals(baseVersion, row.getVersion())) {
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            mapper.restoreJournal(userId, id);
            notifySyncNudge(userId, "journals", "recycle_bin");
            return toJournalResponse(mapper.findJournalForUpdate(userId, id));
        }
        throw new BusinessException(ErrorCode.INVALID_PARAM, "不支持的回收站类型");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void purgeOne(Long userId, String kind, Long id, Long baseVersion) {
        if ("plans".equals(kind)) {
            Plan row = mapper.findPlanForUpdate(userId, id);
            if (row == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
            }
            if (row.getDeletedAt() == null) {
                if (baseVersion == null) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "请先移入回收站再执行彻底删除");
                }
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            if (baseVersion != null && !Objects.equals(baseVersion, row.getVersion())) {
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            recordTombstone(userId, "PLAN", row.getClientId(), row.getId());
            mapper.purgePlan(userId, id);
            notifySyncNudge(userId, "plans", "recycle_bin");
            return;
        }
        if ("schedules".equals(kind)) {
            Schedule row = mapper.findScheduleForUpdate(userId, id);
            if (row == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
            }
            if (row.getDeletedAt() == null) {
                if (baseVersion == null) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "请先移入回收站再执行彻底删除");
                }
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            if (baseVersion != null && !Objects.equals(baseVersion, row.getVersion())) {
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            recordTombstone(userId, "SCHEDULE", row.getClientId(), row.getId());
            mapper.purgeSchedule(userId, id);
            notifySyncNudge(userId, "schedules", "recycle_bin");
            return;
        }
        if ("journals".equals(kind)) {
            JournalEntry row = mapper.findJournalForUpdate(userId, id);
            if (row == null || (Integer.valueOf(0).equals(row.getStatus()) && row.getDeletedAt() == null)) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日常记录不存在");
            }
            if (row.getDeletedAt() == null) {
                if (baseVersion == null) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "请先移入回收站再执行彻底删除");
                }
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            if (baseVersion != null && !Objects.equals(baseVersion, row.getVersion())) {
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            recordTombstone(userId, "JOURNAL", row.getClientId(), row.getId());
            mapper.purgeJournal(userId, id);
            notifySyncNudge(userId, "journals", "recycle_bin");
            return;
        }
        throw new BusinessException(ErrorCode.INVALID_PARAM, "不支持的回收站类型");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Integer> emptyAll(Long userId) {
        List<Plan> plans = mapper.findTrashedPlansForUpdate(userId);
        List<Schedule> schedules = mapper.findTrashedSchedulesForUpdate(userId);
        List<JournalEntry> journals = mapper.findTrashedJournalsForUpdate(userId);

        int purgedPlans = 0;
        for (Plan p : plans) {
            recordTombstone(userId, "PLAN", p.getClientId(), p.getId());
            purgedPlans += mapper.purgePlan(userId, p.getId());
        }
        int purgedSchedules = 0;
        for (Schedule s : schedules) {
            recordTombstone(userId, "SCHEDULE", s.getClientId(), s.getId());
            purgedSchedules += mapper.purgeSchedule(userId, s.getId());
        }
        int purgedJournals = 0;
        for (JournalEntry j : journals) {
            recordTombstone(userId, "JOURNAL", j.getClientId(), j.getId());
            purgedJournals += mapper.purgeJournal(userId, j.getId());
        }
        if (purgedPlans + purgedSchedules + purgedJournals > 0) {
            notifySyncNudge(userId, "plans", "schedules", "journals", "recycle_bin");
        }
        return Map.of(
                "purgedPlans", purgedPlans,
                "purgedSchedules", purgedSchedules,
                "purgedJournals", purgedJournals
        );
    }

    @Scheduled(cron = "0 30 3 * * *")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void scheduledRecycleBinGc() {
        for (Plan p : mapper.findGlobalExpiredPlans()) {
            recordTombstone(p.getUserId(), "PLAN", p.getClientId(), p.getId());
            mapper.purgePlan(p.getUserId(), p.getId());
        }
        for (Schedule s : mapper.findGlobalExpiredSchedules()) {
            recordTombstone(s.getUserId(), "SCHEDULE", s.getClientId(), s.getId());
            mapper.purgeSchedule(s.getUserId(), s.getId());
        }
        for (JournalEntry j : mapper.findGlobalExpiredJournals()) {
            recordTombstone(j.getUserId(), "JOURNAL", j.getClientId(), j.getId());
            mapper.purgeJournal(j.getUserId(), j.getId());
        }
        mapper.gcExpiredJournalTombstones();
    }

    private void purgeExpiredForUser(Long userId) {
        for (Plan p : mapper.findExpiredPlansForUser(userId)) {
            recordTombstone(userId, "PLAN", p.getClientId(), p.getId());
            mapper.purgePlan(userId, p.getId());
        }
        for (Schedule s : mapper.findExpiredSchedulesForUser(userId)) {
            recordTombstone(userId, "SCHEDULE", s.getClientId(), s.getId());
            mapper.purgeSchedule(userId, s.getId());
        }
        for (JournalEntry j : mapper.findExpiredJournalsForUser(userId)) {
            recordTombstone(userId, "JOURNAL", j.getClientId(), j.getId());
            mapper.purgeJournal(userId, j.getId());
        }
    }

    private void recordTombstone(Long userId, String entityType, String clientId, Long targetId) {
        if (clientId != null && !clientId.isBlank()) {
            mapper.insertCreationTombstone(userId, entityType, clientId, targetId == null ? 0L : targetId);
        }
    }

    private void notifySyncNudge(Long userId, String... domains) {
        if (sseEventPublisher == null) return;
        Long deviceId = UserContext.deviceId();
        List<String> domainList = List.of(domains);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { sseEventPublisher.publishSyncNudge(userId, deviceId, domainList); }
            });
        } else {
            sseEventPublisher.publishSyncNudge(userId, deviceId, domainList);
        }
    }

    private PlanResponse toPlanResponse(Plan p) {
        return PlanResponse.builder()
                .id(p.getId())
                .clientId(p.getClientId())
                .userId(p.getUserId())
                .endedOccurrenceDate(p.getEndedOccurrenceDate())
                .statusLog(p.getStatusLog())
                .name(p.getName())
                .type(p.getType())
                .startTime(p.getStartTime())
                .endTime(p.getEndTime())
                .repeatRule(readJson(p.getRepeatRule(), RepeatRule.class))
                .color(p.getColor())
                .icon(p.getIcon())
                .remindAdvanceMin(p.getRemindAdvanceMin())
                .remindMethods(readJson(p.getRemindMethods(), RemindMethods.class))
                .status(p.getStatus())
                .version(p.getVersion())
                .deletedAt(p.getDeletedAt())
                .purgeAt(p.getDeletedAt() == null ? null : p.getDeletedAt().plusDays(RETENTION_DAYS))
                .createdAt(p.getCreatedAt())
                .updatedAt(p.getUpdatedAt())
                .build();
    }

    private ScheduleResponse toScheduleResponse(Schedule s) {
        return ScheduleResponse.builder()
                .id(s.getId())
                .clientId(s.getClientId())
                .userId(s.getUserId())
                .title(s.getTitle())
                .startDate(s.getStartDate())
                .startTime(s.getStartTime())
                .endDate(s.getEndDate())
                .endTime(s.getEndTime())
                .allDay(s.getAllDay())
                .location(s.getLocation())
                .locationLat(s.getLocationLat())
                .locationLon(s.getLocationLon())
                .note(s.getNote())
                .remindAdvanceMin(s.getRemindAdvanceMin())
                .repeatRule(s.getRepeatRule())
                .linkedPlanId(s.getLinkedPlanId())
                .tzId(s.getTzId())
                .status(s.getStatus())
                .version(s.getVersion())
                .deletedAt(s.getDeletedAt())
                .purgeAt(s.getDeletedAt() == null ? null : s.getDeletedAt().plusDays(RETENTION_DAYS))
                .createdAt(s.getCreatedAt())
                .updatedAt(s.getUpdatedAt())
                .build();
    }

    private JournalResponse toJournalResponse(JournalEntry e) {
        return JournalResponse.builder()
                .id(e.getId())
                .clientId(e.getClientId())
                .userId(e.getUserId())
                .entryDate(e.getEntryDate())
                .mood(e.getMood())
                .tags(JournalRules.parseTags(e.getTags(), objectMapper))
                .content(e.getContent())
                .status(e.getStatus())
                .version(e.getVersion())
                .deletedAt(e.getDeletedAt())
                .purgeAt(e.getDeletedAt() == null ? null : e.getDeletedAt().plusDays(RETENTION_DAYS))
                .createdAt(e.getCreatedAt())
                .updatedAt(e.getUpdatedAt())
                .build();
    }

    private <T> T readJson(String json, Class<T> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, type);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "计划配置解析失败");
        }
    }

    public record RecycleBinView(
            int retentionDays,
            List<PlanResponse> plans,
            List<ScheduleResponse> schedules,
            List<JournalResponse> journals
    ) {
    }
}
