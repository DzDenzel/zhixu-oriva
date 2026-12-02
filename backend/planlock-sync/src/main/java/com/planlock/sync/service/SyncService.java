package com.planlock.sync.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.planlock.common.BusinessException;
import com.planlock.common.ErrorCode;
import com.planlock.common.PlanStatusLogRules;
import com.planlock.record.journal.JournalRules;
import com.planlock.record.journal.entity.JournalEntry;
import com.planlock.schedule.ScheduleRules;
import com.planlock.schedule.dto.ScheduleUpsertRequest;
import com.planlock.sync.dto.SyncItemResult;
import com.planlock.sync.dto.SyncJournalView;
import com.planlock.sync.dto.SyncPullResponse;
import com.planlock.sync.dto.SyncPushRequest;
import com.planlock.sync.dto.SyncPushResponse;
import com.planlock.sync.mapper.SyncMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Full snapshot sync with optimistic conflicts and persistent creation identities. */
@Service
@RequiredArgsConstructor
public class SyncService {

    private static final Pattern PLUGIN_KEY = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern PLUGIN_VERSION = Pattern.compile("[A-Za-z0-9._+-]{1,128}");
    private static final int MAX_PLUGIN_JSON_BYTES = 16_384;
    private static final int MAX_ACTIVE_PLUGIN_RECORDS = 200;
    private static final int MAX_RETAINED_RECORDS_PER_PLUGIN = 400;
    private static final String RECORD_TOMBSTONE_JSON = "{}";

    private final SyncMapper syncMapper;
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    public SyncPullResponse pull(Long userId) {
        List<SyncJournalView> journals = syncMapper.pullJournalEntries(userId).stream()
                .map(this::toJournalView)
                .toList();
        return SyncPullResponse.builder()
                .plans(syncMapper.pullPlans(userId))
                .schedules(syncMapper.pullSchedules(userId))
                .strategies(syncMapper.pullStrategies(userId))
                .planTypes(syncMapper.pullPlanTypes(userId))
                .journals(journals)
                .userPlugins(syncMapper.pullUserPlugins(userId))
                .pluginRecords(syncMapper.pullPluginRecords(userId))
                .recordCounts(Map.of(
                        "execution", syncMapper.countExecutions(userId),
                        "violation", syncMapper.countViolations(userId),
                        "unlock", syncMapper.countUnlocks(userId)))
                .build();
    }

