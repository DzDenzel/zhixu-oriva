package com.oriva.sync.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oriva.common.BusinessException;
import com.oriva.common.ErrorCode;
import com.oriva.common.PlanStatusLogRules;
import com.oriva.common.SseEventPublisher;
import com.oriva.common.auth.UserContext;
import com.oriva.sync.dto.SyncPlanView;
import com.oriva.record.journal.JournalRules;
import com.oriva.record.journal.entity.JournalEntry;
import com.oriva.schedule.ScheduleRules;
import com.oriva.schedule.dto.ScheduleUpsertRequest;
import com.oriva.schedule.entity.Schedule;
import com.oriva.sync.dto.SyncItemResult;
import com.oriva.sync.dto.SyncJournalView;
import com.oriva.sync.dto.SyncPullResponse;
import com.oriva.sync.dto.SyncPushRequest;
import com.oriva.sync.dto.SyncPushResponse;
import com.oriva.sync.mapper.SyncMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 全量快照同步与显式四态动作（UPSERT/TRASH/RESTORE/PURGE）服务，支持逐条目 JDBC Savepoint 原子回滚与墓碑防复活。
 */
@Service
public class SyncService {

    private static final Pattern PLUGIN_KEY = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern PLUGIN_VERSION = Pattern.compile("[A-Za-z0-9._+-]{1,128}");
    private static final int MAX_PLUGIN_JSON_BYTES = 16_384;
    private static final int MAX_ACTIVE_PLUGIN_RECORDS = 200;
    private static final int MAX_RETAINED_RECORDS_PER_PLUGIN = 400;
    private static final String RECORD_TOMBSTONE_JSON = "{}";
    private static final Set<String> VALID_OPERATIONS = Set.of("UPSERT", "TRASH", "RESTORE", "PURGE");

    private final SyncMapper syncMapper;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private SseEventPublisher sseEventPublisher;

