import { useEffect, useRef, useState } from 'preact/hooks';
import { DeleteDialog } from '../components/Dialog';
import type { ApiClient } from '../api/client';
import { ApiError, StaleSessionError } from '../api/client';
import { ConflictModal, type ConflictFieldRow } from '../components/ConflictModal';
import type { PlanItem, StrategyItem } from '../types';
import { triggerTextDownload } from '../utils/export';
import { PluginSlot } from '../plugins/PluginSlot';
import {
  formatRepeatRule,
  formatTimeShort,
  mergePlanTypes,
  resolvePlanTypeMeta,
  todayIsoDate,
  type PlanTypeOption,
} from '../utils/format';
import {
  buildPlanUpsertPayload,
  buildStrategyUpsertPayload,
  emptyPlanForm,
  planFormFromItem,
  withPlanField,
  type PlanFormState,
  type PlanRepeatMode,
} from '../utils/payloads';

export interface PlansPageProps {
  revision?: number;
  api: ApiClient;
  onNotify: (text: string, tone?: 'ok' | 'warn' | 'error') => void;
  draft?: { title: string } | null;
  onDraftOpened?: () => void;
}

const WEEKDAY_LABELS = [
  { value: 1, label: '一' },
  { value: 2, label: '二' },
  { value: 3, label: '三' },
  { value: 4, label: '四' },
  { value: 5, label: '五' },
  { value: 6, label: '六' },
  { value: 7, label: '日' },
];