    @Transactional
    public SyncPushResponse push(Long userId, SyncPushRequest req) {
        List<SyncItemResult> results = new ArrayList<>();
        checkBatchSize(req.getUserPlugins(), SyncPushRequest.MAX_USER_PLUGINS);
        checkBatchSize(req.getPluginRecords(), SyncPushRequest.MAX_PLUGIN_RECORDS);
        boolean hasPluginWrites = (req.getUserPlugins() != null && !req.getUserPlugins().isEmpty())
                || (req.getPluginRecords() != null && !req.getPluginRecords().isEmpty());
        PluginStorageBudget budget = hasPluginWrites ? preparePluginStorage(userId) : null;
        if (req.getPlanTypes() != null) {
            for (var item : req.getPlanTypes()) {
                String key = "planType:" + item.getTypeKey();
                try {
                    com.planlock.sync.PlanTypeRules.validate(item.getTypeKey(), item.getName(), item.getColor(), item.getMutationId());
                    item.setName(com.planlock.sync.PlanTypeRules.name(item.getName()));
                    item.setDeleted(Boolean.TRUE.equals(item.getDeleted()));
                    syncMapper.upsertPlanType(userId, item);
                    syncMapper.reassignDeletedPlanType(userId, item.getTypeKey());
                    results.add(SyncItemResult.builder().key(key).ok(true).code(0).message("ok").version(syncMapper.planTypeVersion(userId,item.getTypeKey())).clientId(item.getMutationId()).build());
                } catch (BusinessException e) { results.add(fail(key,e,item.getMutationId())); }
            }
        }
        if (req.getPlans() != null) {
            for (var item : req.getPlans()) {
                String key = "plan:" + item.getId();
                try {
                    pushPlan(userId, item);
                    results.add(ok(key, syncMapper.planIdentity(userId, item.getId())));
                } catch (BusinessException e) {
                    results.add(fail(key, e, item.getClientId()));
                }
            }
        }
        if (req.getStrategies() != null) {
            for (var item : req.getStrategies()) {
                String key = "strategy:" + item.getPlanId();
                try {
                    pushStrategy(userId, item);
                    results.add(ok(key, syncMapper.strategyIdentity(userId, item.getPlanId())));
                } catch (BusinessException e) {
                    results.add(fail(key, e, null));
                }
            }
        }
        if (req.getSchedules() != null) {
            for (var item : req.getSchedules()) {
                String key = "schedule:" + item.getId();
                try {
                    pushSchedule(userId, item);
                    results.add(ok(key, syncMapper.scheduleIdentity(userId, item.getId())));
                } catch (BusinessException e) {
                    results.add(fail(key, e, item.getClientId()));
                }
            }
        }
        if (req.getJournals() != null) {
            if (req.getJournals().size() > JournalRules.MAX_SYNC_BATCH_SIZE) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "单次同步日常记录不能超过 500 条");
            }
            for (var item : req.getJournals()) {
                if (item == null) {
                    results.add(fail("journal:null", new BusinessException(ErrorCode.INVALID_PARAM, "日常记录条目不能为空"), null));
                    continue;
                }
                String key = "journal:" + item.getId();
                try {
                    pushJournal(userId, item);
                    results.add(ok(key, syncMapper.journalIdentity(userId, item.getId())));
                } catch (BusinessException e) {
                    results.add(fail(key, e, item.getClientId()));
                }
            }
        }
        pushPluginItems(req.getUserPlugins(), "userPlugin", SyncPushRequest.UserPluginItem::getPluginId,
                item -> null, item -> pushUserPlugin(userId, item, budget), results);
        pushPluginItems(req.getPluginRecords(), "pluginRecord", item -> item.getPluginId() + ":" + item.getRecordKey(),
                SyncPushRequest.PluginRecordItem::getClientId, item -> pushPluginRecord(userId, item, budget), results);
        return new SyncPushResponse(results);
    }

    private PluginStorageBudget preparePluginStorage(Long userId) {
        if (syncMapper.lockPluginSyncUser(userId) == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        var expiredUserPlugins = syncMapper.expiredUserPluginIds(userId);
        if (!expiredUserPlugins.isEmpty()) {
            syncMapper.purgeExpiredUserPlugins(userId, expiredUserPlugins);
        }
        var expiredPluginRecords = syncMapper.expiredPluginRecordIds(userId);
        if (!expiredPluginRecords.isEmpty()) {
            syncMapper.purgeExpiredPluginRecords(userId, expiredPluginRecords);
        }
        return new PluginStorageBudget(syncMapper.userPluginUsage(userId), syncMapper.pluginRecordUsage(userId));
    }

    private static void checkBatchSize(List<?> items, int limit) {
        if (items != null && items.size() > limit) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "插件同步批次超过 " + limit + " 条");
        }
    }

    private <T> void pushPluginItems(List<T> items, String type, Function<T, String> itemKey,
                                     Function<T, String> clientId, Function<T, SyncItemResult> write,
                                     List<SyncItemResult> results) {
        if (items == null) {
            return;
        }
        for (T item : items) {
            if (item == null) {
                results.add(fail(type + ":null", new BusinessException(ErrorCode.INVALID_PARAM), null));
                continue;
            }
            String key = type + ":" + itemKey.apply(item);
            try {
                results.add(ok(key, write.apply(item)));
            } catch (BusinessException e) {
                results.add(fail(key, e, clientId.apply(item)));
            }
        }
    }

    private SyncItemResult pushUserPlugin(Long userId, SyncPushRequest.UserPluginItem item, PluginStorageBudget budget) {
        validatePluginKey(item.getPluginId(), "pluginId");
        boolean deleted = Boolean.TRUE.equals(item.getDeleted());
        item.setDeleted(deleted);
        if (item.getConfigJson() != null) {
            validatePluginJson(item.getConfigJson());
        }
        if (deleted) {
            item.setConfigJson(null);
        }
        if (item.getPluginVersion() == null || !PLUGIN_VERSION.matcher(item.getPluginVersion()).matches()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "pluginVersion 格式无效");
        }
        validatePluginKey(item.getSourceId(), "sourceId");

        var current = syncMapper.findUserPlugin(userId, item);
        item.setEnabled(!deleted && (item.getEnabled() == null ? current != null && current.isEnabled() : item.getEnabled()));
        if (current == null) {
            requireCreateVersion(item.getBaseVersion());
            if (deleted) {
                return pluginIdentity(null, 1, null);
            }
        } else if (isPreviousVersion(item.getBaseVersion(), current.getSyncVersion(), 1)
                && item.getPluginVersion().equals(current.getPluginVersion())
                && item.getSourceId().equals(current.getSourceId()) && item.getEnabled() == current.isEnabled()
                && deleted == current.isDeleted() && Objects.equals(item.getConfigJson(), current.getConfigJson())) {
            return pluginIdentity(current.getId(), current.getSyncVersion(), null);
        } else if (!Objects.equals(item.getBaseVersion(), current.getSyncVersion())) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }

        boolean newRow = current == null;
        int addedBytes = jsonBytes(item.getConfigJson()) - (newRow ? 0 : jsonBytes(current.getConfigJson()));
        budget.checkUserPluginWrite(newRow, addedBytes);
        if (newRow) {
            syncMapper.insertUserPlugin(userId, item);
        } else {
            requirePluginUpdate(syncMapper.updateUserPlugin(userId, item));
        }
        budget.wroteUserPlugin(newRow, addedBytes);
        var saved = syncMapper.findUserPlugin(userId, item);
        return pluginIdentity(saved.getId(), saved.getSyncVersion(), null);
    }

    private SyncItemResult pushPluginRecord(Long userId, SyncPushRequest.PluginRecordItem item, PluginStorageBudget budget) {
        validatePluginKey(item.getPluginId(), "pluginId");
        validateRecordKey(item.getRecordKey());
        JournalRules.validateClientId(item.getClientId());
        boolean deleted = Boolean.TRUE.equals(item.getDeleted());
        item.setDeleted(deleted);
        validatePluginJson(item.getPayloadJson());
        if (deleted) {
            item.setPayloadJson(RECORD_TOMBSTONE_JSON);
        }

        var current = syncMapper.findPluginRecord(userId, item);
        if (current == null) {
            requireCreateVersion(item.getBaseVersion());
            if (deleted) {
                return pluginIdentity(null, 0, item.getClientId());
            }
        } else if (Objects.equals(item.getClientId(), current.getClientId())
                && isPreviousVersion(item.getBaseVersion(), current.getVersion(), 0)
                && deleted == current.isDeleted() && item.getPayloadJson().equals(current.getPayloadJson())) {
            return pluginIdentity(current.getId(), current.getVersion(), current.getClientId());
        } else if (!Objects.equals(item.getBaseVersion(), current.getVersion())) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }

        if (!deleted && (current == null || current.isDeleted())
                && syncMapper.countActivePluginRecords(userId, item.getPluginId()) >= MAX_ACTIVE_PLUGIN_RECORDS) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "每个插件最多保存 200 条记录");
        }
        boolean newRow = current == null;
        if (newRow && syncMapper.countRetainedPluginRecords(userId, item.getPluginId()) >= MAX_RETAINED_RECORDS_PER_PLUGIN) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "每个插件最多保留 400 条记录（含已删除记录）");
        }
        int addedBytes = jsonBytes(item.getPayloadJson()) - (newRow ? 0 : jsonBytes(current.getPayloadJson()));
        budget.checkPluginRecordWrite(newRow, addedBytes);
        if (newRow) {
            syncMapper.insertPluginRecord(userId, item);
        } else {
            requirePluginUpdate(syncMapper.updatePluginRecord(userId, item));
        }
        budget.wrotePluginRecord(newRow, addedBytes);
        var saved = syncMapper.findPluginRecord(userId, item);
        return pluginIdentity(saved.getId(), saved.getVersion(), saved.getClientId());
    }

    private static int jsonBytes(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static void validatePluginKey(String value, String field) {
        if (value == null || !PLUGIN_KEY.matcher(value).matches()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, field + " 格式无效");
        }
    }

    private static void validateRecordKey(String key) {
        if (key == null || key.length() > 128
                || key.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0xfeff)
                || key.codePoints().anyMatch(Character::isISOControl)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(key)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "recordKey 格式无效");
        }
    }

    private void validatePluginJson(String value) {
        if (value == null || value.length() > MAX_PLUGIN_JSON_BYTES
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)
                || jsonBytes(value) > MAX_PLUGIN_JSON_BYTES) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "插件 JSON 必须有效且不超过 16384 UTF-8 字节");
        }
        try {
            if (!objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(value).isMissingNode()) {
                return;
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // Report the validation failure without echoing plugin data.
        }
        throw new BusinessException(ErrorCode.INVALID_PARAM, "插件数据必须是有效 JSON");
    }

    private static void requireCreateVersion(Long baseVersion) {
        if (baseVersion != null) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
    }

    private static boolean isPreviousVersion(Long baseVersion, long savedVersion, long initialVersion) {
        return baseVersion == null ? savedVersion == initialVersion
                : savedVersion > initialVersion && baseVersion == savedVersion - 1;
    }

    private static void requirePluginUpdate(int rows) {
        if (rows != 1) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
    }

    private static SyncItemResult pluginIdentity(Long id, long version, String clientId) {
        return SyncItemResult.builder().id(id).version(version).clientId(clientId).build();
    }

    private void pushJournal(Long userId, SyncPushRequest.JournalItem item) {
        JournalRules.validateClientId(item.getClientId());
        if (item.getEntryDate() == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "记录日期不能为空");
        }
        item.setMood(JournalRules.normalizeMood(item.getMood()));
        List<String> normalizedTags = JournalRules.normalizeTags(item.getTags());
        item.setTags(normalizedTags);
        String tagsJson = JournalRules.serializeTags(normalizedTags, objectMapper);
        item.setContent(JournalRules.normalizeContent(item.getContent()));
        if (item.getStatus() == null) {
            item.setStatus(1);
        }
        if (item.getStatus() != 0 && item.getStatus() != 1) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "日常记录状态无效");
        }
        if (item.getId() == null) {
            syncMapper.insertJournal(userId, item, tagsJson);
            return;
        }
        if (item.getBaseVersion() == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
        }
        if (syncMapper.updateJournal(userId, item, tagsJson) == 0) {
            if (syncMapper.countOwnedJournal(item.getId(), userId) == 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日常记录不存在");
            }
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
    }

    private SyncJournalView toJournalView(JournalEntry e) {
        SyncJournalView view = new SyncJournalView();
        view.setId(e.getId());
        view.setClientId(e.getClientId());
        view.setUserId(e.getUserId());
        view.setEntryDate(e.getEntryDate());
        view.setMood(e.getMood());
        view.setTags(JournalRules.parseTags(e.getTags(), objectMapper));
        view.setContent(e.getContent());
        view.setStatus(e.getStatus());
        view.setVersion(e.getVersion());
        view.setCreatedAt(e.getCreatedAt());
        view.setUpdatedAt(e.getUpdatedAt());
        return view;
    }

    private void validateClientId(String clientId) {
        if (clientId != null && (clientId.isBlank() || clientId.length() > 64)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "clientId 长度须为 1 至 64");
        }
    }

    private void pushSchedule(Long userId, SyncPushRequest.ScheduleItem item) {
        validateClientId(item.getClientId());
        ScheduleUpsertRequest input = new ScheduleUpsertRequest();
        input.setStartDate(item.getStartDate());
        input.setEndDate(item.getEndDate());
        input.setStartTime(item.getStartTime());
        input.setEndTime(item.getEndTime());
        input.setAllDay(item.getAllDay());
        input.setLocationLat(item.getLocationLat());
        input.setLocationLon(item.getLocationLon());
        input.setRepeatRule(item.getRepeatRule());
        ScheduleRules.validate(input, objectMapper);

        if (item.getStatus() == null) {
            item.setStatus(1);
        }
        if (item.getId() == null) {
            syncMapper.insertSchedule(userId, item);
            return;
        }
        if (item.getBaseVersion() == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
        }
        if (syncMapper.updateSchedule(userId, item) == 0) {
            if (syncMapper.countOwnedSchedule(item.getId(), userId) == 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
            }
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
    }

    private void pushPlan(Long userId, SyncPushRequest.PlanItem item) {
        if (item.getType() != null && item.getType().startsWith("custom:") && Integer.valueOf(1).equals(syncMapper.isDeletedPlanType(userId, item.getType()))) item.setType("其他");
        PlanStatusLogRules.validate(item.getStatusLog(), objectMapper);
        validateClientId(item.getClientId());
        if (item.getRemindAdvanceMin() == null) {
            item.setRemindAdvanceMin(15);
        }
        if (item.getStatus() == null) {
            item.setStatus(1);
        }
        if (item.getId() == null) {
            syncMapper.insertPlan(userId, item);
            return;
        }
        if (item.getBaseVersion() == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
        }
        if (syncMapper.updatePlan(userId, item) == 0) {
            if (syncMapper.countOwnedPlan(item.getId(), userId) == 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
            }
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
    }

    private void pushStrategy(Long userId, SyncPushRequest.StrategyItem item) {
        if (syncMapper.countOwnedPlan(item.getPlanId(), userId) == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
        }
        if (syncMapper.countStrategy(item.getPlanId()) == 0) {
            // Normalize omitted boolean switches to match NOT NULL DEFAULT 0 on initial insert.
            if (item.getAutoDnd() == null) {
                item.setAutoDnd(false);
            }
            if (item.getNotifySilence() == null) {
                item.setNotifySilence(false);
            }
            if (syncMapper.insertStrategy(item) == 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
            }
            return;
        }
        if (item.getBaseVersion() == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
        }
        if (syncMapper.updateStrategy(item) == 0) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
    }

    private SyncItemResult ok(String key, SyncItemResult identity) {
        if (identity == null) {
            identity = new SyncItemResult();
        }
        identity.setKey(key);
        identity.setOk(true);
        identity.setCode(0);
        identity.setMessage("ok");
        return identity;
    }

    private SyncItemResult fail(String key, BusinessException e, String clientId) {
        return SyncItemResult.builder()
                .key(key).ok(false).code(e.getCode()).message(e.getMessage()).clientId(clientId)
                .build();
    }
}