    @Autowired
    public SyncService(SyncMapper syncMapper, ObjectMapper objectMapper) {
        this.syncMapper = syncMapper;
        this.objectMapper = objectMapper;
    }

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
                .deletedPlans(syncMapper.pullDeletedPlans(userId))
                .deletedStrategies(syncMapper.pullDeletedStrategies(userId))
                .deletedSchedules(syncMapper.pullDeletedSchedules(userId))
                .recordCounts(Map.of(
                        "execution", syncMapper.countExecutions(userId),
                        "violation", syncMapper.countViolations(userId),
                        "unlock", syncMapper.countUnlocks(userId)))
                .build();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SyncPushResponse push(Long userId, SyncPushRequest req) {
        List<SyncItemResult> results = new ArrayList<>();
        Set<String> nudgedDomains = new LinkedHashSet<>();
        checkBatchSize(req.getUserPlugins(), SyncPushRequest.MAX_USER_PLUGINS);
        checkBatchSize(req.getPluginRecords(), SyncPushRequest.MAX_PLUGIN_RECORDS);
        boolean hasPluginWrites = (req.getUserPlugins() != null && !req.getUserPlugins().isEmpty())
                || (req.getPluginRecords() != null && !req.getPluginRecords().isEmpty());
        PluginStorageBudget budget = hasPluginWrites ? preparePluginStorage(userId) : null;

        if (req.getPlanTypes() != null) {
            for (var item : req.getPlanTypes()) {
                String key = "planType:" + item.getTypeKey();
                try {
                    SyncItemResult res = runInItemSavepoint(() -> {
                        com.oriva.sync.PlanTypeRules.validate(item.getTypeKey(), item.getName(), item.getColor(), item.getMutationId());
                        item.setName(com.oriva.sync.PlanTypeRules.name(item.getName()));
                        item.setDeleted(Boolean.TRUE.equals(item.getDeleted()));
                        syncMapper.upsertPlanType(userId, item);
                        syncMapper.reassignDeletedPlanType(userId, item.getTypeKey());
                        return SyncItemResult.builder()
                                .key(key).ok(true).code(0).message("ok")
                                .version(syncMapper.planTypeVersion(userId, item.getTypeKey()))
                                .clientId(item.getMutationId())
                                .build();
                    });
                    results.add(res);
                    nudgedDomains.add("plans");
                } catch (BusinessException e) {
                    results.add(fail(key, e, item.getMutationId()));
                }
            }
        }
        if (req.getPlans() != null) {
            for (var item : req.getPlans()) {
                String key = "plan:" + (item == null ? null : item.getId());
                try {
                    if (item == null) {
                        throw new BusinessException(ErrorCode.INVALID_PARAM, "计划条目不能为空");
                    }
                    SyncItemResult identity = runInItemSavepoint(() -> pushPlan(userId, item));
                    results.add(ok(key, identity));
                    nudgedDomains.add("plans");
                    if (!"UPSERT".equals(normalizeOperation(item.getOperation(), false))) {
                        nudgedDomains.add("recycle_bin");
                    }
                } catch (BusinessException e) {
                    results.add(fail(key, e, item == null ? null : item.getClientId()));
                }
            }
        }
        if (req.getStrategies() != null) {
            for (var item : req.getStrategies()) {
                String key = "strategy:" + (item == null ? null : item.getPlanId());
                try {
                    if (item == null) {
                        throw new BusinessException(ErrorCode.INVALID_PARAM, "策略条目不能为空");
                    }
                    SyncItemResult identity = runInItemSavepoint(() -> {
                        pushStrategy(userId, item);
                        return syncMapper.strategyIdentity(userId, item.getPlanId());
                    });
                    results.add(ok(key, identity));
                    nudgedDomains.add("plans");
                } catch (BusinessException e) {
                    results.add(fail(key, e, null));
                }
            }
        }
        if (req.getSchedules() != null) {
            for (var item : req.getSchedules()) {
                String key = "schedule:" + (item == null ? null : item.getId());
                try {
                    if (item == null) {
                        throw new BusinessException(ErrorCode.INVALID_PARAM, "日程条目不能为空");
                    }
                    SyncItemResult identity = runInItemSavepoint(() -> pushSchedule(userId, item));
                    results.add(ok(key, identity));
                    nudgedDomains.add("schedules");
                    if (!"UPSERT".equals(normalizeOperation(item.getOperation(), false))) {
                        nudgedDomains.add("recycle_bin");
                    }
                } catch (BusinessException e) {
                    results.add(fail(key, e, item == null ? null : item.getClientId()));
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
                    SyncItemResult identity = runInItemSavepoint(() -> pushJournal(userId, item));
                    results.add(ok(key, identity));
                    nudgedDomains.add("journals");
                    if (!"UPSERT".equals(normalizeOperation(item.getOperation(), Integer.valueOf(0).equals(item.getStatus())))) {
                        nudgedDomains.add("recycle_bin");
                    }
                } catch (BusinessException e) {
                    results.add(fail(key, e, item.getClientId()));
                }
            }
        }
        pushPluginItems(req.getUserPlugins(), "userPlugin", SyncPushRequest.UserPluginItem::getPluginId,
                item -> null, item -> pushUserPlugin(userId, item, budget), results, nudgedDomains);
        pushPluginItems(req.getPluginRecords(), "pluginRecord", item -> item.getPluginId() + ":" + item.getRecordKey(),
                SyncPushRequest.PluginRecordItem::getClientId, item -> pushPluginRecord(userId, item, budget), results, nudgedDomains);

        if (!nudgedDomains.isEmpty() && sseEventPublisher != null) {
            final Long sourceDeviceId = UserContext.deviceId();
            final List<String> domains = List.copyOf(nudgedDomains);
            runAfterCommit(() -> sseEventPublisher.publishSyncNudge(userId, sourceDeviceId, domains));
        }
        return new SyncPushResponse(results);
    }

