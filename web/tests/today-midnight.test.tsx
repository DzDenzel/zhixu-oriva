import { render } from 'preact';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { Shell } from '../src/components/Shell';
import { LoginPage } from '../src/pages/LoginPage';
import { TodayPage } from '../src/pages/TodayPage';
import type { MeResponse, PlanItem, ScheduleItem, TodaySummary } from '../src/types';
import {
  buildZhixingBrief,
  evaluatePlanTodayStatus,
  evaluateTodayPlans,
  formatPlanTodayRange,
  formatRepeatRule,
  isPlanScheduledOnDate,
} from '../src/utils/format';
import { baseClientStub, flushUi, useTestContainer } from './viewTestHarness';

describe('BUG-147 & CHANGE-068: cross-midnight plan status, official BrandMark SVG, linear nav icons, and TodayPage slots', () => {
  const getContainer = useTestContainer();
  let container: HTMLDivElement;
  beforeEach(() => {
    container = getContainer();
  });

  it('evaluates cross-midnight, same-day, weekly, and yesterday-only once plans accurately across all windows (BUG-147)', () => {
    const sleepDaily: PlanItem = {
      id: 1,
      userId: 1,
      name: '睡觉',
      type: '休息',
      startTime: '23:00:00',
      endTime: '08:00:00',
      repeatRule: { type: 'daily' },
      status: 1,
      version: 1,
    };

    // 00:50 -> cross-midnight carryover MUST be active (正在进行), never upcoming
    const at0050 = new Date(2026, 10, 28, 0, 50); // Sat 2026-11-28 00:50
    const ev0050 = evaluatePlanTodayStatus(sleepDaily, new Set(), at0050, '2026-11-28');
    expect(ev0050.status).toBe('active');
    expect(ev0050.label).toBe('正在进行');
    expect(ev0050.tagClass).toBe('tag-vermilion');
    expect(ev0050.isCrossMidnight).toBe(true);
    expect(ev0050.isOvernightCarryover).toBe(true);
    expect(formatPlanTodayRange(ev0050)).toBe('昨日 23:00 – 08:00');
    const brief0050 = buildZhixingBrief([ev0050], []);
    expect(brief0050).toContain('正在进行「睡觉」');
    expect(brief0050).not.toContain('待完成');
    expect(brief0050).not.toContain('下一项');

    // 10:00 -> daily cross-midnight plan waits for tonight 23:00
    const at1000 = new Date(2026, 10, 28, 10, 0);
    const ev1000 = evaluatePlanTodayStatus(sleepDaily, new Set(), at1000, '2026-11-28');
    expect(ev1000.status).toBe('upcoming');
    expect(ev1000.label).toBe('待执行');
    expect(formatPlanTodayRange(ev1000)).toBe('23:00 – 次日 08:00');

    // 23:30 -> tonight's occurrence is active
    const at2330 = new Date(2026, 10, 28, 23, 30);
    const ev2330 = evaluatePlanTodayStatus(sleepDaily, new Set(), at2330, '2026-11-28');
    expect(ev2330.status).toBe('active');
    expect(ev2330.isOvernightCarryover).toBe(false);

    // Completed always wins
    const evCompleted = evaluatePlanTodayStatus(sleepDaily, new Set([1]), at0050, '2026-11-28');
    expect(evCompleted.status).toBe('completed');
    expect(evCompleted.label).toBe('今日已达成');
    expect(evCompleted.tagClass).toBe('tag-jade');

    // Yesterday-only once plan (2026-11-27 23:00–08:00): active at 00:50, ended after 08:00 (not upcoming!)
    const yesterdayOnce: PlanItem = {
      id: 2,
      userId: 1,
      name: '值夜班',
      type: '工作',
      startTime: '23:00:00',
      endTime: '08:00:00',
      repeatRule: { type: 'once', dates: ['2026-11-27'] },
      status: 1,
      version: 1,
    };
    expect(evaluatePlanTodayStatus(yesterdayOnce, new Set(), at0050, '2026-11-28').status).toBe('active');
    const evOnce0830 = evaluatePlanTodayStatus(
      yesterdayOnce,
      new Set(),
      new Date(2026, 10, 28, 8, 30),
      '2026-11-28',
    );
    expect(evOnce0830.status).toBe('ended');
    expect(evOnce0830.label).toBe('已结束');
    expect(evOnce0830.tagClass).toBe('tag-stone');
    expect(evaluatePlanTodayStatus(yesterdayOnce, new Set(), at2330, '2026-11-28').status).toBe('ended');

    // Weekly Saturday-only overnight plan (weekday 6): at Sat 00:50 did NOT run Friday night -> upcoming
    const satOnlyOvernight: PlanItem = {
      id: 3,
      userId: 1,
      name: '周六夜读',
      type: '阅读',
      startTime: '23:00:00',
      endTime: '01:00:00',
      repeatRule: { type: 'weekly', weekdays: [6] },
      status: 1,
      version: 1,
    };
    expect(evaluatePlanTodayStatus(satOnlyOvernight, new Set(), at0050, '2026-11-28').status).toBe('upcoming');
    expect(evaluatePlanTodayStatus(satOnlyOvernight, new Set(), at2330, '2026-11-28').status).toBe('active');

    // Same-day plan (08:00–09:00): upcoming < 08:00, active in [08:00, 09:00), ended >= 09:00
    const morningRead: PlanItem = {
      id: 4,
      userId: 1,
      name: '晨读',
      type: '阅读',
      startTime: '08:00:00',
      endTime: '09:00:00',
      repeatRule: { type: 'daily' },
      status: 1,
      version: 1,
    };
    expect(
      evaluatePlanTodayStatus(morningRead, new Set(), new Date(2026, 10, 28, 7, 30), '2026-11-28').status,
    ).toBe('upcoming');
    expect(
      evaluatePlanTodayStatus(morningRead, new Set(), new Date(2026, 10, 28, 8, 30), '2026-11-28').status,
    ).toBe('active');
    expect(
      evaluatePlanTodayStatus(morningRead, new Set(), new Date(2026, 10, 28, 9, 0), '2026-11-28').status,
    ).toBe('ended');

    // Monday-only plan excluded on Saturday (2026-11-28)
    const monOnly: PlanItem = {
      id: 5,
      userId: 1,
      name: '周一例会',
      type: '工作',
      startTime: '10:00:00',
      endTime: '11:00:00',
      repeatRule: { type: 'weekly', weekdays: [1] },
      status: 1,
      version: 1,
    };
    const evaluated = evaluateTodayPlans([sleepDaily, monOnly], new Set(), at0050, '2026-11-28');
    expect(evaluated.map((e) => e.plan.id)).toEqual([1]);

    // Zhixing brief falls back to all-day schedule when no active/upcoming plans remain
    const endedRead = evaluatePlanTodayStatus(
      morningRead,
      new Set(),
      new Date(2026, 10, 28, 12, 0),
      '2026-11-28',
    );
    const allDaySchedule: ScheduleItem = {
      id: 9,
      userId: 1,
      title: '纪念日',
      startDate: '2026-11-28',
      endDate: '2026-11-28',
      allDay: true,
      status: 1,
      version: 1,
    };
    expect(buildZhixingBrief([endedRead], [allDaySchedule])).toBe('今天：「纪念日」。');
    expect(buildZhixingBrief([endedRead], [])).toBe('今天的安排都结束了，好好休息。');
  });

  it('renders TodayPage at 00:50 with active cross-midnight 睡觉, synchronized sundial, zero ADR-022 banner, and P1 hidden empty schedule section', async () => {
    const sleepPlan: PlanItem = {
      id: 101,
      userId: 1,
      name: '睡觉',
      type: '休息',
      startTime: '23:00:00',
      endTime: '08:00:00',
      repeatRule: { type: 'daily' },
      status: 1,
      version: 1,
    };
    const api = baseClientStub({
      getToday: vi.fn(async () => ({
        date: '2026-11-28',
        executions: [],
        violationCount: 0,
        unlockCount: 0,
      })),
      listPlans: vi.fn(async () => [sleepPlan]),
      listSchedules: vi.fn(async () => []),
      pullSyncMetadata: vi.fn(async () => ({ planTypes: [] })),
    });
    const me: MeResponse = {
      userId: 1,
      deviceId: 1,
      accountMasked: 'ow***@example.com',
      userType: 'OWNER',
      guest: false,
      deviceName: '桌面浏览器',
      devicePlatform: 'web',
      instanceLabel: '书房主机',
      deploymentEnabled: true,
      version: '2.3.0',
    };

    render(<TodayPage api={api} me={me} now={new Date(2026, 10, 28, 0, 50)} />, container);
    await flushUi();

    expect(container.textContent).toContain('夜深了');
    expect(container.textContent).toContain('正在进行「睡觉」');
    expect(container.textContent).toContain('00:50');
    expect(container.textContent).toContain('昨日 23:00 – 08:00');
    expect(container.querySelector('.now-strip')).not.toBeNull();
    expect(container.querySelector('.tag-vermilion')?.textContent).toContain('正在进行');
    expect(container.querySelector('.pulse-dot')).not.toBeNull();

    // Never mis-classify as upcoming or leak engineering jargon
    expect(container.textContent).not.toContain('待完成');
    expect(container.textContent).not.toContain('下一项为「睡觉」');
    expect(container.textContent).not.toContain('ADR-022');
    expect(container.textContent).not.toContain('浏览器物理边界说明');
    expect(container.textContent).not.toContain('Web 数字站');
    expect(container.textContent).not.toContain('个人数字站');
    // P1: no empty schedule block when todaySchedules is empty
    expect(container.textContent).not.toContain('今日暂无日程安排');
  });

  it('renders authentic dual-arc jade BrandMark SVG and 7 linear 1.5px nav SVG icons in Shell and LoginPage without engineering jargon (CHANGE-068)', () => {
    const me: MeResponse = {
      userId: 1,
      deviceId: 2,
      accountMasked: 'ow***@example.com',
      userType: 'OWNER',
      guest: false,
      deviceName: '桌面浏览器',
      devicePlatform: 'web',
      instanceLabel: null,
      deploymentEnabled: true,
      version: '2.3.0',
    };

    render(
      <Shell
        currentPath="/today"
        me={me}
        theme="light"
        toast={null}
        onDismissToast={() => {}}
        onToggleTheme={() => {}}
        onLogout={() => {}}
      >
        <div>内容区</div>
      </Shell>,
      container,
    );

    const shellBrandSvg = container.querySelector('.brand-mark-svg');
    expect(shellBrandSvg).not.toBeNull();
    expect(shellBrandSvg?.innerHTML).toContain('#779985');
    expect(shellBrandSvg?.innerHTML).toContain('#85AD93');
    expect(shellBrandSvg?.innerHTML).toContain('#3F765A');
    expect(shellBrandSvg?.innerHTML).toContain('M47,27 C18,32');

    const navSvgs = container.querySelectorAll('.nav-list .nav-icon-svg');
    expect(navSvgs).toHaveLength(7);
    for (const svg of Array.from(navSvgs)) {
      expect(svg.getAttribute('viewBox')).toBe('0 0 24 24');
      expect(svg.getAttribute('stroke')).toBe('currentColor');
      expect(svg.getAttribute('stroke-width')).toBe('1.5');
      expect(svg.getAttribute('fill')).toBe('none');
      expect(svg.getAttribute('style')).toBeNull();
    }
    expect(container.querySelectorAll('.nav-seal')).toHaveLength(0);
    expect(container.textContent).not.toContain('Web 数字站');
    expect(container.textContent).not.toContain('自建部署实例');

    render(
      <LoginPage
        api={baseClientStub({})}
        theme="light"
        noticeMessage={null}
        onToggleTheme={() => {}}
        onLoginSuccess={async () => {}}
      />,
      container,
    );
    const loginBrandSvg = container.querySelector('.brand-mark-svg');
    expect(loginBrandSvg).not.toBeNull();
    expect(loginBrandSvg?.innerHTML).toContain('#779985');
    expect(loginBrandSvg?.innerHTML).toContain('M47,27 C18,32');
    expect(container.textContent).not.toContain('ADR-022');
    expect(container.textContent).not.toContain('Web 数字站');
    expect(container.textContent).not.toContain('浏览器设备标识');
  });

  it('closes Astra §3 BUG-147 boundaries: stale summary date isolation, strict weekly rule fail-closed/fallback, and occurrence-aligned early-end ranges', async () => {
    // 1) Invalid weekly rules MUST NOT expand to daily or emit "周undefined"
    const allInvalidWeekly: PlanItem = {
      id: 11,
      userId: 1,
      name: '无效星期规则',
      type: '工作',
      startTime: '23:00:00',
      endTime: '08:00:00',
      repeatRule: { type: 'weekly', weekdays: [true, '5', 0, 1.5, 8] as unknown as number[] },
      status: 1,
      version: 1,
    };
    const emptyWeekly: PlanItem = { ...allInvalidWeekly, id: 12, repeatRule: { type: 'weekly', weekdays: [] } };
    const nonArrayWeekly: PlanItem = {
      ...allInvalidWeekly,
      id: 13,
      repeatRule: { type: 'weekly', weekdays: '1,2' as unknown as number[] },
    };
    const explicitInvalidWithLegacyDays: PlanItem = {
      ...allInvalidWeekly,
      id: 14,
      repeatRule: { type: 'weekly', weekdays: [true] as unknown as number[], days: [2, 4] } as PlanItem['repeatRule'],
    };
    const omittedWeekdaysWithLegacyDays: PlanItem = {
      ...allInvalidWeekly,
      id: 140,
      repeatRule: { type: 'weekly', days: [2, 4] } as unknown as PlanItem['repeatRule'],
    };

    const sat0050 = new Date(2026, 10, 28, 0, 50); // Saturday
    expect(isPlanScheduledOnDate(allInvalidWeekly, '2026-11-28', '2026-11-28')).toBe(false);
    expect(isPlanScheduledOnDate(emptyWeekly, '2026-11-28', '2026-11-28')).toBe(false);
    expect(isPlanScheduledOnDate(nonArrayWeekly, '2026-11-28', '2026-11-28')).toBe(false);
    expect(isPlanScheduledOnDate(explicitInvalidWithLegacyDays, '2026-11-26', '2026-11-26')).toBe(false);
    expect(formatRepeatRule(allInvalidWeekly.repeatRule)).toBe('每周');
    expect(formatRepeatRule(explicitInvalidWithLegacyDays.repeatRule)).toBe('每周');
    expect(formatRepeatRule(allInvalidWeekly.repeatRule)).not.toContain('undefined');
    expect(
      evaluateTodayPlans([allInvalidWeekly, emptyWeekly, nonArrayWeekly, explicitInvalidWithLegacyDays], new Set(), sat0050, '2026-11-28'),
    ).toHaveLength(0);

    // Valid legacy days [2,4] takes over ONLY when canonical weekdays is omitted
    expect(formatRepeatRule(omittedWeekdaysWithLegacyDays.repeatRule)).toBe('每周 周二、周四');
    expect(isPlanScheduledOnDate(omittedWeekdaysWithLegacyDays, '2026-11-26', '2026-11-26')).toBe(true); // Thu
    expect(isPlanScheduledOnDate(omittedWeekdaysWithLegacyDays, '2026-11-28', '2026-11-28')).toBe(false); // Sat

    // 2) Early-ended cross-midnight occurrence parity
    const dailySleep: PlanItem = {
      id: 15,
      userId: 1,
      name: '睡觉',
      type: '休息',
      startTime: '23:00:00',
      endTime: '08:00:00',
      endedOccurrenceDate: '2026-11-27',
      repeatRule: { type: 'daily' },
      status: 1,
      version: 1,
    };
    const dailyAt0050EndedYesterday = evaluatePlanTodayStatus(dailySleep, new Set(), sat0050, '2026-11-28');
    expect(dailyAt0050EndedYesterday.status).toBe('upcoming');
    expect(dailyAt0050EndedYesterday.occurrenceDate).toBe('2026-11-28');
    expect(formatPlanTodayRange(dailyAt0050EndedYesterday)).toBe('23:00 – 次日 08:00');
    expect(buildZhixingBrief([dailyAt0050EndedYesterday], [])).toContain('下一项安排是「睡觉」（23:00–次日 08:00）');

    const fridayOnlyEndedYesterday: PlanItem = {
      ...dailySleep,
      id: 16,
      repeatRule: { type: 'weekly', weekdays: [5] },
    };
    const friEndedAt0050 = evaluatePlanTodayStatus(fridayOnlyEndedYesterday, new Set(), sat0050, '2026-11-28');
    expect(friEndedAt0050.status).toBe('ended');
    expect(friEndedAt0050.occurrenceDate).toBe('2026-11-27');
    expect(formatPlanTodayRange(friEndedAt0050)).toBe('昨日 23:00 – 08:00');

    const dailyEndedTodayAt1000 = evaluatePlanTodayStatus(
      { ...dailySleep, id: 17, endedOccurrenceDate: '2026-11-28' },
      new Set(),
      new Date(2026, 10, 28, 10, 0),
      '2026-11-28',
    );
    expect(dailyEndedTodayAt1000.status).toBe('ended');
    expect(formatPlanTodayRange(dailyEndedTodayAt1000)).toBe('23:00 – 次日 08:00');

    // 3) Stale Friday summary date + stale completions MUST NOT override Saturday 00:50 clock
    const fridayCrossMidnightPlan: PlanItem = {
      id: 18,
      userId: 1,
      name: '周五夜班',
      type: '工作',
      startTime: '23:00:00',
      endTime: '08:00:00',
      repeatRule: { type: 'weekly', weekdays: [5] }, // Friday only
      status: 1,
      version: 1,
    };
    const apiStub = baseClientStub({
      getToday: vi.fn().mockResolvedValue({
        date: '2026-11-27', // Stale Friday summary!
        executions: [{ id: 99, planId: 18, status: 1 }],
        unlockCount: 3,
        violationCount: 2,
      }),
      listPlans: vi.fn().mockResolvedValue([fridayCrossMidnightPlan]),
      listSchedules: vi.fn().mockResolvedValue([]),
      pullSyncMetadata: vi.fn(async () => ({ planTypes: [] })),
    });

    render(<TodayPage api={apiStub} me={null} now={sat0050} />, container);
    await flushUi();

    expect(container.textContent).toContain('2026 年 11 月 28 日');
    expect(container.textContent).toContain('正在进行「周五夜班」');
    expect(container.textContent).toContain('昨日 23:00 – 08:00');
    expect(container.textContent).toContain('0/1');
    expect(container.textContent).not.toContain('今日已达成');
    expect(container.textContent).not.toContain('提前解锁');

    // 4) Missing-date summary must also be rejected, and an out-of-order older loadAll response must NOT overwrite newer data
    const missingDateStub = baseClientStub({
      getToday: vi.fn().mockResolvedValue({
        date: undefined as unknown as string,
        executions: [{ id: 100, planId: 18, status: 1 }],
        unlockCount: 5,
        violationCount: 3,
      }),
      listPlans: vi.fn().mockResolvedValue([fridayCrossMidnightPlan]),
      listSchedules: vi.fn().mockResolvedValue([]),
      pullSyncMetadata: vi.fn(async () => ({ planTypes: [] })),
    });
    render(<TodayPage api={missingDateStub} me={null} now={sat0050} />, container);
    await flushUi();
    expect(container.textContent).toContain('0/1');
    expect(container.textContent).not.toContain('提前解锁');
    expect(container.textContent).not.toContain('分心记录');
    render(null, container);

    let resolveFirstToday!: (val: TodaySummary) => void;
    let todayCall = 0;
    const raceStub = baseClientStub({
      getToday: vi.fn().mockImplementation(() => {
        todayCall += 1;
        if (todayCall === 1) {
          return new Promise<TodaySummary>((resolve) => {
            resolveFirstToday = resolve;
          });
        }
        return Promise.resolve({
          date: '2026-11-28',
          executions: [],
          unlockCount: 4,
          violationCount: 0,
        });
      }),
      listPlans: vi.fn().mockResolvedValue([fridayCrossMidnightPlan]),
      listSchedules: vi.fn().mockResolvedValue([]),
      pullSyncMetadata: vi.fn(async () => ({ planTypes: [] })),
    });

    vi.useFakeTimers();
    try {
      vi.setSystemTime(new Date(2026, 10, 27, 23, 59, 50));
      render(<TodayPage api={raceStub} me={null} />, container);
      await vi.advanceTimersByTimeAsync(20); // flush mount effect -> fires 1st loadAll & arms tick timer
      await vi.advanceTimersByTimeAsync(12_000); // crosses midnight -> fires 2nd loadAll -> unlockCount=4
      await vi.advanceTimersByTimeAsync(20);
      expect(todayCall).toBe(2);
      expect(container.textContent).toContain('提前解锁4');

      // Late 1st response arrives with stale date and bogus stats -> must be discarded!
      resolveFirstToday({
        date: '2026-11-27',
        executions: [{ id: 1, planId: 18, deviceId: 1, planDate: '2026-11-27', status: 1 }],
        unlockCount: 0,
        violationCount: 9,
      });
      await vi.advanceTimersByTimeAsync(20);
      expect(container.textContent).toContain('提前解锁4');
      expect(container.textContent).not.toContain('分心记录');
      expect(container.textContent).not.toContain('今日已达成');
    } finally {
      vi.useRealTimers();
    }
  });

  it.each(['browser', 'throws'] as const)('requests today and omits distraction count from today readings when timezone detection is %s', async (mode) => {
    const getToday = vi.fn().mockResolvedValue({
      date: '2026-12-02', executions: [], violationCount: 2, unlockCount: 0,
    });
    const api = baseClientStub({
      getToday,
      listPlans: vi.fn().mockResolvedValue([]),
      listSchedules: vi.fn().mockResolvedValue([]),
      pullSyncMetadata: vi.fn().mockResolvedValue(null),
    });
    let tz = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
    const detectOptions = mode === 'throws'
      ? vi.spyOn(Intl.DateTimeFormat.prototype, 'resolvedOptions').mockImplementation(() => {
        throw new Error('Timezone unavailable');
      })
      : undefined;
    if (detectOptions) tz = 'UTC';

    try {
      render(<TodayPage api={api} me={null} now={new Date(2026, 11, 2, 12)} />, container);
      await flushUi();
    } finally {
      detectOptions?.mockRestore();
    }

    expect(getToday).toHaveBeenCalledExactlyOnceWith(tz);
    expect(container.querySelector('.today-readings')).toBeNull();
    expect(container.textContent).not.toContain('分心记录');
    expect(container.textContent).not.toContain('违规结束');
  });

  it('orders TodayPage with main stage -> inline today-only journal -> today.section and hides assistant.tool', async () => {
    const createJournal = vi.fn().mockResolvedValue({
      id: 99,
      userId: 1,
      entryDate: '2026-12-03',
      mood: '专注',
      tags: [],
      content: '重构了今日页直觉动线',
      status: 1,
      version: 1,
    });
    const api = baseClientStub({
      getToday: vi.fn().mockResolvedValue({
        date: '2026-12-03',
        violationCount: 0,
        unlockCount: 0,
        executions: [],
      }),
      listPlans: vi.fn().mockResolvedValue([]),
      listSchedules: vi.fn().mockResolvedValue([]),
      pullSyncMetadata: vi.fn().mockResolvedValue(null),
      listJournals: vi.fn().mockResolvedValue([
        {
          id: 1, userId: 1, entryDate: '2026-12-01', mood: '平静', tags: [], content: '前天的历史记录不应出现',
          status: 1, version: 1,
        },
      ]),
      createJournal,
    });

    render(<TodayPage api={api} me={null} now={new Date(2026, 11, 3, 18, 30)} />, container);
    await flushUi();

    expect(container.querySelector('.plugin-assistant')).toBeNull();
    expect(container.querySelector('.today-plugins-column')).not.toBeNull();
    expect(container.textContent).not.toContain('前天的历史记录不应出现');
    expect(container.textContent).not.toContain('查看全部');
    expect(container.querySelector('.today-journal-actions')?.textContent).toContain('全部记录');

    const children = [...(container.querySelector('.today-page')?.children ?? [])];
    const stageIdx = children.findIndex((el) => el.classList.contains('today-stage'));
    const journalIdx = children.findIndex((el) => el.classList.contains('today-journal-section'));
    expect(stageIdx).toBeGreaterThan(-1);
    expect(journalIdx).toBeGreaterThan(stageIdx);

    const moodBtn = [...container.querySelectorAll<HTMLButtonElement>('.today-mood-pill')]
      .find((b) => b.textContent === '专注')!;
    moodBtn.click();
    await flushUi();
    const textarea = container.querySelector<HTMLTextAreaElement>('.today-journal-textarea')!;
    textarea.value = '重构了今日页直觉动线';
    textarea.dispatchEvent(new Event('input', { bubbles: true }));
    await flushUi();
    const saveBtn = container.querySelector<HTMLButtonElement>('.today-journal-save-btn')!;
    saveBtn.click();
    await flushUi();

    expect(createJournal).toHaveBeenCalledWith({
      entryDate: '2026-12-03',
      mood: '专注',
      tags: [],
      content: '重构了今日页直觉动线',
    });
    expect(container.querySelector('.today-journal-note')?.textContent).toContain('重构了今日页直觉动线');
  });
});
