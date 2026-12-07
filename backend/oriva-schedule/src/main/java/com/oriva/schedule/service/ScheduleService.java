package com.oriva.schedule.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.SseEventPublisher;
import com.oriva.schedule.ScheduleRules;
import com.oriva.schedule.dto.ScheduleResponse;
import com.oriva.schedule.dto.ScheduleUpsertRequest;
import com.oriva.schedule.entity.Schedule;
import com.oriva.schedule.mapper.ScheduleMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

@Service
public class ScheduleService {
    private final ScheduleMapper mapper;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private SseEventPublisher sseEventPublisher;

    @Autowired
    public ScheduleService(ScheduleMapper mapper, ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.objectMapper = objectMapper;
    }

    public List<ScheduleResponse> list(Long userId) {
        return mapper.findByUserId(userId).stream().map(this::toResponse).toList();
    }

    @Transactional
    public ScheduleResponse create(Long userId, ScheduleUpsertRequest req) {
        ScheduleRules.validate(req, objectMapper);
        validateClientId(req.getClientId());
        validateLinkedPlan(userId, req.getLinkedPlanId());
        if (req.getClientId() != null && mapper.countCreationTombstone(userId, req.getClientId()) > 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
        }
        Schedule s = new Schedule();
        s.setUserId(userId);
        s.setClientId(req.getClientId());
        apply(s, req);
        s.setStatus(1);
        s.setVersion(0L);
        mapper.insert(s);
        if (req.getClientId() != null && mapper.countCreationTombstone(userId, req.getClientId()) > 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
        }
        Schedule saved = mapper.findByIdForUpdate(s.getId());
        if (saved == null || saved.getDeletedAt() != null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "条目已移入回收站或已删除");
        }
        notifySyncNudge(userId, "schedules");
        return toResponse(saved);
    }

    @Transactional
    public ScheduleResponse update(Long userId, Long id, Long baseVersion, ScheduleUpsertRequest req) {
        if (baseVersion == null) throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
        Schedule old = mapper.findById(id);
        if (old == null || !old.getUserId().equals(userId) || old.getDeletedAt() != null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
        }
        ScheduleRules.validate(req, objectMapper);
        validateLinkedPlan(userId, req.getLinkedPlanId());
        Schedule s = new Schedule();
        s.setId(id);
        s.setUserId(userId);
        s.setVersion(baseVersion);
        apply(s, req);
        if (mapper.updateWithVersion(s) == 0) {
            Schedule latest = mapper.findByIdForUpdate(id);
            if (latest == null) {
                latest = mapper.findById(id);
            }
            if (latest == null || !latest.getUserId().equals(userId) || latest.getDeletedAt() != null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
            }
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
        notifySyncNudge(userId, "schedules");
        return toResponse(mapper.findById(id));
    }

    @Transactional
    public void delete(Long userId, Long id) {
        delete(userId, id, null);
    }

    @Transactional
    public void delete(Long userId, Long id, Long baseVersion) {
        Schedule old = mapper.findById(id);
        if (old == null) return;
        if (!old.getUserId().equals(userId)) throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
        if (old.getDeletedAt() != null) return;
        if (baseVersion == null) {
            mapper.delete(id, userId);
            notifySyncNudge(userId, "schedules", "recycle_bin");
        } else if (mapper.deleteWithVersion(id, userId, baseVersion) == 0) {
            Schedule current = mapper.findByIdForUpdate(id);
            if (current == null) return;
            if (!current.getUserId().equals(userId)) throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
            if (current.getDeletedAt() != null) return;
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        } else {
            notifySyncNudge(userId, "schedules", "recycle_bin");
        }
    }

    private void validateLinkedPlan(Long userId, Long linkedPlanId) {
        if (linkedPlanId != null && mapper.countActiveOwnedPlan(linkedPlanId, userId) == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "关联计划不存在或已删除");
        }
    }

    private void notifySyncNudge(Long userId, String... domains) {
        if (sseEventPublisher == null) return;
        List<String> domainList = List.of(domains);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { sseEventPublisher.publishSyncNudge(userId, null, domainList); }
            });
        } else {
            sseEventPublisher.publishSyncNudge(userId, null, domainList);
        }
    }

    private void validateClientId(String clientId) {
        if (clientId != null && (clientId.isBlank() || clientId.length() > 64))
            throw new BusinessException(ErrorCode.INVALID_PARAM, "clientId 长度须为 1 至 64");
    }

    private void apply(Schedule s, ScheduleUpsertRequest r) {
        s.setTitle(r.getTitle().trim());
        s.setStartDate(r.getStartDate());
        s.setStartTime(r.getStartTime());
        s.setEndDate(r.getEndDate());
        s.setEndTime(r.getEndTime());
        s.setAllDay(r.getAllDay());
        s.setLocation(r.getLocation());
        s.setLocationLat(r.getLocationLat());
        s.setLocationLon(r.getLocationLon());
        s.setNote(r.getNote());
        s.setRemindAdvanceMin(r.getRemindAdvanceMin());
        s.setRepeatRule(r.getRepeatRule());
        s.setLinkedPlanId(r.getLinkedPlanId());
        s.setTzId(r.getTzId());
    }

    private ScheduleResponse toResponse(Schedule s) {
        return ScheduleResponse.builder().id(s.getId()).clientId(s.getClientId()).userId(s.getUserId()).title(s.getTitle()).startDate(s.getStartDate()).startTime(s.getStartTime()).endDate(s.getEndDate()).endTime(s.getEndTime()).allDay(s.getAllDay()).location(s.getLocation()).locationLat(s.getLocationLat()).locationLon(s.getLocationLon()).note(s.getNote()).remindAdvanceMin(s.getRemindAdvanceMin()).repeatRule(s.getRepeatRule()).linkedPlanId(s.getLinkedPlanId()).tzId(s.getTzId()).status(s.getStatus()).version(s.getVersion()).createdAt(s.getCreatedAt()).updatedAt(s.getUpdatedAt()).build();
    }
}