    private <T> T runInItemSavepoint(Supplier<T> action) {
        if (transactionManager != null && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionTemplate nested = new TransactionTemplate(transactionManager);
            nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
            return nested.execute(status -> action.get());
        }
        return action.get();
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
                                     List<SyncItemResult> results, Set<String> nudgedDomains) {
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
                SyncItemResult written = runInItemSavepoint(() -> write.apply(item));
                results.add(ok(key, written));
                nudgedDomains.add("plugins");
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

    private SyncItemResult pushPlan(Long userId, SyncPushRequest.PlanItem item) {
        String op = normalizeOperation(item.getOperation(), false);
        validateClientId(item.getClientId());
        if ("UPSERT".equals(op)) {
            if (item.getType() != null && item.getType().startsWith("custom:")
                    && Integer.valueOf(1).equals(syncMapper.isDeletedPlanType(userId, item.getType()))) {
                item.setType("其他");
            }
            PlanStatusLogRules.validate(item.getStatusLog(), objectMapper);
            if (item.getRemindAdvanceMin() == null) {
                item.setRemindAdvanceMin(15);
            }
            if (item.getStatus() == null) {
                item.setStatus(1);
            }
            if (item.getId() == null) {
                if (item.getClientId() != null && syncMapper.countCreationTombstone(userId, "PLAN", item.getClientId()) > 0) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
                }
                syncMapper.insertPlan(userId, item);
                if (item.getClientId() != null && syncMapper.countCreationTombstone(userId, "PLAN", item.getClientId()) > 0) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
                }
                SyncItemResult identity = syncMapper.planIdentity(userId, item.getId());
                if (identity != null && identity.getDeletedAt() != null) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "条目已移入回收站或已删除");
                }
                return identity;
            }
            if (item.getBaseVersion() == null) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
            }
            if (syncMapper.updatePlan(userId, item) == 0) {
                SyncPlanView current = syncMapper.findPlanByIdForUpdate(userId, item.getId());
                if (current == null) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
                }
                if (!Objects.equals(item.getBaseVersion(), current.getVersion())) {
                    throw new BusinessException(ErrorCode.VERSION_CONFLICT);
                }
                throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
            }
            return syncMapper.planIdentity(userId, item.getId());
        }

        if ("TRASH".equals(op)) {
            if (item.getId() != null) {
                if (item.getBaseVersion() == null) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
                }
                if (syncMapper.trashPlanWithVersion(userId, item.getId(), item.getBaseVersion()) == 0) {
                    SyncPlanView current = syncMapper.findPlanByIdForUpdate(userId, item.getId());
                    if (current == null) {
                        throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
                    }
                    if (current.getDeletedAt() != null && Objects.equals(current.getVersion(), item.getBaseVersion() + 1)) {
                        return identityOf(current.getId(), current.getVersion(), current.getClientId(), null);
                    }
                    throw new BusinessException(ErrorCode.VERSION_CONFLICT);
                }
                return syncMapper.planIdentity(userId, item.getId());
            }
            // 分支 B: id == null && clientId != null
            if (item.getClientId() == null || item.getClientId().isBlank()) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 id 或 clientId");
            }
            if (syncMapper.countCreationTombstone(userId, "PLAN", item.getClientId()) > 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
            }
            SyncPlanView existing = syncMapper.findPlanByClientIdForUpdate(userId, item.getClientId());
            if (existing != null) {
                if (existing.getDeletedAt() == null) {
                    syncMapper.trashPlanDirect(userId, existing.getId());
                    return syncMapper.planIdentity(userId, existing.getId());
                }
                return identityOf(existing.getId(), existing.getVersion(), existing.getClientId(), null);
            }
            if (item.getType() != null && item.getType().startsWith("custom:")
                    && Integer.valueOf(1).equals(syncMapper.isDeletedPlanType(userId, item.getType()))) {
                item.setType("其他");
            }
            PlanStatusLogRules.validate(item.getStatusLog(), objectMapper);
            if (item.getRemindAdvanceMin() == null) item.setRemindAdvanceMin(15);
            if (item.getStatus() == null) item.setStatus(1);
            syncMapper.insertTrashedPlan(userId, item);
            if (syncMapper.countCreationTombstone(userId, "PLAN", item.getClientId()) > 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
            }
            SyncPlanView winner = syncMapper.findPlanByIdForUpdate(userId, item.getId());
            if (winner == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
            }
            if (winner.getDeletedAt() == null) {
                syncMapper.trashPlanDirect(userId, winner.getId());
                return syncMapper.planIdentity(userId, winner.getId());
            }
            return identityOf(winner.getId(), winner.getVersion(), winner.getClientId(), null);
        }

        if (item.getId() == null || item.getBaseVersion() == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 id 或 baseVersion");
        }
        if ("RESTORE".equals(op)) {
            SyncPlanView current = syncMapper.findPlanByIdForUpdate(userId, item.getId());
            if (current == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
            }
            if (current.getDeletedAt() == null) {
                if (Objects.equals(current.getVersion(), item.getBaseVersion() + 1)) {
                    return identityOf(current.getId(), current.getVersion(), current.getClientId(), null);
                }
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            String resolvedType = current.getType();
            if (resolvedType != null && resolvedType.startsWith("custom:")
                    && Integer.valueOf(1).equals(syncMapper.isDeletedPlanType(userId, resolvedType))) {
                resolvedType = "其他";
            }
            if (syncMapper.restorePlanWithVersion(userId, item.getId(), item.getBaseVersion(), resolvedType) != 1) {
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            return syncMapper.planIdentity(userId, item.getId());
        }

        // PURGE
        SyncPlanView current = syncMapper.findPlanByIdForUpdate(userId, item.getId());
        if (current == null) {
            return identityOf(item.getId(), item.getBaseVersion(), item.getClientId(), null);
        }
        if (current.getDeletedAt() == null || !Objects.equals(item.getBaseVersion(), current.getVersion())) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
        if (current.getClientId() != null && !current.getClientId().isBlank()) {
            syncMapper.insertCreationTombstone(userId, "PLAN", current.getClientId(), current.getId());
        }
        syncMapper.purgeTrashedPlan(userId, current.getId());
        return identityOf(current.getId(), current.getVersion() + 1, current.getClientId(), null);
    }

    private SyncItemResult pushSchedule(Long userId, SyncPushRequest.ScheduleItem item) {
        String op = normalizeOperation(item.getOperation(), false);
        validateClientId(item.getClientId());
        if ("UPSERT".equals(op)) {
            ScheduleUpsertRequest input = toScheduleValidationRequest(item);
            ScheduleRules.validate(input, objectMapper);
            if (item.getStatus() == null) {
                item.setStatus(1);
            }
            if (item.getId() == null) {
                if (item.getClientId() != null && syncMapper.countCreationTombstone(userId, "SCHEDULE", item.getClientId()) > 0) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
                }
                syncMapper.insertSchedule(userId, item);
                if (item.getClientId() != null && syncMapper.countCreationTombstone(userId, "SCHEDULE", item.getClientId()) > 0) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
                }
                SyncItemResult identity = syncMapper.scheduleIdentity(userId, item.getId());
                if (identity != null && identity.getDeletedAt() != null) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "条目已移入回收站或已删除");
                }
                return identity;
            }
            if (item.getBaseVersion() == null) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
            }
            if (syncMapper.updateSchedule(userId, item) == 0) {
                Schedule current = syncMapper.findScheduleByIdForUpdate(userId, item.getId());
                if (current == null) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
                }
                if (!Objects.equals(item.getBaseVersion(), current.getVersion())) {
                    throw new BusinessException(ErrorCode.VERSION_CONFLICT);
                }
                throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
            }
            return syncMapper.scheduleIdentity(userId, item.getId());
        }

        if ("TRASH".equals(op)) {
            if (item.getId() != null) {
                if (item.getBaseVersion() == null) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
                }
                if (syncMapper.trashScheduleWithVersion(userId, item.getId(), item.getBaseVersion()) == 0) {
                    Schedule current = syncMapper.findScheduleByIdForUpdate(userId, item.getId());
                    if (current == null) {
                        throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
                    }
                    if (current.getDeletedAt() != null && Objects.equals(current.getVersion(), item.getBaseVersion() + 1)) {
                        return identityOf(current.getId(), current.getVersion(), current.getClientId(), null);
                    }
                    throw new BusinessException(ErrorCode.VERSION_CONFLICT);
                }
                return syncMapper.scheduleIdentity(userId, item.getId());
            }
            if (item.getClientId() == null || item.getClientId().isBlank()) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 id 或 clientId");
            }
            if (syncMapper.countCreationTombstone(userId, "SCHEDULE", item.getClientId()) > 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
            }
            Schedule existing = syncMapper.findScheduleByClientIdForUpdate(userId, item.getClientId());
            if (existing != null) {
                if (existing.getDeletedAt() == null) {
                    syncMapper.trashScheduleDirect(userId, existing.getId());
                    return syncMapper.scheduleIdentity(userId, existing.getId());
                }
                return identityOf(existing.getId(), existing.getVersion(), existing.getClientId(), null);
            }
            ScheduleRules.validate(toScheduleValidationRequest(item), objectMapper);
            if (item.getStatus() == null) item.setStatus(1);
            syncMapper.insertTrashedSchedule(userId, item);
            if (syncMapper.countCreationTombstone(userId, "SCHEDULE", item.getClientId()) > 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
            }
            Schedule winner = syncMapper.findScheduleByIdForUpdate(userId, item.getId());
            if (winner == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
            }
            if (winner.getDeletedAt() == null) {
                syncMapper.trashScheduleDirect(userId, winner.getId());
                return syncMapper.scheduleIdentity(userId, winner.getId());
            }
            return identityOf(winner.getId(), winner.getVersion(), winner.getClientId(), null);
        }

        if (item.getId() == null || item.getBaseVersion() == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 id 或 baseVersion");
        }
        if ("RESTORE".equals(op)) {
            Schedule current = syncMapper.findScheduleByIdForUpdate(userId, item.getId());
            if (current == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日程不存在");
            }
            if (current.getDeletedAt() == null) {
                if (Objects.equals(current.getVersion(), item.getBaseVersion() + 1)) {
                    return identityOf(current.getId(), current.getVersion(), current.getClientId(), null);
                }
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            if (syncMapper.restoreScheduleWithVersion(userId, item.getId(), item.getBaseVersion()) != 1) {
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            return syncMapper.scheduleIdentity(userId, item.getId());
        }

        // PURGE
        Schedule current = syncMapper.findScheduleByIdForUpdate(userId, item.getId());
        if (current == null) {
            return identityOf(item.getId(), item.getBaseVersion(), item.getClientId(), null);
        }
        if (current.getDeletedAt() == null || !Objects.equals(item.getBaseVersion(), current.getVersion())) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
        if (current.getClientId() != null && !current.getClientId().isBlank()) {
            syncMapper.insertCreationTombstone(userId, "SCHEDULE", current.getClientId(), current.getId());
        }
        syncMapper.purgeTrashedSchedule(userId, current.getId());
        return identityOf(current.getId(), current.getVersion() + 1, current.getClientId(), null);
    }

    private SyncItemResult pushJournal(Long userId, SyncPushRequest.JournalItem item) {
        JournalRules.validateClientId(item.getClientId());
        if (item.getStatus() != null && item.getStatus() != 0 && item.getStatus() != 1) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "日常记录状态无效");
        }
        String op = normalizeOperation(item.getOperation(), Integer.valueOf(0).equals(item.getStatus()));

        if ("UPSERT".equals(op)) {
            if (item.getEntryDate() == null) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "记录日期不能为空");
            }
            item.setMood(JournalRules.normalizeMood(item.getMood()));
            List<String> normalizedTags = JournalRules.normalizeTags(item.getTags());
            item.setTags(normalizedTags);
            String tagsJson = JournalRules.serializeTags(normalizedTags, objectMapper);
            item.setContent(JournalRules.normalizeContent(item.getContent()));
            item.setStatus(1);
            if (item.getId() == null) {
                if (item.getClientId() != null && syncMapper.countCreationTombstone(userId, "JOURNAL", item.getClientId()) > 0) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
                }
                syncMapper.insertJournal(userId, item, tagsJson);
                if (item.getClientId() != null && syncMapper.countCreationTombstone(userId, "JOURNAL", item.getClientId()) > 0) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
                }
                SyncItemResult identity = syncMapper.journalIdentity(userId, item.getId());
                if (identity != null && (identity.getDeletedAt() != null || Integer.valueOf(0).equals(identity.getStatus()))) {
                    throw new BusinessException(ErrorCode.NOT_FOUND, "条目已移入回收站或已删除");
                }
                return identity;
            }
            if (item.getBaseVersion() == null) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
            }
            if (syncMapper.updateJournal(userId, item, tagsJson) == 0) {
                if (syncMapper.countOwnedJournal(item.getId(), userId) == 0) {
                    JournalEntry current = syncMapper.findJournalByIdForUpdate(userId, item.getId());
                    if (current != null && !Objects.equals(item.getBaseVersion(), current.getVersion())) {
                        throw new BusinessException(ErrorCode.VERSION_CONFLICT);
                    }
                    throw new BusinessException(ErrorCode.NOT_FOUND, "日常记录不存在");
                }
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            return syncMapper.journalIdentity(userId, item.getId());
        }

        if ("TRASH".equals(op)) {
            if (item.getId() != null) {
                if (item.getBaseVersion() == null) {
                    throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 baseVersion");
                }
                item.setStatus(0);
                String tagsJson = item.getTags() == null ? null
                        : JournalRules.serializeTags(JournalRules.normalizeTags(item.getTags()), objectMapper);
                if (item.getMood() != null) item.setMood(JournalRules.normalizeMood(item.getMood()));
                if (item.getContent() != null) item.setContent(JournalRules.normalizeContent(item.getContent()));
                if (syncMapper.updateJournal(userId, item, tagsJson) == 0) {
                    JournalEntry current = syncMapper.findJournalByIdForUpdate(userId, item.getId());
                    if (current == null || (Integer.valueOf(0).equals(current.getStatus()) && current.getDeletedAt() == null)) {
                        throw new BusinessException(ErrorCode.NOT_FOUND, "日常记录不存在");
                    }
                    if (current.getDeletedAt() != null && Objects.equals(current.getVersion(), item.getBaseVersion() + 1)) {
                        return identityOf(current.getId(), current.getVersion(), current.getClientId(), 0);
                    }
                    throw new BusinessException(ErrorCode.VERSION_CONFLICT);
                }
                return syncMapper.journalIdentity(userId, item.getId());
            }
            // 分支 B: id == null && clientId != null
            if (item.getClientId() == null || item.getClientId().isBlank()) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 id 或 clientId");
            }
            if (syncMapper.countCreationTombstone(userId, "JOURNAL", item.getClientId()) > 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
            }
            JournalEntry existing = syncMapper.findJournalByClientIdForUpdate(userId, item.getClientId());
            if (existing != null) {
                if (Integer.valueOf(1).equals(existing.getStatus()) && existing.getDeletedAt() == null) {
                    syncMapper.trashJournalDirect(userId, existing.getId());
                    return syncMapper.journalIdentity(userId, existing.getId());
                }
                if (existing.getDeletedAt() != null) {
                    return identityOf(existing.getId(), existing.getVersion(), existing.getClientId(), 0);
                }
                throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
            }
            if (item.getEntryDate() == null) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "记录日期不能为空");
            }
            item.setMood(JournalRules.normalizeMood(item.getMood()));
            List<String> normalizedTags = JournalRules.normalizeTags(item.getTags());
            String tagsJson = JournalRules.serializeTags(normalizedTags, objectMapper);
            item.setContent(JournalRules.normalizeContent(item.getContent()));
            syncMapper.insertTrashedJournal(userId, item, tagsJson);
            if (syncMapper.countCreationTombstone(userId, "JOURNAL", item.getClientId()) > 0) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
            }
            JournalEntry winner = syncMapper.findJournalByIdForUpdate(userId, item.getId());
            if (winner == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日常记录不存在");
            }
            if (Integer.valueOf(1).equals(winner.getStatus()) && winner.getDeletedAt() == null) {
                syncMapper.trashJournalDirect(userId, winner.getId());
                return syncMapper.journalIdentity(userId, winner.getId());
            }
            if (winner.getDeletedAt() != null) {
                return identityOf(winner.getId(), winner.getVersion(), winner.getClientId(), 0);
            }
            throw new BusinessException(ErrorCode.NOT_FOUND, "该条目已彻底删除");
        }

        if (item.getId() == null || item.getBaseVersion() == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "缺少 id 或 baseVersion");
        }
        if ("RESTORE".equals(op)) {
            JournalEntry current = syncMapper.findJournalByIdForUpdate(userId, item.getId());
            if (current == null || (Integer.valueOf(0).equals(current.getStatus()) && current.getDeletedAt() == null)) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "日常记录不存在");
            }
            if (current.getDeletedAt() == null && Integer.valueOf(1).equals(current.getStatus())) {
                if (Objects.equals(current.getVersion(), item.getBaseVersion() + 1)) {
                    return identityOf(current.getId(), current.getVersion(), current.getClientId(), 1);
                }
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            if (syncMapper.restoreJournalWithVersion(userId, item.getId(), item.getBaseVersion()) != 1) {
                throw new BusinessException(ErrorCode.VERSION_CONFLICT);
            }
            return syncMapper.journalIdentity(userId, item.getId());
        }

        // PURGE
        JournalEntry current = syncMapper.findJournalByIdForUpdate(userId, item.getId());
        if (current == null || (Integer.valueOf(0).equals(current.getStatus()) && current.getDeletedAt() == null)) {
            return identityOf(item.getId(), current == null ? item.getBaseVersion() : current.getVersion(), item.getClientId(), 0);
        }
        if (current.getDeletedAt() == null || !Objects.equals(item.getBaseVersion(), current.getVersion())) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
        if (current.getClientId() != null && !current.getClientId().isBlank()) {
            syncMapper.insertCreationTombstone(userId, "JOURNAL", current.getClientId(), current.getId());
        }
        syncMapper.purgeTrashedJournal(userId, current.getId());
        return identityOf(current.getId(), current.getVersion() + 1, current.getClientId(), 0);
    }

    private void pushStrategy(Long userId, SyncPushRequest.StrategyItem item) {
        if (syncMapper.countOwnedPlan(item.getPlanId(), userId) == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "计划不存在");
        }
        if (syncMapper.countStrategy(item.getPlanId()) == 0) {
            if (item.getAutoDnd() == null) item.setAutoDnd(false);
            if (item.getNotifySilence() == null) item.setNotifySilence(false);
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

    private static String normalizeOperation(String rawOperation, boolean defaultTrashForJournal) {
        if (rawOperation == null) {
            return defaultTrashForJournal ? "TRASH" : "UPSERT";
        }
        if (!VALID_OPERATIONS.contains(rawOperation)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "不支持的同步操作: " + rawOperation);
        }
        return rawOperation;
    }

    private static ScheduleUpsertRequest toScheduleValidationRequest(SyncPushRequest.ScheduleItem item) {
        ScheduleUpsertRequest input = new ScheduleUpsertRequest();
        input.setStartDate(item.getStartDate());
        input.setEndDate(item.getEndDate());
        input.setStartTime(item.getStartTime());
        input.setEndTime(item.getEndTime());
        input.setAllDay(item.getAllDay());
        input.setLocationLat(item.getLocationLat());
        input.setLocationLon(item.getLocationLon());
        input.setRepeatRule(item.getRepeatRule());
        return input;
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
        view.setDeletedAt(e.getDeletedAt());
        view.setCreatedAt(e.getCreatedAt());
        view.setUpdatedAt(e.getUpdatedAt());
        return view;
    }

    private static SyncItemResult identityOf(Long id, Long version, String clientId, Integer status) {
        return SyncItemResult.builder()
                .id(id)
                .version(version)
                .clientId(clientId)
                .status(status)
                .build();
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

    private void validateClientId(String clientId) {
        if (clientId != null && (clientId.isBlank() || clientId.length() > 64)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "clientId 长度须为 1 至 64");
        }
    }

    private static SyncItemResult ok(String key, SyncItemResult id) {
        if (id == null) {
            return SyncItemResult.builder().key(key).ok(true).code(0).message("ok").build();
        }
        return SyncItemResult.builder()
                .key(key).ok(true).code(0).message("ok")
                .id(id.getId()).version(id.getVersion()).clientId(id.getClientId()).status(id.getStatus())
                .build();
    }

    private static SyncItemResult fail(String key, BusinessException e, String clientId) {
        return SyncItemResult.builder()
                .key(key).ok(false).code(e.getCode()).message(e.getMessage()).clientId(clientId)
                .build();
    }

    private static void runAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }
}
