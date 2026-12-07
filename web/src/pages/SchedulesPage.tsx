import { useEffect, useRef, useState } from 'preact/hooks';
import { DeleteDialog } from '../components/Dialog';
import type { ApiClient } from '../api/client';
import { ApiError, StaleSessionError } from '../api/client';
import { ConflictModal, type ConflictFieldRow } from '../components/ConflictModal';
import { InkDatePicker } from '../components/InkDatePicker';
import type { PlanItem, ScheduleItem } from '../types';
import { buildSchedulesIcs, triggerTextDownload } from '../utils/export';
import { formatScheduleRepeat, formatTimeShort, todayIsoDate } from '../utils/format';
import {
  buildScheduleUpsertPayload,
  emptyScheduleForm,
  scheduleFormFromItem,
  withScheduleDateRange,
  withScheduleField,
  withScheduleSingleDate,
  type ScheduleFormState,
  type ScheduleRepeatMode,
} from '../utils/payloads';

export interface SchedulesPageProps {
  revision?: number;
  api: ApiClient;
  onNotify: (text: string, tone?: 'ok' | 'warn' | 'error') => void;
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

export function SchedulesPage({ revision = 0, api, onNotify }: SchedulesPageProps) {
  const [schedules, setSchedules] = useState<ScheduleItem[]>([]);
  const [plans, setPlans] = useState<PlanItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [showPast, setShowPast] = useState(false);
  const [keyword, setKeyword] = useState('');
  const [errorText, setErrorText] = useState<string | null>(null);

  const [editing, setEditing] = useState<ScheduleFormState | null>(null);
  const [dateSpanMode, setDateSpanMode] = useState<'single' | 'multi'>('single');
  const [pendingDelete, setPendingDelete] = useState<ScheduleItem | null>(null);
  const [saving, setSaving] = useState(false);
  const [conflictServer, setConflictServer] = useState<ScheduleItem | null>(null);

  function openNewSchedule() {
    setEditing(emptyScheduleForm());
    setDateSpanMode('single');
  }

  function openEditSchedule(item: ScheduleItem) {
    setEditing(scheduleFormFromItem(item));
    setDateSpanMode(item.endDate > item.startDate ? 'multi' : 'single');
  }

  const loadSequence = useRef(0);

  async function loadAll(silent = false) {
    const sequence = ++loadSequence.current;
    const gen = api.getSessionGeneration();
    const current = () => sequence === loadSequence.current && api.isGenerationCurrent(gen);
    if (!silent) {
      setLoading(true);
      setErrorText(null);
    }
    try {
      const [schedList, planList] = await Promise.all([
        api.listSchedules(),
        api.listPlans().catch(() => []),
      ]);
      if (!current()) return;
      setSchedules(schedList);
      setPlans(planList);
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
    void loadAll(true);
  }, [revision]);

  useEffect(() => {
    void loadAll();
  }, []);

  async function handleSave(evt?: Event, mergeServerSnapshot?: ScheduleItem) {
    evt?.preventDefault();
    if (!editing) return;
    if (!editing.title.trim()) {
      onNotify('请填写日程标题', 'warn');
      return;
    }
    const payload = buildScheduleUpsertPayload(editing, mergeServerSnapshot ?? null);
    if (!payload.allDay && (!payload.startTime || !payload.endTime)) {
      onNotify('请填写日程的开始和结束时间', 'warn');
      return;
    }
    if (payload.endDate < payload.startDate) {
      onNotify('结束日期不能早于开始日期', 'warn');
      return;
    }
    if (
      !payload.allDay &&
      payload.startDate === payload.endDate &&
      payload.startTime &&
      payload.endTime &&
      payload.endTime <= payload.startTime
    ) {
      onNotify('同日定时日程的结束时间必须晚于开始时间', 'warn');
      return;
    }

    const gen = api.getSessionGeneration();
    setSaving(true);
    try {
      if (editing.id === null) {
        await api.createSchedule(payload);
        if (!api.isGenerationCurrent(gen)) return;
        onNotify('已新建日程');
      } else {
        await api.updateSchedule(
          editing.id,
          mergeServerSnapshot?.version ?? editing.version ?? 0,
          payload,
        );
        if (!api.isGenerationCurrent(gen)) return;
        onNotify('日程已保存');
      }
      setEditing(null);
      setConflictServer(null);
      await loadAll();
    } catch (err) {
      if (err instanceof StaleSessionError) return;
      if (err instanceof ApiError && err.isConflict && editing.id !== null) {
        try {
          const latestList = await api.listSchedules();
          if (!api.isGenerationCurrent(gen)) return;
          setSchedules(latestList);
          const latest = latestList.find((s) => s.id === editing.id) ?? null;
          setConflictServer(latest);
          if (!latest) {
            onNotify('该日程已在其他设备被删除', 'warn');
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

  async function handleDelete(item: ScheduleItem) {
    const gen = api.getSessionGeneration();
    try {
      await api.deleteSchedule(item.id, item.version);
      if (!api.isGenerationCurrent(gen)) return;
      loadSequence.current += 1;
      setLoading(false);
      setSchedules((prev) => prev.filter((s) => s.id !== item.id));
      onNotify(`已将日程「${item.title}」移入回收站`);
    } catch (err) {
      if (err instanceof StaleSessionError) return;
      if (err instanceof ApiError && err.isConflict) {
        onNotify('日程已在其他设备上更新，已刷新列表', 'warn');
        await loadAll();
      } else if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
      }
    }
  }

  function handleExportIcs() {
    const ics = buildSchedulesIcs(schedules);
    triggerTextDownload(`oriva-schedules-${todayIsoDate()}.ics`, ics, 'text/calendar;charset=utf-8');
    onNotify('已导出日程日历（.ics）');
  }

  const today = todayIsoDate();
  const visible = schedules.filter((s) => {
    if (!keyword.trim()) return true;
    const q = keyword.trim().toLowerCase();
    return (
      s.title.toLowerCase().includes(q) ||
      (s.location ?? '').toLowerCase().includes(q) ||
      (s.note ?? '').toLowerCase().includes(q)
    );
  });

  const upcoming = visible
    .filter((s) => s.endDate >= today || Boolean(s.repeatRule))
    .sort((a, b) => a.startDate.localeCompare(b.startDate));
  const past = visible
    .filter((s) => s.endDate < today && !s.repeatRule)
    .sort((a, b) => b.startDate.localeCompare(a.startDate));

  const conflictRows: ConflictFieldRow[] =
    editing && conflictServer
      ? [
          { label: '标题', draftValue: editing.title, serverValue: conflictServer.title },
          {
            label: '日期',
            draftValue: editing.dirtyFields.has('startDate') || editing.dirtyFields.has('endDate')
              ? `${editing.startDate} ~ ${editing.endDate}`
              : '（未修改，将保留最新日期）',
            serverValue: `${conflictServer.startDate} ~ ${conflictServer.endDate}`,
          },
          {
            label: '地点',
            draftValue: editing.location || '（空）',
            serverValue: conflictServer.location || '（空）',
          },
          {
            label: '地图坐标',
            draftValue: editing.coordsCleared
              ? '（草稿已主动清除坐标）'
              : '（未修改，将保留最新地点）',
            serverValue:
              conflictServer.locationLat !== null &&
              conflictServer.locationLat !== undefined &&
              conflictServer.locationLon !== null &&
              conflictServer.locationLon !== undefined
                ? `${conflictServer.locationLat}, ${conflictServer.locationLon}`
                : '（无）',
          },
        ]
      : [];

  return (
    <div class="stack-lg">
      <header class="page-header">
        <div>
          <p class="eyebrow">日程安排</p>
          <h1 class="page-title">日程</h1>
          <p class="page-subtitle">
            记录重要事项、重复周期与地点备注，支持导出为通用日历文件。
          </p>
        </div>
        <div class="header-actions">
          <button type="button" class="btn" onClick={handleExportIcs}>
            导出日程 ICS
          </button>
          <button
            type="button"
            class="btn btn-vermilion"
            onClick={openNewSchedule}
          >
            + 新建日程
          </button>
        </div>
      </header>

      {errorText && (
        <div class="notice notice-crimson" role="alert">
          <span>{errorText}</span>
        </div>
      )}

      <div>
        <input
          type="search"
          class="input"
          aria-label="搜索日程"
          placeholder="按标题、地点或备注搜索日程…"
          value={keyword}
          onInput={(evt) => setKeyword((evt.currentTarget as HTMLInputElement).value)}
        />
      </div>

      {loading ? (
        <div class="paper-card muted">正在加载日程…</div>
      ) : (
        <div class="stack-lg">
          <section class="stack-sm">
            <h2 class="section-title">进行中与即将到来（{upcoming.length}）</h2>
            {upcoming.length === 0 ? (
              <div class="paper-card empty-state stack-sm">
                <p>暂无未结束的日程。</p>
                {schedules.length === 0 && <button type="button" class="btn btn-sm"
                  onClick={openNewSchedule}>新建第一条日程</button>}
              </div>
            ) : (
              <div class="ledger-list">
                {upcoming.map((item) => (
                  <article key={item.id} class="ledger-item">
                    <div class="ledger-time hue-amber">
                      <div>
                        {item.startDate === item.endDate
                          ? item.startDate
                          : `${item.startDate} ~ ${item.endDate}`}
                      </div>
                      <div class="faint">
                        {item.allDay
                          ? '全天'
                          : `${formatTimeShort(item.startTime)}–${formatTimeShort(item.endTime)}`}
                      </div>
                    </div>
                    <div class="ledger-body">
                      <div class="row-wrap">
                        <h3 class="ledger-title">{item.title}</h3>
                        {item.repeatRule && (
                          <span class="tag tag-brass">{formatScheduleRepeat(item.repeatRule)}</span>
                        )}
                        {item.locationLat !== null &&
                          item.locationLat !== undefined &&
                          item.locationLon !== null &&
                          item.locationLon !== undefined && (
                            <span class="tag tag-indigo">
                              坐标 {item.locationLat.toFixed(4)}, {item.locationLon.toFixed(4)}
                            </span>
                          )}
                      </div>
                      <div class="ledger-meta">
                        {item.location ? `地点：${item.location} · ` : ''}
                        {item.note ? `${item.note} · ` : ''}
                      </div>
                    </div>
                    <div class="row-wrap">
                      <button
                        type="button"
                        class="btn btn-sm"
                        onClick={() => openEditSchedule(item)}
                      >
                        编辑
                      </button>
                      <button
                        type="button"
                        class="btn btn-sm btn-danger"
                        onClick={() => setPendingDelete(item)}
                      >
                        删除
                      </button>
                    </div>
                  </article>
                ))}
              </div>
            )}
          </section>

          {past.length > 0 && (
            <section class="stack-sm">
              <button
                type="button"
                class="btn btn-ghost"
                aria-expanded={showPast || upcoming.length === 0}
                onClick={() => setShowPast((v) => !v)}
              >
                {showPast || upcoming.length === 0
                  ? `收起已过去日程（${past.length} 项）`
                  : `展开已过去日程（${past.length} 项）`}
              </button>

              {(showPast || upcoming.length === 0) && (
                <div class="ledger-list">
                  {past.map((item) => (
                    <article key={item.id} class="ledger-item is-paused">
                      <div class="ledger-time muted">
                        {item.startDate === item.endDate
                          ? item.startDate
                          : `${item.startDate} ~ ${item.endDate}`}
                      </div>
                      <div class="ledger-body">
                        <h3 class="ledger-title">{item.title}</h3>
                        <div class="ledger-meta">
                          {item.location || '无地点'}
                        </div>
                      </div>
                      <div class="row-wrap">
                        <button
                          type="button"
                          class="btn btn-sm"
                          onClick={() => openEditSchedule(item)}
                        >
                          查看/编辑
                        </button>
                        <button
                          type="button"
                          class="btn btn-sm btn-danger"
                          onClick={() => setPendingDelete(item)}
                        >
                          删除
                        </button>
                      </div>
                    </article>
                  ))}
                </div>
              )}
            </section>
          )}
        </div>
      )}

      {editing && (
        <div
          class="modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-labelledby="schedule-form-title"
        >
          <div class="modal-panel stack-md">
            <div class="row-between">
              <h2 id="schedule-form-title" class="section-title">
                {editing.id === null ? '新建日程' : '编辑日程'}
              </h2>
              <button type="button" class="btn btn-sm btn-ghost" onClick={() => setEditing(null)}>
                关闭
              </button>
            </div>

            <form class="stack-md" onSubmit={(evt) => void handleSave(evt)}>
              <label class="field">
                <span class="field-label">日程标题 *</span>
                <input
                  type="text"
                  class="input"
                  name="scheduleTitle"
                  required
                  maxLength={100}
                  value={editing.title}
                  onInput={(evt) =>
                    setEditing(
                      withScheduleField(
                        editing,
                        'title',
                        (evt.currentTarget as HTMLInputElement).value,
                        'title',
                      ),
                    )
                  }
                />
              </label>

              <div class="schedule-date-section stack-sm">
                <div class="row-between">
                  <span class="field-label">日程日期 *</span>
                  <div class="segmented" role="tablist" aria-label="日程天数模式">
                    <button
                      type="button"
                      role="tab"
                      aria-selected={dateSpanMode === 'single'}
                      class={`segmented-btn${dateSpanMode === 'single' ? ' is-active' : ''}`}
                      onClick={() => {
                        setDateSpanMode('single');
                        setEditing(withScheduleSingleDate(editing, editing.startDate));
                      }}
                    >
                      单日
                    </button>
                    <button
                      type="button"
                      role="tab"
                      aria-selected={dateSpanMode === 'multi'}
                      class={`segmented-btn${dateSpanMode === 'multi' ? ' is-active' : ''}`}
                      onClick={() => setDateSpanMode('multi')}
                    >
                      多日跨天
                    </button>
                  </div>
                </div>

                {dateSpanMode === 'single' ? (
                  <InkDatePicker
                    mode="single"
                    id="schedule-single-date"
                    ariaLabel="选择日程日期"
                    presentation="inline"
                    value={editing.startDate}
                    onChange={(picked) => setEditing(withScheduleSingleDate(editing, picked))}
                  />
                ) : (
                  <InkDatePicker
                    mode="range"
                    id="schedule-range-date"
                    ariaLabel="选择日程起止日期范围"
                    presentation="inline"
                    startDate={editing.startDate}
                    endDate={editing.endDate}
                    onRangeChange={(start, end) =>
                      setEditing(withScheduleDateRange(editing, start, end))
                    }
                  />
                )}
              </div>

              <label class={`schedule-allday-toggle${editing.allDay ? ' is-allday' : ''}`}>
                <span class="schedule-allday-main">
                  <input
                    type="checkbox"
                    name="scheduleAllDay"
                    checked={editing.allDay}
                    onChange={(evt) =>
                      setEditing(
                        withScheduleField(
                          editing,
                          'allDay',
                          (evt.currentTarget as HTMLInputElement).checked,
                          'allDay',
                        ),
                      )
                    }
                  />
                  <span>
                    <span class="schedule-allday-title">
                      全天日程（仅按日期，无需设置开始/结束时间）
                    </span>
                    <span class="schedule-allday-desc">
                      {editing.allDay
                        ? '已开启全天模式，按整日安排且无需填写具体时刻。'
                        : '已关闭全天模式，请在下方设置开始与结束时间。'}
                    </span>
                  </span>
                </span>
                <span class={`tag ${editing.allDay ? 'tag-jade' : 'tag-indigo'}`}>
                  {editing.allDay ? '无需时间' : '指定时段'}
                </span>
              </label>

              {!editing.allDay && (
                <div class="grid-2">
                  <label class="field">
                    <span class="field-label">开始时间</span>
                    <input
                      type="time"
                      class="input"
                      value={editing.startTime}
                      onInput={(evt) =>
                        setEditing(
                          withScheduleField(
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
                    <span class="field-label">结束时间</span>
                    <input
                      type="time"
                      class="input"
                      value={editing.endTime}
                      onInput={(evt) =>
                        setEditing(
                          withScheduleField(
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
              )}

              <div class="grid-2">
                <label class="field">
                  <span class="field-label">重复</span>
                  <select
                    class="select"
                    value={editing.repeatMode}
                    onChange={(evt) =>
                      setEditing(
                        withScheduleField(
                          editing,
                          'repeatMode',
                          (evt.currentTarget as HTMLSelectElement).value as ScheduleRepeatMode,
                          'repeatRule',
                        ),
                      )
                    }
                  >
                    {editing.originalRepeatRule && (
                      <option value="preserve">
                        保留原有规则（{formatScheduleRepeat(editing.originalRepeatRule)}）
                      </option>
                    )}
                    <option value="none">不重复</option>
                    <option value="daily">每天</option>
                    <option value="weekly">每周（可选多星期）</option>
                    <option value="monthly">每月</option>
                    <option value="yearly">每年</option>
                  </select>
                </label>
                <label class="field">
                  <span class="field-label">提前提醒（分钟，可留空）</span>
                  <input
                    type="number"
                    class="input"
                    min={0}
                    value={editing.remindAdvanceMin}
                    onInput={(evt) =>
                      setEditing(
                        withScheduleField(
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

              {editing.repeatMode === 'weekly' && (
                <div class="field">
                  <span class="field-label">重复星期</span>
                  <div class="row-wrap">
                    {WEEKDAY_LABELS.map((day) => {
                      const active = editing.repeatWeekdays.includes(day.value);
                      return (
                        <button
                          key={day.value}
                          type="button"
                          class={`btn btn-sm${active ? ' btn-primary' : ''}`}
                          onClick={() => {
                            const next = active
                              ? editing.repeatWeekdays.filter((w) => w !== day.value)
                              : [...editing.repeatWeekdays, day.value];
                            setEditing(
                              withScheduleField(
                                editing,
                                'repeatWeekdays',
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

              <label class="field">
                <span class="field-label">地点</span>
                <input
                  type="text"
                  class="input"
                  maxLength={200}
                  value={editing.location}
                  onInput={(evt) =>
                    setEditing(
                      withScheduleField(
                        editing,
                        'location',
                        (evt.currentTarget as HTMLInputElement).value,
                        'location',
                      ),
                    )
                  }
                />
              </label>

              {!editing.coordsCleared && editing.locationLat !== null && editing.locationLon !== null && (
                <div class="paper-card-sunk row-between">
                  <span class="muted">
                    已保留移动端地图坐标：
                    <span class="mono">
                      {editing.locationLat}, {editing.locationLon}
                    </span>
                  </span>
                  <button
                    type="button"
                    class="btn btn-sm btn-ghost"
                    onClick={() =>
                      setEditing({
                        ...withScheduleField(editing, 'coordsCleared', true, 'coordsCleared'),
                        locationLat: null,
                        locationLon: null,
                      })
                    }
                  >
                    清除坐标
                  </button>
                </div>
              )}

              <label class="field">
                <span class="field-label">关联计划（可选）</span>
                <select
                  class="select"
                  value={editing.linkedPlanId}
                  onChange={(evt) =>
                    setEditing(
                      withScheduleField(
                        editing,
                        'linkedPlanId',
                        (evt.currentTarget as HTMLSelectElement).value,
                        'linkedPlanId',
                      ),
                    )
                  }
                >
                  <option value="">不关联</option>
                  {plans.map((p) => (
                    <option key={p.id} value={String(p.id)}>
                      {p.name}
                    </option>
                  ))}
                </select>
              </label>

              <label class="field">
                <span class="field-label">备注</span>
                <textarea
                  class="textarea"
                  maxLength={1000}
                  value={editing.note}
                  onInput={(evt) =>
                    setEditing(
                      withScheduleField(
                        editing,
                        'note',
                        (evt.currentTarget as HTMLTextAreaElement).value,
                        'note',
                      ),
                    )
                  }
                />
              </label>

              <div class="row-wrap">
                <button type="submit" class="btn btn-primary" disabled={saving}>
                  {saving ? '保存中…' : '保存日程'}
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
          title={`日程「${conflictServer.title}」已在其他设备修改`}
          description="这项日程已在其他设备上更新。继续保存草稿时，只更新你在这里改动的内容。"
          rows={conflictRows}
          busy={saving}
          onReloadServer={() => {
            openEditSchedule(conflictServer);
            setConflictServer(null);
            onNotify('已载入最新日程');
          }}
          onOverwriteWithLatest={() => {
            void handleSave(undefined, conflictServer);
          }}
          onCancel={() => setConflictServer(null)}
        />
      )}
      {pendingDelete && (
        <DeleteDialog title={pendingDelete.title} onClose={() => setPendingDelete(null)} onDelete={() => {
          setPendingDelete(null);
          void handleDelete(pendingDelete);
        }} />
      )}
    </div>
  );
}
