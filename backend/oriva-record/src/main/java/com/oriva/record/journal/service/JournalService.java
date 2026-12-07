package com.oriva.record.journal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.SseEventPublisher;
import com.oriva.record.journal.JournalRules;
import com.oriva.record.journal.dto.JournalResponse;
import com.oriva.record.journal.dto.JournalUpsertRequest;
import com.oriva.record.journal.entity.JournalEntry;
import com.oriva.record.journal.mapper.JournalMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 日常记录服务：CRUD、所有权隔离、乐观锁、clientId 幂等与 Markdown 导出。
 */
@Service
public class JournalService {

    private final JournalMapper journalMapper;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private SseEventPublisher sseEventPublisher;

    @Autowired
    public JournalService(JournalMapper journalMapper, ObjectMapper objectMapper) {
        this.journalMapper = journalMapper;
        this.objectMapper = objectMapper;
    }

    public List<JournalResponse> list(Long userId, LocalDate from, LocalDate to, String mood) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "开始日期不能晚于结束日期");
        }
        String normalizedMood = JournalRules.normalizeMood(mood);
        return journalMapper.findByUserIdFiltered(userId, from, to, normalizedMood)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional
    public JournalResponse create(Long userId, JournalUpsertRequest req) {
        JournalRules.validateClientId(req.getClientId());
        if (req.getClientId() != null && journalMapper.countCreationTombstone(userId, req.getClientId()) > 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
        }
        JournalEntry entry = new JournalEntry();
        entry.setUserId(userId);
        entry.setClientId(req.getClientId());
        applyValidated(entry, req);
        entry.setStatus(1);
        entry.setVersion(0L);
        journalMapper.insert(entry);
        if (req.getClientId() != null && journalMapper.countCreationTombstone(userId, req.getClientId()) > 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
        }
        JournalEntry saved = journalMapper.findByIdForUpdate(userId, entry.getId());
        if (saved == null || Integer.valueOf(0).equals(saved.getStatus()) || saved.getDeletedAt() != null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "条目已移入回收站或已删除");
        }
        notifySyncNudge(userId, "journals");
        return toResponse(saved);
    }

    @Transactional
    public JournalResponse update(Long userId, Long id, Long baseVersion, JournalUpsertRequest req) {
        if (baseVersion == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
        }
        JournalRules.validateClientId(req.getClientId());
        JournalEntry next = new JournalEntry();
        next.setId(id);
        next.setUserId(userId);
        next.setVersion(baseVersion);
        applyValidated(next, req);

        if (journalMapper.updateWithVersion(next) == 0) {
            JournalEntry current = journalMapper.findStateForUpdate(userId, id);
            if (current == null || Integer.valueOf(0).equals(current.getStatus()) || current.getDeletedAt() != null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日常记录不存在");
            }
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
        notifySyncNudge(userId, "journals");
        return toResponse(journalMapper.findById(userId, id));
    }

    @Transactional
    public void delete(Long userId, Long id, Long baseVersion) {
        JournalEntry current = journalMapper.findStateForUpdate(userId, id);
        if (current == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "日常记录不存在");
        }
        if (Integer.valueOf(0).equals(current.getStatus())) {
            return;
        }
        if (baseVersion == null) {
            journalMapper.softDelete(id, userId);
            notifySyncNudge(userId, "journals", "recycle_bin");
        } else if (journalMapper.softDeleteWithVersion(id, userId, baseVersion) == 0) {
            JournalEntry latest = journalMapper.findStateForUpdate(userId, id);
            if (latest == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日常记录不存在");
            }
            if (Integer.valueOf(0).equals(latest.getStatus())) {
                return;
            }
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        } else {
            notifySyncNudge(userId, "journals", "recycle_bin");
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

    public String exportMarkdown(Long userId, String format) {
        if (format != null && !"markdown".equalsIgnoreCase(format.trim())) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "仅支持 markdown 导出");
        }
        List<JournalEntry> entries = journalMapper.findAllActiveByUserId(userId);
        return JournalRules.exportMarkdown(userId, entries, objectMapper, LocalDateTime.now());
    }

    private void applyValidated(JournalEntry target, JournalUpsertRequest req) {
        if (req.getEntryDate() == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "记录日期不能为空");
        }
        target.setEntryDate(req.getEntryDate());
        target.setMood(JournalRules.normalizeMood(req.getMood()));
        List<String> normalizedTags = JournalRules.normalizeTags(req.getTags());
        target.setTags(JournalRules.serializeTags(normalizedTags, objectMapper));
        target.setContent(JournalRules.normalizeContent(req.getContent()));
    }

    private JournalResponse toResponse(JournalEntry e) {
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
                .createdAt(e.getCreatedAt())
                .updatedAt(e.getUpdatedAt())
                .build();
    }
}