export function PlansPage({ revision = 0, api, onNotify, draft, onDraftOpened }: PlansPageProps) {
  const [plans, setPlans] = useState<PlanItem[]>([]);
  const [planTypes, setPlanTypes] = useState<PlanTypeOption[]>(mergePlanTypes());
  const [filterScope, setFilterScope] = useState<'all' | 'active' | 'paused'>('all');
  const [keyword, setKeyword] = useState('');
  const [loading, setLoading] = useState(true);
  const [errorText, setErrorText] = useState<string | null>(null);

  const [editing, setEditing] = useState<PlanFormState | null>(null);
  const [pendingDelete, setPendingDelete] = useState<{ plan: PlanItem; linkedScheduleTitles: string[] } | null>(null);
  const deletePreviewSequence = useRef(0);
  const [saving, setSaving] = useState(false);

  // 1409 乐观锁冲突状态
  const [conflictServer, setConflictServer] = useState<PlanItem | null>(null);

  // 执行策略弹窗（Astra B6 / R3：严格绑定 planId + requestSeq，防止跨计划乱序回填）
  const [strategyPlan, setStrategyPlan] = useState<PlanItem | null>(null);
  const [strategyData, setStrategyData] = useState<StrategyItem | null>(null);
  const [autoDnd, setAutoDnd] = useState(false);
  const [notifySilence, setNotifySilence] = useState(false);
  const [strategyLoading, setStrategyLoading] = useState(false);
  const [strategySaving, setStrategySaving] = useState(false);
  const [strategyConflict, setStrategyConflict] = useState<StrategyItem | null>(null);
  const strategyReqSeq = useRef(0);
  const activeStrategyPlanId = useRef<number | null>(null);

  const loadSequence = useRef(0);

  async function loadPlans(silent = false) {
    const sequence = ++loadSequence.current;
    const gen = api.getSessionGeneration();
    const current = () => sequence === loadSequence.current && api.isGenerationCurrent(gen);
    if (!silent) {
      setLoading(true);
      setErrorText(null);
    }
    try {
      const [list, syncMeta] = await Promise.all([
        api.listPlans(),
        api.pullSyncMetadata(silent).catch(() => null),
      ]);
      if (!current()) return;
      setPlans(list);
      if (syncMeta?.planTypes) {
        setPlanTypes(mergePlanTypes(syncMeta.planTypes));
      }
    } catch (err) {
      if (!current() || silent || err instanceof StaleSessionError) return;
      if (err instanceof ApiError && !err.isUnauthorized) {
        setErrorText(err.message);
      }
    } finally {
      if (current()) {
        setLoading(false);
      }
    }
  }

  const lastRevision = useRef(revision);
  useEffect(() => {
    if (lastRevision.current === revision) return;
    lastRevision.current = revision;
    void loadPlans(true);
  }, [revision]);

  useEffect(() => {
    void loadPlans();
    return () => {
      deletePreviewSequence.current += 1;
      strategyReqSeq.current += 1;
      activeStrategyPlanId.current = null;
    };
  }, []);

  useEffect(() => {
    if (!draft) return;
    closeStrategyModal();
    setConflictServer(null);
    setEditing(withPlanField(emptyPlanForm(), 'name', draft.title, 'name'));
    onDraftOpened?.();
  }, [draft, onDraftOpened]);

  async function handleSavePlan(evt?: Event, mergeServerSnapshot?: PlanItem) {
    evt?.preventDefault();
    if (!editing) return;
    if (!editing.name.trim()) {
      onNotify('请填写计划名称', 'warn');
      return;
    }
    const gen = api.getSessionGeneration();
    setSaving(true);
    try {
      const payload = buildPlanUpsertPayload(editing, mergeServerSnapshot ?? null);
      if (!payload.startTime || !payload.endTime || payload.startTime === payload.endTime) {
        onNotify('请填写起止时间，开始与结束时间须不同。', 'warn');
        return;
      }
      if (editing.id === null) {
        await api.createPlan(payload);
        if (!api.isGenerationCurrent(gen)) return;
        onNotify('已创建新计划');
      } else {
        const baseVersion = mergeServerSnapshot?.version ?? editing.version ?? 0;
        await api.updatePlan(editing.id, baseVersion, payload);
        if (!api.isGenerationCurrent(gen)) return;
        onNotify('计划已更新');
      }
      setEditing(null);
      setConflictServer(null);
      await loadPlans();
    } catch (err) {
      if (err instanceof StaleSessionError) return;
      if (err instanceof ApiError && err.isConflict && editing.id !== null) {
        try {
          const latestList = await api.listPlans();
          if (!api.isGenerationCurrent(gen)) return;
          setPlans(latestList);
          const latest = latestList.find((p) => p.id === editing.id) ?? null;
          setConflictServer(latest);
          if (!latest) {
            onNotify('该计划已在其他设备被删除', 'warn');
            setEditing(null);
          }
        } catch (reloadErr) {
          if (reloadErr instanceof StaleSessionError) return;
          onNotify('内容已在其他设备上更新，请刷新后重试', 'warn');
        }
      } else if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
      }
    } finally {
      if (api.isGenerationCurrent(gen)) {
        setSaving(false);
      }
    }
  }

  async function handleTogglePause(plan: PlanItem) {
    const gen = api.getSessionGeneration();
    try {
      const updated = await api.pausePlan(plan.id, todayIsoDate());
      if (!api.isGenerationCurrent(gen)) return;
      setPlans((prev) => prev.map((p) => (p.id === updated.id ? updated : p)));
      onNotify(updated.status === 1 ? `已恢复「${updated.name}」` : `已暂停「${updated.name}」`);
    } catch (err) {
      if (err instanceof StaleSessionError) return;
      if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
      }
    }
  }

  async function previewDeletePlan(plan: PlanItem) {
    const sequence = ++deletePreviewSequence.current;
    const gen = api.getSessionGeneration();
    let linkedScheduleTitles: string[] = [];
    try {
      const schedules = await api.listSchedules();
      linkedScheduleTitles = schedules
        .filter((schedule) => !schedule.deletedAt && schedule.linkedPlanId === plan.id)
        .map((schedule) => schedule.title);
    } catch (err) {
      if (err instanceof StaleSessionError) return;
      // Older backends and failed lookups still allow plan deletion.
    }
    if (sequence !== deletePreviewSequence.current || !api.isGenerationCurrent(gen)) return;
    setPendingDelete({ plan, linkedScheduleTitles });
  }

  async function handleDeletePlan(plan: PlanItem) {
    const gen = api.getSessionGeneration();
    try {
      await api.deletePlan(plan.id, plan.version);
      if (!api.isGenerationCurrent(gen)) return;
      loadSequence.current += 1;
      setLoading(false);
      setPlans((prev) => prev.filter((p) => p.id !== plan.id));
      onNotify(`已将「${plan.name}」移入回收站`);
    } catch (err) {
      if (err instanceof StaleSessionError) return;
      if (err instanceof ApiError && err.isConflict) {
        onNotify('计划已在其他设备上更新，已刷新列表', 'warn');
        await loadPlans();
      } else if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
      }
    }
  }

  async function handleExportIcs() {
    const gen = api.getSessionGeneration();
    try {
      const ics = await api.exportPlansIcs();
      if (!api.isGenerationCurrent(gen)) return;
      triggerTextDownload(`oriva-plans-${todayIsoDate()}.ics`, ics, 'text/calendar;charset=utf-8');
      onNotify('已导出计划日历（.ics）');
    } catch (err) {
      if (err instanceof StaleSessionError) return;
      if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
      }
    }
  }

  function isStrategyRequestCurrent(gen: number, reqSeq: number, planId: number): boolean {
    return (
      api.isGenerationCurrent(gen) &&
      strategyReqSeq.current === reqSeq &&
      activeStrategyPlanId.current === planId
    );
  }

  function closeStrategyModal() {
    strategyReqSeq.current += 1;
    activeStrategyPlanId.current = null;
    setStrategyPlan(null);
    setStrategyData(null);
    setStrategyConflict(null);
    setStrategyLoading(false);
    setStrategySaving(false);
  }

  async function openStrategyModal(plan: PlanItem) {
    const gen = api.getSessionGeneration();
    const reqSeq = (strategyReqSeq.current += 1);
    activeStrategyPlanId.current = plan.id;
    setStrategyPlan(plan);
    setStrategyData(null);
    setStrategyConflict(null);
    setAutoDnd(false);
    setNotifySilence(false);
    setStrategyLoading(true);
    setStrategySaving(false);
    try {
      const st = await api.getPlanStrategy(plan.id);
      if (!isStrategyRequestCurrent(gen, reqSeq, plan.id)) return;
      if (st.planId !== plan.id) return;
      setStrategyData(st);
      setAutoDnd(Boolean(st.autoDnd));
      setNotifySilence(Boolean(st.notifySilence));
    } catch (err) {
      if (err instanceof StaleSessionError) return;
      if (!isStrategyRequestCurrent(gen, reqSeq, plan.id)) return;
      if (err instanceof ApiError && err.isNotFound) {
        setStrategyData(null);
        setAutoDnd(false);
        setNotifySilence(false);
      } else if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
        closeStrategyModal();
      }
    } finally {
      if (isStrategyRequestCurrent(gen, reqSeq, plan.id)) {
        setStrategyLoading(false);
      }
    }
  }

  /**
   * 保存策略（Astra B6 / R3）：
   * - 1409 冲突重试时强制传入 strategyConflict 最新快照，从同一快照取 version 与黑白名单；
   * - 任何 PUT 前均强制断言 baseSnapshot.planId === targetPlan.id，且全部异步分支校验
   *   { sessionGeneration, requestSeq, activeStrategyPlanId }，防止跨计划乱序污染。
   */
  async function saveStrategy(latestSnapshotOverride?: StrategyItem) {
    const targetPlan = strategyPlan;
    if (!targetPlan || strategyLoading) return;
    const baseSnapshot = latestSnapshotOverride ?? strategyData;
    if (baseSnapshot && baseSnapshot.planId !== targetPlan.id) {
      onNotify('策略快照与当前计划不匹配，请重新打开策略弹窗', 'error');
      return;
    }
    const gen = api.getSessionGeneration();
    const reqSeq = (strategyReqSeq.current += 1);
    activeStrategyPlanId.current = targetPlan.id;
    const { payload, baseVersion } = buildStrategyUpsertPayload(baseSnapshot, {
      autoDnd,
      notifySilence,
    });
    setStrategySaving(true);
    try {
      await api.upsertPlanStrategy(targetPlan.id, payload, baseVersion);
      if (!isStrategyRequestCurrent(gen, reqSeq, targetPlan.id)) return;
      closeStrategyModal();
      onNotify(`已更新「${targetPlan.name}」执行策略`);
    } catch (err) {
      if (err instanceof StaleSessionError) return;
      if (!isStrategyRequestCurrent(gen, reqSeq, targetPlan.id)) return;
      if (err instanceof ApiError && err.isConflict) {
        try {
          const latest = await api.getPlanStrategy(targetPlan.id);
          if (!isStrategyRequestCurrent(gen, reqSeq, targetPlan.id)) return;
          if (latest.planId !== targetPlan.id) return;
          setStrategyConflict(latest);
        } catch (reloadErr) {
          if (reloadErr instanceof StaleSessionError) return;
          if (!isStrategyRequestCurrent(gen, reqSeq, targetPlan.id)) return;
          onNotify('设置已在其他设备上更新，请重新打开', 'warn');
        }
      } else if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
      }
    } finally {
      if (isStrategyRequestCurrent(gen, reqSeq, targetPlan.id)) {
        setStrategySaving(false);
      }
    }
  }

  const filtered = plans.filter((p) => {
    if (filterScope === 'active' && p.status !== 1) return false;
    if (filterScope === 'paused' && p.status !== 0) return false;
    if (keyword.trim()) {
      const q = keyword.trim().toLowerCase();
      return p.name.toLowerCase().includes(q) || resolvePlanTypeMeta(p.type, planTypes).label.toLowerCase().includes(q);
    }
    return true;
  });

  const conflictRows: ConflictFieldRow[] =
    editing && conflictServer
      ? [
          { label: '计划名称', draftValue: editing.name, serverValue: conflictServer.name },
          {
            label: '时段',
            draftValue: `${editing.startTime}–${editing.endTime}`,
            serverValue: `${formatTimeShort(conflictServer.startTime)}–${formatTimeShort(conflictServer.endTime)}`,
          },
          { label: '类型', draftValue: resolvePlanTypeMeta(editing.type, planTypes).label,
            serverValue: resolvePlanTypeMeta(conflictServer.type, planTypes).label },
          {
            label: '重复规则',
            draftValue: editing.dirtyFields.has('repeatRule')
              ? formatRepeatRule(buildPlanUpsertPayload(editing).repeatRule)
              : '（未修改，将保留最新内容）',
            serverValue: formatRepeatRule(conflictServer.repeatRule),
          },
        ]
      : [];

  return (
    <div class="stack-lg">
      <header class="page-header">
        <div>
          <p class="eyebrow">时间秩序</p>
          <h1 class="page-title">计划</h1>
          <p class="page-subtitle">
            安排每日专注时段与免打扰策略，支持暂停恢复与日历导出。
          </p>
        </div>
        <div class="header-actions">
          <button type="button" class="btn" onClick={() => void handleExportIcs()}>
            导出 ICS
          </button>
          <button
            type="button"
            class="btn btn-vermilion"
            onClick={() => setEditing(emptyPlanForm())}
          >
            + 新建计划
          </button>
        </div>
      </header>

      {errorText && (
        <div class="notice notice-crimson" role="alert">
          <span>{errorText}</span>
        </div>
      )}

      <div class="plans-toolbar">
        <div class="segmented" role="tablist" aria-label="计划筛选">
          <button
            type="button"
            role="tab"
            aria-selected={filterScope === 'all'}
            class={`segmented-btn${filterScope === 'all' ? ' is-active' : ''}`}
            onClick={() => setFilterScope('all')}
          >
            全部（{plans.length}）
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={filterScope === 'active'}
            class={`segmented-btn${filterScope === 'active' ? ' is-active' : ''}`}
            onClick={() => setFilterScope('active')}
          >
            启用中（{plans.filter((p) => p.status === 1).length}）
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={filterScope === 'paused'}
            class={`segmented-btn${filterScope === 'paused' ? ' is-active' : ''}`}
            onClick={() => setFilterScope('paused')}
          >
            已暂停（{plans.filter((p) => p.status === 0).length}）
          </button>
        </div>

        <input
          type="search"
          class="input plans-search"
          aria-label="搜索计划"
          placeholder="按名称或类型筛选…"
          value={keyword}
          onInput={(evt) => setKeyword((evt.currentTarget as HTMLInputElement).value)}
        />
      </div>

      {loading ? (
        <div class="paper-card muted">正在加载计划列表…</div>
      ) : filtered.length === 0 ? (
        <div class="paper-card empty-state">
          <p>{plans.length ? '没有匹配的计划。' : '还没有计划。'}</p>
          {plans.length === 0 && <button type="button" class="btn btn-sm"
            onClick={() => setEditing(emptyPlanForm())}>新建第一项计划</button>}
        </div>
      ) : (
        <div class="ledger-list">
          {filtered.map((plan) => {
            const meta = resolvePlanTypeMeta(plan.type, planTypes);
            const isPaused = plan.status === 0;
            return (
              <article key={plan.id} class={`ledger-item${isPaused ? ' is-paused' : ''}`}>
                <div class={`ledger-time ${meta.hueClass}`}>
                  {formatTimeShort(plan.startTime)} – {formatTimeShort(plan.endTime)}
                </div>
                <div class="ledger-body">
                  <div class="row-wrap">
                    <h2 class="ledger-title">{plan.name}</h2>
                    <span class={`hue-pill ${meta.hueClass}`}>{meta.label}</span>
                    {isPaused && <span class="tag tag-stone">已暂停</span>}
                  </div>
                  <div class="ledger-meta">
                    {formatRepeatRule(plan.repeatRule)} ·{' '}
                    {plan.remindAdvanceMin !== null && plan.remindAdvanceMin !== undefined
                      ? `提前 ${plan.remindAdvanceMin} 分钟提醒`
                      : '未设提前提醒'}{' '}
                  </div>
                </div>
                <div class="row-wrap">
                  <button
                    type="button"
                    class="btn btn-sm"
                    onClick={() => void openStrategyModal(plan)}
                  >
                    策略
                  </button>
                  <button
                    type="button"
                    class="btn btn-sm"
                    onClick={() => void handleTogglePause(plan)}
                  >
                    {isPaused ? '恢复' : '暂停'}
                  </button>
                  <button
                    type="button"
                    class="btn btn-sm"
                    onClick={() => setEditing(planFormFromItem(plan))}
                  >
                    编辑
                  </button>
                  <button
                    type="button"
                    class="btn btn-sm btn-danger"
                    onClick={() => void previewDeletePlan(plan)}
                  >
                    删除
                  </button>
                </div>
              </article>
            );
          })}
        </div>
      )}

      {editing && (
        <div class="modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="plan-form-title">
          <div class="modal-panel stack-md">
            <div class="row-between">
              <h2 id="plan-form-title" class="section-title">
                {editing.id === null ? '新建计划' : '编辑计划'}
              </h2>
              <button type="button" class="btn btn-sm btn-ghost" onClick={() => setEditing(null)}>
                关闭
              </button>
            </div>

            <form class="stack-md" onSubmit={(evt) => void handleSavePlan(evt)}>
              <label class="field">
                <span class="field-label">计划名称 *</span>
                <input
                  type="text"
                  class="input"
                  name="planName"
                  required
                  maxLength={100}
                  value={editing.name}
                  onInput={(evt) =>
                    setEditing(
                      withPlanField(
                        editing,
                        'name',
                        (evt.currentTarget as HTMLInputElement).value,
                        'name',
                      ),
                    )
                  }
                />
              </label>

              <div class="field">
                <span class="field-label">计划类型</span>
                <div class="row-wrap">
                  {planTypes.map((opt) => (
                    <button
                      key={opt.key}
                      type="button"
                      class={`hue-chip-btn ${opt.hueClass}${editing.type === opt.key ? ' is-selected' : ''}`}
                      onClick={() => setEditing(withPlanField(editing, 'type', opt.key, 'type'))}
                    >
                      {opt.label}
                    </button>
                  ))}
                </div>
              </div>

              <div class="grid-2">
                <label class="field">
                  <span class="field-label">开始时间 *</span>
                  <input
                    type="time"
                    class="input"
                    name="startTime"
                    required
                    value={editing.startTime}
                    onInput={(evt) =>
                      setEditing(
                        withPlanField(
                          editing,
                          'startTime',
                          (evt.currentTarget as HTMLInputElement).value,
                          'startTime',
                        ),
                      )
                    }
                  />
                </label>
                <label class="field">
                  <span class="field-label">结束时间 *</span>
                  <input
                    type="time"
                    class="input"
                    name="endTime"
                    required
                    value={editing.endTime}
                    onInput={(evt) =>
                      setEditing(
                        withPlanField(
                          editing,
                          'endTime',
                          (evt.currentTarget as HTMLInputElement).value,
                          'endTime',
                        ),
                      )
                    }
                  />
                </label>
              </div>

              <div class="grid-2">
                <label class="field">
                  <span class="field-label">重复规则</span>
                  <select
                    class="select"
                    value={editing.repeatType}
                    onChange={(evt) =>
                      setEditing(
                        withPlanField(
                          editing,
                          'repeatType',
                          (evt.currentTarget as HTMLSelectElement).value as PlanRepeatMode,
                          'repeatRule',
                        ),
                      )
                    }
                  >
                    {editing.hasCustomOriginalRepeat && editing.originalRepeatRule && (
                      <option value="preserve-custom">
                        保留原有规则（{formatRepeatRule(editing.originalRepeatRule)}）
                      </option>
                    )}
                    <option value="daily">每天</option>
                    <option value="weekly">按星期</option>
                    <option value="once">单次</option>
                  </select>
                </label>
                <label class="field">
                  <span class="field-label">提前提醒（分钟，可留空）</span>
                  <input
                    type="number"
                    class="input"
                    min={0}
                    max={1440}
                    value={editing.remindAdvanceMin}
                    onInput={(evt) =>
                      setEditing(
                        withPlanField(
                          editing,
                          'remindAdvanceMin',
                          (evt.currentTarget as HTMLInputElement).value,
                          'remindAdvanceMin',
                        ),
                      )
                    }
                  />
                </label>
              </div>

              {editing.repeatType === 'weekly' && (
                <div class="field">
                  <span class="field-label">选择星期</span>
                  <div class="row-wrap">
                    {WEEKDAY_LABELS.map((day) => {
                      const active = editing.weekdays.includes(day.value);
                      return (
                        <button
                          key={day.value}
                          type="button"
                          class={`btn btn-sm${active ? ' btn-primary' : ''}`}
                          onClick={() => {
                            const next = active
                              ? editing.weekdays.filter((w) => w !== day.value)
                              : [...editing.weekdays, day.value];
                            setEditing(
                              withPlanField(
                                editing,
                                'weekdays',
                                next.length ? next : [day.value],
                                'repeatRule',
                              ),
                            );
                          }}
                        >
                          周{day.label}
                        </button>
                      );
                    })}
                  </div>
                </div>
              )}

              <PluginSlot slot="plan.edit.configuration" planId={editing.id ?? undefined} />
              <div class="row-wrap">
                <button type="submit" class="btn btn-primary" disabled={saving}>
                  {saving ? '保存中…' : '保存计划'}
                </button>
                <button
                  type="button"
                  class="btn btn-ghost"
                  disabled={saving}
                  onClick={() => setEditing(null)}
                >
                  取消
                </button>
              </div>
            </form>
          </div>
        </div>
      )}

      {editing && conflictServer && (
        <ConflictModal
          title={`「${conflictServer.name}」已在其他设备修改`}
          description="这项计划已在其他设备上更新。继续保存草稿时，只更新你在这里改动的内容。"
          rows={conflictRows}
          busy={saving}
          onReloadServer={() => {
            setEditing(planFormFromItem(conflictServer));
            setConflictServer(null);
            onNotify('已载入最新计划');
          }}
          onOverwriteWithLatest={() => {
            void handleSavePlan(undefined, conflictServer);
          }}
          onCancel={() => setConflictServer(null)}
        />
      )}

      {strategyPlan && (
        <div class="modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="strategy-title">
          <div class="modal-panel stack-md">
            <div class="row-between">
              <h2 id="strategy-title" class="section-title">
                执行策略 · {strategyPlan.name}
              </h2>
              <button
                type="button"
                class="btn btn-sm btn-ghost"
                onClick={() => closeStrategyModal()}
              >
                关闭
              </button>
            </div>

            <PluginSlot slot="plan.detail.protection" planId={strategyPlan.id} />

            {strategyLoading ? (
              <p class="muted">正在读取策略…</p>
            ) : (
              <div class="stack-md">
                <label class="checkbox-row">
                  <input
                    type="checkbox"
                    checked={autoDnd}
                    onChange={(evt) => setAutoDnd((evt.currentTarget as HTMLInputElement).checked)}
                  />
                  <span>执行期间自动开启免打扰</span>
                </label>

                <label class="checkbox-row">
                  <input
                    type="checkbox"
                    checked={notifySilence}
                    onChange={(evt) =>
                      setNotifySilence((evt.currentTarget as HTMLInputElement).checked)
                    }
                  />
                  <span>执行期间静默非必要通知</span>
                </label>

                <div class="paper-card-sunk stack-sm">
                  <div class="eyebrow">移动端应用名单（只读保留）</div>
                  <div class="muted">
                    黑名单应用：{(strategyConflict ?? strategyData)?.blacklistApps?.length ?? 0} 项 ·
                    白名单应用：{(strategyConflict ?? strategyData)?.whitelistApps?.length ?? 0} 项
                  </div>
                  <div class="faint">
                    这里只修改这两个开关。需要管理允许或限制的应用，请打开手机版知序。
                  </div>
                </div>

                {strategyConflict && (
                  <div class="notice notice-brass">
                    <div class="stack-sm">
                      <strong>策略已在其他设备上更新</strong>
                      <span>
                        其他设备的设置（免打扰：
                        {strategyConflict.autoDnd ? '开' : '关'}，通知静默：
                        {strategyConflict.notifySilence ? '开' : '关'}，黑名单：
                        {strategyConflict.blacklistApps?.length ?? 0} 项，白名单：
                        {strategyConflict.whitelistApps?.length ?? 0} 项）。
                      </span>
                      <div class="row-wrap">
                        <button
                          type="button"
                          class="btn btn-sm btn-primary"
                          onClick={() => {
                            setStrategyData(strategyConflict);
                            setAutoDnd(Boolean(strategyConflict.autoDnd));
                            setNotifySilence(Boolean(strategyConflict.notifySilence));
                            setStrategyConflict(null);
                          }}
                        >
                          加载最新策略
                        </button>
                        <button
                          type="button"
                          class="btn btn-sm btn-vermilion"
                          onClick={() => void saveStrategy(strategyConflict)}
                        >
                          保留最新名单并保存开关
                        </button>
                      </div>
                    </div>
                  </div>
                )}

                <div class="row-wrap">
                  <button
                    type="button"
                    class="btn btn-primary"
                    disabled={strategySaving}
                    onClick={() => void saveStrategy()}
                  >
                    {strategySaving ? '保存中…' : '保存策略'}
                  </button>
                  <button
                    type="button"
                    class="btn btn-ghost"
                    onClick={() => closeStrategyModal()}
                  >
                    取消
                  </button>
                </div>
              </div>
            )}
          </div>
        </div>
      )}
      {pendingDelete && (
        <DeleteDialog
          title={pendingDelete.plan.name}
          warning={linkedScheduleWarning(pendingDelete.linkedScheduleTitles)}
          onClose={() => setPendingDelete(null)}
          onDelete={() => {
            setPendingDelete(null);
            void handleDeletePlan(pendingDelete.plan);
          }}
        />
      )}
    </div>
  );
}

function linkedScheduleWarning(titles: string[]): string | undefined {
  if (titles.length === 0) return undefined;
  const shownTitles = titles.slice(0, 3).map((title) => `「${title}」`).join('、');
  return `仍有 ${titles.length} 个日程关联此计划（${shownTitles}${titles.length > 3 ? ' 等' : ''}），移入回收站后这些日程将提示原计划已删除。`;
}
