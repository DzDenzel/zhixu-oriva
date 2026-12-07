package com.oriva.plan.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.PlanStatusLogRules;
import com.oriva.common.SseEventPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.oriva.plan.dto.PlanResponse;
import com.oriva.plan.dto.PlanUpsertRequest;
import com.oriva.plan.dto.RemindMethods;
import com.oriva.plan.dto.RepeatRule;
import com.oriva.plan.entity.Plan;
import com.oriva.plan.mapper.PlanMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 计划服务（plan 模块）。
 */
@Service
public class PlanService {

    private final PlanMapper planMapper;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private SseEventPublisher sseEventPublisher;

    public PlanService(PlanMapper planMapper, ObjectMapper objectMapper) {
        this.planMapper = planMapper;
        this.objectMapper = objectMapper;
    }

    public List<PlanResponse> list(Long userId) {
        return planMapper.findByUserId(userId).stream().map(this::toResponse).toList();
    }

    @Transactional
    public PlanResponse create(Long userId, PlanUpsertRequest req) {
        validateClientId(req.getClientId());
        if (req.getClientId() != null && planMapper.countCreationTombstone(userId, req.getClientId()) > 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
        }
        Plan plan = new Plan();
        plan.setUserId(userId);
        plan.setClientId(req.getClientId());
        apply(plan, req);
        plan.setStatus(1);
        plan.setVersion(0L);
        planMapper.insert(plan);
        if (req.getClientId() != null && planMapper.countCreationTombstone(userId, req.getClientId()) > 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
        }
        Plan saved = planMapper.findByIdForUpdate(plan.getId());
        if (saved == null || saved.getDeletedAt() != null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "条目已移入回收站或已删除");
        }
        notifySyncNudge(userId, "plans");
        return toResponse(saved);
    }

    @Transactional
    public PlanResponse update(Long userId, Long id, PlanUpsertRequest req, Long baseVersion) {
        Plan existing = planMapper.findById(id);
        if (existing == null || !existing.getUserId().equals(userId) || existing.getDeletedAt() != null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
        }
        if (baseVersion == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
        }
        Plan plan = new Plan();
        plan.setId(id);
        plan.setUserId(userId);
        validateClientId(req.getClientId());
        plan.setClientId(req.getClientId());
        apply(plan, req);
        plan.setVersion(baseVersion);
        int updated = planMapper.updateWithVersion(plan);
        if (updated == 0) {
            Plan latest = planMapper.findByIdForUpdate(id);
            if (latest == null) {
                latest = planMapper.findById(id);
            }
            if (latest == null || !latest.getUserId().equals(userId) || latest.getDeletedAt() != null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
            }
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
        notifySyncNudge(userId, "plans");
        return toResponse(planMapper.findById(id));
    }

    @Transactional
    public void delete(Long userId, Long id) {
        delete(userId, id, null);
    }

    @Transactional
    public void delete(Long userId, Long id, Long baseVersion) {
        Plan existing = planMapper.findById(id);
        if (existing == null) return;
        if (!existing.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
        }
        if (existing.getDeletedAt() != null) {
            return;
        }
        if (baseVersion == null) {
            planMapper.delete(id, userId);
            notifySyncNudge(userId, "plans", "recycle_bin");
        } else if (planMapper.deleteWithVersion(id, userId, baseVersion) == 0) {
            Plan current = planMapper.findByIdForUpdate(id);
            if (current == null) return;
            if (!current.getUserId().equals(userId)) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
            }
            if (current.getDeletedAt() != null) {
                return;
            }
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        } else {
            notifySyncNudge(userId, "plans", "recycle_bin");
        }
    }

    @Transactional
    public PlanResponse pause(Long userId, Long id) {
        return pause(userId, id, null);
    }

    @Transactional
    public PlanResponse pause(Long userId, Long id, LocalDate userDate) {
        Plan existing = planMapper.findByIdForUpdate(id);
        if (existing == null || !existing.getUserId().equals(userId) || existing.getDeletedAt() != null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
        }
        PlanStatusLogRules.validate(existing.getStatusLog(), objectMapper);
        var log = existing.getStatusLog() == null ? objectMapper.createArrayNode()
                : (com.fasterxml.jackson.databind.node.ArrayNode) readJson(existing.getStatusLog(), com.fasterxml.jackson.databind.JsonNode.class);
        int nextStatus = existing.getStatus() == 1 ? 0 : 1;
        log.addObject().put("date", (userDate == null ? LocalDate.now() : userDate).toString()).put("status", nextStatus);
        while (log.size() > 50) log.remove(0);
        existing.setStatus(nextStatus);
        existing.setStatusLog(writeJson(log));
        planMapper.updatePause(existing);
        notifySyncNudge(userId, "plans");
        return toResponse(planMapper.findById(id));
    }

    private void notifySyncNudge(Long userId, String... domains) {
        if (sseEventPublisher == null) {
            return;
        }
        List<String> domainList = List.of(domains);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sseEventPublisher.publishSyncNudge(userId, null, domainList);
                }
            });
        } else {
            sseEventPublisher.publishSyncNudge(userId, null, domainList);
        }
    }

    /**
     * 计划导出 ICS（V0.1 简版：每个计划一个 VEVENT，不含完整 RRULE，见 04-技术实现/实现记录）。
     */
    public String exportIcs(Long userId) {
        List<Plan> plans = planMapper.findByUserId(userId);
        DateTimeFormatter dtf = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");
        StringBuilder sb = new StringBuilder();
        appendIcsLine(sb, "BEGIN:VCALENDAR");
        appendIcsLine(sb, "VERSION:2.0");
        appendIcsLine(sb, "PRODID:-//ORIVA//V2.6//CN");
        for (Plan p : plans) {
            LocalDate base = LocalDate.now();
            LocalDateTime start = LocalDateTime.of(base, p.getStartTime());
            LocalDateTime end = LocalDateTime.of(base, p.getEndTime());
            if (!end.isAfter(start)) {
                end = end.plusDays(1);
            }
            appendIcsLine(sb, "BEGIN:VEVENT");
            appendIcsLine(sb, "UID:plan-" + p.getId() + "@planlock");
            appendIcsLine(sb, "DTSTAMP:" + LocalDateTime.now().format(dtf));
            appendIcsLine(sb, "DTSTART:" + start.format(dtf));
            appendIcsLine(sb, "DTEND:" + end.format(dtf));
            appendIcsLine(sb, "SUMMARY:" + icsText(p.getName()));
            appendIcsLine(sb, "CATEGORIES:" + icsText(p.getType()));
            appendIcsLine(sb, "END:VEVENT");
        }
        appendIcsLine(sb, "END:VCALENDAR");
        return sb.toString();
    }

    private void validateClientId(String clientId) {
        if (clientId != null && (clientId.isBlank() || clientId.length() > 64))
            throw new BusinessException(ErrorCode.INVALID_PARAM, "clientId 长度须为 1 至 64");
    }

    private String icsText(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.replace("\r\n", "\n").replace("\r", "\n");
        StringBuilder cleaned = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            // Strip ASCII control characters other than '\n' (which becomes literal "\\n")
            if ((ch < 0x20 && ch != '\n') || ch == 0x7F) {
                continue;
            }
            cleaned.append(ch);
        }
        return cleaned.toString()
                .replace("\\", "\\\\")
                .replace(";", "\\;")
                .replace(",", "\\,")
                .replace("\n", "\\n");
    }

    /** Fold a logical ICS line at 75 UTF-8 octets per RFC 5545 §3.1 without splitting codepoints. */
    private static void appendIcsLine(StringBuilder sb, String line) {
        int lineBytes = 0;
        int offset = 0;
        while (offset < line.length()) {
            int codePoint = line.codePointAt(offset);
            int charCount = Character.charCount(codePoint);
            String token = line.substring(offset, offset + charCount);
            int tokenBytes = token.getBytes(StandardCharsets.UTF_8).length;
            if (lineBytes + tokenBytes > 75 && lineBytes > 0) {
                sb.append("\r\n ");
                lineBytes = 1;
            }
            sb.append(token);
            lineBytes += tokenBytes;
            offset += charCount;
        }
        sb.append("\r\n");
    }

    private void apply(Plan plan, PlanUpsertRequest req) {
        PlanStatusLogRules.validate(req.getStatusLog(), objectMapper);
        plan.setEndedOccurrenceDate(req.getEndedOccurrenceDate());
        plan.setStatusLog(req.getStatusLog());
        plan.setName(req.getName());
        plan.setType(req.getType() != null && req.getType().startsWith("custom:") && Integer.valueOf(1).equals(planMapper.isDeletedPlanType(plan.getUserId(),req.getType())) ? "其他" : req.getType());
        plan.setStartTime(req.getStartTime());
        plan.setEndTime(req.getEndTime());
        plan.setRepeatRule(writeJson(req.getRepeatRule()));
        plan.setColor(req.getColor());
        plan.setIcon(req.getIcon());
        plan.setRemindAdvanceMin(req.getRemindAdvanceMin());
        plan.setRemindMethods(writeJson(req.getRemindMethods()));
    }

    private PlanResponse toResponse(Plan p) {
        return PlanResponse.builder()
                .id(p.getId()).clientId(p.getClientId())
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
                .createdAt(p.getCreatedAt())
                .updatedAt(p.getUpdatedAt())
                .build();
    }

    private String writeJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "JSON 序列化失败");
        }
    }

    private <T> T readJson(String json, Class<T> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "JSON 解析失败");
        }
    }
}
