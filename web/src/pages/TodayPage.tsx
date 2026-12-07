import { useEffect, useRef, useState } from 'preact/hooks';
import type { ApiClient } from '../api/client';
import { ApiError, StaleSessionError } from '../api/client';
import { ZhixingMark } from '../components/Icons';
import { SundialDial } from '../components/SundialDial';
import type { JournalItem, MeResponse, PlanItem, ScheduleItem, TodaySummary } from '../types';
import {
  buildZhixingBrief,
  evaluateTodayPlans,
  formatFullChineseDate,
  formatPlanTodayRange,
  formatRepeatRule,
  formatTimeShort,
  getBrowserTimeZone,
  getGreeting,
  mergePlanTypes,
  resolvePlanTypeMeta,
  todayIsoDate,
  type PlanTypeOption,
} from '../utils/format';
import { navigateTo } from '../utils/router';
import { PluginSlot } from '../plugins/PluginSlot';
import { formatTodayLunarSummary, getChineseCalendarDay } from '../utils/lunarCalendar';

export interface TodayPageProps {
  revision?: number;
  api: ApiClient;
  me: MeResponse | null;
  now?: Date;
}

const QUICK_MOODS = ['平静', '专注', '愉悦', '充实'] as const;

export function TodayPage({ revision = 0, api, me, now: fixedNow }: TodayPageProps) {
  const [todaySummary, setTodaySummary] = useState<TodaySummary | null>(null);
  const [plans, setPlans] = useState<PlanItem[]>([]);
  const [schedules, setSchedules] = useState<ScheduleItem[]>([]);
  const [journals, setJournals] = useState<JournalItem[]>([]);
  const [planTypes, setPlanTypes] = useState<PlanTypeOption[]>(mergePlanTypes());
  const [loading, setLoading] = useState(true);
  const [errorText, setErrorText] = useState<string | null>(null);
  const [journalDraft, setJournalDraft] = useState('');
  const [journalMood, setJournalMood] = useState<string>('平静');
  const [journalSaving, setJournalSaving] = useState(false);
  const [journalComposerOpen, setJournalComposerOpen] = useState(false);
  const [journalNotice, setJournalNotice] = useState<{ text: string; tone: 'ok' | 'error' } | null>(null);
  const [freshJournalId, setFreshJournalId] = useState<number | null>(null);
  const journalTextareaRef = useRef<HTMLTextAreaElement>(null);
  const [clockNow, setClockNow] = useState<Date>(() => fixedNow ?? new Date());
  const loadedDateRef = useRef<string>(todayIsoDate(fixedNow ?? new Date()));
  const loadSeqRef = useRef(0);

  const currentNow = fixedNow ?? clockNow;
  const todayDate = todayIsoDate(currentNow);

  async function loadAll(silent = false) {
    const seq = ++loadSeqRef.current;
    const gen = api.getSessionGeneration();
    if (!silent) {
      setLoading(true);
      setErrorText(null);
    }
    const snapshotNow = fixedNow ?? new Date();
    if (!fixedNow) {
      setClockNow(snapshotNow);
    }
    loadedDateRef.current = todayIsoDate(snapshotNow);
    try {
      const fetchJournals = typeof api.listJournals === 'function'
        ? api.listJournals().catch(() => [] as JournalItem[])
        : Promise.resolve([] as JournalItem[]);
      const [todayData, planList, scheduleList, syncMeta, journalList] = await Promise.all([
        api.getToday(getBrowserTimeZone()),
        api.listPlans(),
        api.listSchedules(),
        api.pullSyncMetadata(silent).catch(() => null),
        fetchJournals,
      ]);
      if (!api.isGenerationCurrent(gen) || loadSeqRef.current !== seq) return;
      setTodaySummary(todayData);
      setPlans(planList);
      setSchedules(scheduleList);
      setJournals(journalList);
      if (syncMeta?.planTypes) {
        setPlanTypes(mergePlanTypes(syncMeta.planTypes));
      }
    } catch (err) {
      if (silent || loadSeqRef.current !== seq || err instanceof StaleSessionError) return;
      if (err instanceof ApiError && !err.isUnauthorized) {
        setErrorText(err.message);
      }
    } finally {
      if (api.isGenerationCurrent(gen) && loadSeqRef.current === seq) {
        setLoading(false);
      }
    }
  }

  async function handleSaveTodayJournal() {
    const trimmed = journalDraft.trim();
    if (!trimmed || journalSaving || typeof api.createJournal !== 'function') return;
    const gen = api.getSessionGeneration();
    setJournalSaving(true);
    setJournalNotice(null);
    try {
      const saved = await api.createJournal({
        entryDate: todayDate,
        mood: journalMood || null,
        tags: [],
        content: trimmed,
      });
      if (!api.isGenerationCurrent(gen)) return;
      loadSeqRef.current += 1;
      setLoading(false);
      setJournals((prev) => [saved, ...prev.filter((item) => item.id !== saved.id)]);
      setFreshJournalId(saved.id);
      setJournalDraft('');
      setJournalComposerOpen(false);
      setJournalNotice({ text: '已记下，今天又多了一份心绪。', tone: 'ok' });
    } catch (err) {
      if (err instanceof StaleSessionError || !api.isGenerationCurrent(gen)) return;
      // 失败时保留草稿与输入区，绝不吞掉用户刚写下的文字
      setJournalNotice({ text: err instanceof ApiError ? err.message : '保存失败，请稍后重试。', tone: 'error' });
    } finally {
      if (api.isGenerationCurrent(gen)) {
        setJournalSaving(false);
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

  // 成功提示轻声出现后自动淡去；错误提示保留到下一次操作，避免用户错过
  useEffect(() => {
    if (journalNotice?.tone !== 'ok') return;
    const timerId = window.setTimeout(() => setJournalNotice(null), 2600);
    return () => window.clearTimeout(timerId);
  }, [journalNotice]);

  // 点「记一笔」展开追加输入时直接把光标交给输入框，少一次点按
  useEffect(() => {
    if (journalComposerOpen) journalTextareaRef.current?.focus();
  }, [journalComposerOpen]);

  // 每分钟整点对齐滴答：跨入新日历日时自动重拉当日摘要与计划，避免昨日摘要压过本地时钟（Astra BUG-147 P1）
  useEffect(() => {
    if (fixedNow) return;
    let timerId: number | null = null;
    const scheduleNextTick = () => {
      const now = new Date();
      const delayMs = (60 - now.getSeconds()) * 1000 - now.getMilliseconds() + 50;
      timerId = window.setTimeout(() => {
        const nextNow = new Date();
        setClockNow(nextNow);
        const nextDate = todayIsoDate(nextNow);
        if (nextDate !== loadedDateRef.current) {
          loadedDateRef.current = nextDate;
          void loadAll();
        }
        scheduleNextTick();
      }, Math.max(250, delayMs));
    };
    scheduleNextTick();
    return () => {
      if (timerId !== null) {
        window.clearTimeout(timerId);
      }
    };
  }, [fixedNow]);

  const summaryMatchesToday = Boolean(todaySummary?.date && todaySummary.date === todayDate);
  const executions = summaryMatchesToday ? (todaySummary?.executions ?? []) : [];
  const completedIds = new Set(executions.filter((e) => e.status === 1).map((e) => e.planId));

  const evaluatedPlans = evaluateTodayPlans(plans, completedIds, currentNow, todayDate);
  const todayPlans = evaluatedPlans.map((ev) => ev.plan);
  const activeEvaluations = evaluatedPlans.filter((ev) => ev.status === 'active');
  const activePlanIds = new Set(activeEvaluations.map((ev) => ev.plan.id));
  const completedCount = evaluatedPlans.filter((ev) => ev.status === 'completed').length;

  const todaySchedules = schedules.filter(
    (s) => s.status !== 0 && s.startDate <= todayDate && s.endDate >= todayDate,
  );
  const zhixingBrief = buildZhixingBrief(evaluatedPlans, todaySchedules);

  const unlockCount = summaryMatchesToday ? (todaySummary?.unlockCount ?? 0) : 0;
  const hasStats = evaluatedPlans.length > 0 || unlockCount > 0;
  const todayLunar = getChineseCalendarDay(todayDate);
  const todayJournals = journals
    .filter((item) => item.status !== 0 && item.entryDate === todayDate)
    .sort((a, b) => b.id - a.id);
  const showInlineComposer = !loading && (todayJournals.length === 0 || journalComposerOpen);

  return (
    <div class="today-page stack-lg">
      <header class="today-masthead">
        <div class="today-masthead-copy">
          <p class="eyebrow">
            {formatFullChineseDate(todayDate)}
            {todayLunar && (
              <>
                <span class="today-lunar-sep" aria-hidden="true">·</span>
                <span class="today-lunar-text">{formatTodayLunarSummary(todayLunar)}</span>
                {todayLunar.badge === 'holiday' && (
                  <>
                    {' '}
                    <span class="ink-cal-inline-badge is-holiday">休</span>
                  </>
                )}
                {todayLunar.badge === 'workday' && (
                  <>
                    {' '}
                    <span class="ink-cal-inline-badge is-workday">班</span>
                  </>
                )}
              </>
            )}
            {me?.instanceLabel ? ` · ${me.instanceLabel}` : ''}
          </p>
          <h1 class="today-greeting">{getGreeting(currentNow)}</h1>
        </div>
        <button
          type="button"
          class="btn btn-sm btn-ghost today-refresh-btn"
          onClick={() => void loadAll()}
          disabled={loading}
        >
          {loading ? '同步中…' : '刷新'}
        </button>
      </header>

      <div class="zhixing-strip" role="status" aria-live="polite">
        <ZhixingMark idPrefix="today-zhixing" />
        <p class="zhixing-brief-text">{zhixingBrief}</p>
      </div>

      {errorText && (
        <div class="notice notice-crimson" role="alert">
          <span>{errorText}</span>
        </div>
      )}

      <div class="today-stage">
        <section class="today-dial-column" aria-label="今日 24 小时日晷">
          <SundialDial
            plans={todayPlans}
            todaySchedules={todaySchedules}
            planTypes={planTypes}
            activePlanIds={activePlanIds}
            now={currentNow}
          />

          {hasStats && (
            <div class="today-readings" aria-label="今日执行读数">
              {evaluatedPlans.length > 0 && (
                <div class="reading-item">
                  <span class="reading-label">今日达成</span>
                  <span class="numeral reading-value is-jade">
                    {completedCount}/{evaluatedPlans.length}
                  </span>
                </div>
              )}
              {activeEvaluations.length > 0 && (
                <div class="reading-item">
                  <span class="reading-label">进行中</span>
                  <span class="numeral reading-value is-vermilion">{activeEvaluations.length}</span>
                </div>
              )}
              {unlockCount > 0 && (
                <div class="reading-item">
                  <span class="reading-label">提前解锁</span>
                  <span class="numeral reading-value is-brass">{unlockCount}</span>
                </div>
              )}
            </div>
          )}
        </section>

        <div class="today-ledger-column stack-lg">
          {activeEvaluations.length > 0 && (
            <a href="/plans" onClick={(event) => { event.preventDefault(); navigateTo('/plans'); }}
              class="now-strip" aria-label={`管理正在进行的计划：${activeEvaluations[0].plan.name}`}>
              <div class="now-strip-head">
                <span class="now-strip-badge">
                  <span class="pulse-dot" aria-hidden="true" />
                  <span>正在进行</span>
                </span>
                <span class="now-strip-time mono">{formatPlanTodayRange(activeEvaluations[0])}</span>
              </div>
              <div class="now-strip-main">
                <h2 class="now-strip-title">{activeEvaluations[0].plan.name}</h2>
                <span class="now-strip-meta">
                  {resolvePlanTypeMeta(activeEvaluations[0].plan.type, planTypes).label} ·{' '}
                  {formatRepeatRule(activeEvaluations[0].plan.repeatRule)}
                </span>
              </div>
            </a>
          )}

          {todaySchedules.length > 0 && (
            <section class="ledger-section" aria-labelledby="today-schedules-heading">
              <div class="ledger-section-head">
                <h2 id="today-schedules-heading" class="ledger-section-title">
                  今日日程
                  <span class="ledger-section-count numeral">{todaySchedules.length}</span>
                </h2>
                <button
                  type="button"
                  class="text-link-btn"
                  onClick={() => navigateTo('/schedules')}
                >
                  全部日程
                </button>
              </div>
              <div class="ledger-rows">
                {todaySchedules.map((item) => (
                  <a key={item.id} class="ledger-row today-row-link" href="/schedules"
                    onClick={(event) => { event.preventDefault(); navigateTo('/schedules'); }}>
                    <div class="ledger-row-time hue-amber">
                      {item.allDay
                        ? '全天'
                        : `${formatTimeShort(item.startTime)} – ${formatTimeShort(item.endTime)}`}
                    </div>
                    <div class="ledger-row-body">
                      <div class="ledger-row-title">{item.title}</div>
                      {item.location && <div class="ledger-row-meta">{item.location}</div>}
                    </div>
                    <span class="tag tag-brass">日程</span>
                  </a>
                ))}
              </div>
            </section>
          )}

          <section class="ledger-section" aria-labelledby="today-plans-heading">
            <div class="ledger-section-head">
              <h2 id="today-plans-heading" class="ledger-section-title">
                今日计划
                {evaluatedPlans.length > 0 && (
                  <span class="ledger-section-count numeral">{evaluatedPlans.length}</span>
                )}
              </h2>
              <button type="button" class="text-link-btn" onClick={() => navigateTo('/plans')}>
                管理计划
              </button>
            </div>

            {loading ? (
              <p class="ledger-quiet-note">正在加载今日安排…</p>
            ) : evaluatedPlans.length === 0 ? (
              <div class="ledger-quiet-empty">
                <p class="muted">今日暂无已安排的计划。</p>
                <button type="button" class="text-link-btn" onClick={() => navigateTo('/plans')}>
                  前往添加计划
                </button>
              </div>
            ) : (
              <div class="ledger-rows">
                {evaluatedPlans.map((ev) => {
                  const meta = resolvePlanTypeMeta(ev.plan.type, planTypes);
                  const isRunning = ev.status === 'active';
                  const isEnded = ev.status === 'ended';
                  return (
                    <a href="/plans"
                      onClick={(event) => { event.preventDefault(); navigateTo('/plans'); }}
                      key={ev.plan.id}
                      class={`ledger-row today-row-link${isRunning ? ' is-running' : isEnded ? ' is-ended' : ''}`}
                    >
                      <div class={`ledger-row-time ${meta.hueClass}`}>
                        {formatPlanTodayRange(ev)}
                      </div>
                      <div class="ledger-row-body">
                        <div class="ledger-row-title-line">
                          {isRunning && <span class="pulse-dot" aria-hidden="true" />}
                          <h3 class="ledger-row-title">{ev.plan.name}</h3>
                        </div>
                        <div class="ledger-row-meta">
                          {meta.label} · {formatRepeatRule(ev.plan.repeatRule)}
                        </div>
                      </div>
                      <span class={`tag ${ev.tagClass}`}>
                        {isRunning && <span class="pulse-dot-inline" aria-hidden="true" />}
                        <span>{ev.label}</span>
                      </span>
                    </a>
                  );
                })}
              </div>
            )}
          </section>
        </div>
      </div>

      <section class="ledger-section today-journal-section" aria-labelledby="today-journal-heading">
        <div class="ledger-section-head">
          <h2 id="today-journal-heading" class="ledger-section-title">今日记录</h2>
          <div class="today-journal-actions">
            <button
              type="button"
              class="text-link-btn"
              onClick={() => navigateTo('/journal')}
            >
              全部记录
            </button>
            {todayJournals.length > 0 && (
              <button
                type="button"
                class="text-link-btn today-journal-toggle"
                aria-expanded={journalComposerOpen}
                onClick={() => setJournalComposerOpen((open) => !open)}
              >
                {journalComposerOpen ? '收起' : '记一笔'}
              </button>
            )}
          </div>
        </div>

        {todayJournals.length > 0 && (
          <div class="today-journal-list">
            {todayJournals.map((entry) => (
              <button
                key={entry.id}
                type="button"
                class={`today-journal-note${entry.id === freshJournalId ? ' is-fresh' : ''}`}
                aria-label="进入日常记录"
                onClick={() => navigateTo('/journal')}
              >
                {entry.mood && <span class="today-journal-mood">{entry.mood}</span>}
                <span class="today-journal-content">{entry.content}</span>
              </button>
            ))}
          </div>
        )}

        {showInlineComposer && (
          <div class={`today-journal-composer${todayJournals.length > 0 ? ' is-append' : ''}`}>
            <div class="today-mood-pills" role="group" aria-label="今日心情">
              {QUICK_MOODS.map((mood) => (
                <button
                  key={mood}
                  type="button"
                  class={`today-mood-pill${journalMood === mood ? ' is-selected' : ''}`}
                  aria-pressed={journalMood === mood}
                  disabled={journalSaving}
                  onClick={() => setJournalMood(mood)}
                >
                  {mood}
                </button>
              ))}
            </div>
            <textarea
              ref={journalTextareaRef}
              class="today-journal-textarea"
              rows={2}
              maxLength={10000}
              aria-label="今日记录内容"
              placeholder={todayJournals.length > 0
                ? '再记一笔此刻的心情或想法…'
                : '写下今天此刻的一件小事、心情或随手想法…'}
              value={journalDraft}
              disabled={journalSaving}
              onInput={(e) => setJournalDraft(e.currentTarget.value)}
              onKeyDown={(e) => {
                if (e.key !== 'Enter' || e.isComposing || !(e.metaKey || e.ctrlKey)) return;
                e.preventDefault();
                void handleSaveTodayJournal();
              }}
            />
            <div class="today-journal-composer-foot">
              <p class="today-journal-hint" aria-hidden="true">Ctrl / ⌘ + Enter 快速记下</p>
              <button
                type="button"
                class="btn btn-sm btn-primary today-journal-save-btn"
                disabled={journalSaving || !journalDraft.trim()}
                onClick={() => void handleSaveTodayJournal()}
              >
                {journalSaving ? '保存中…' : '记下今天'}
              </button>
            </div>
          </div>
        )}

        {journalNotice && (
          <p
            class={`today-journal-feedback is-${journalNotice.tone}`}
            role={journalNotice.tone === 'error' ? 'alert' : 'status'}
          >
            {journalNotice.text}
          </p>
        )}
      </section>

      <div class="today-plugins-column stack-lg">
        <PluginSlot slot="today.section" />
      </div>
    </div>
  );
}
