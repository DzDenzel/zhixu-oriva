import { render } from 'preact';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError, createApiClient, type ApiClient } from '../src/api/client';
import { InkDatePicker } from '../src/components/InkDatePicker';
import { JournalPage } from '../src/pages/JournalPage';
import { SchedulesPage } from '../src/pages/SchedulesPage';
import { TodayPage } from '../src/pages/TodayPage';
import type { JournalItem, ScheduleItem } from '../src/types';
import {
  buildScheduleUpsertPayload,
  emptyScheduleForm,
  scheduleFormFromItem,
  withScheduleDateRange,
  withScheduleField,
  withScheduleSingleDate,
} from '../src/utils/payloads';
import { resetSessionGuardForTest, writeSessionToken } from '../src/utils/session';
import { baseClientStub, flushUi, makeValidTestJwt, useTestContainer } from './viewTestHarness';

describe('Lunar InkDatePicker and SchedulesPage coordinates, repeatRule normalization, and 1409 UI conflicts', () => {
  const getContainer = useTestContainer();
  let container: HTMLDivElement;
  beforeEach(() => {
    container = getContainer();
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it('preserves mobile locationLat and locationLon when editing a schedule on SchedulesPage', async () => {
    const sched: ScheduleItem = {
      id: 21,
      userId: 1,
      title: '图书馆自习',
      startDate: '2026-11-30',
      endDate: '2026-11-30',
      startTime: '10:00:00',
      endTime: '12:00:00',
      allDay: false,
      location: '市图书馆',
      locationLat: 31.2304,
      locationLon: 121.4737,
      note: '带耳机',
      repeatRule: '{"type":"weekly","weekdays":[2,4]}',
      status: 1,
      version: 5,
    };
    const updateSchedule = vi.fn(async () => ({ ...sched, title: '图书馆深度阅读', version: 6 }));
    const api = baseClientStub({
      listSchedules: vi.fn(async () => [sched]),
      listPlans: vi.fn(async () => []),
      updateSchedule,
    });

    render(<SchedulesPage api={api} onNotify={() => {}} />, container);
    await flushUi();

    const editBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent === '编辑');
    editBtn?.click();
    await flushUi();

    expect(container.textContent).toContain('31.2304, 121.4737');

    const titleInput = container.querySelector('input[name="scheduleTitle"]') as HTMLInputElement;
    titleInput.value = '图书馆深度阅读';
    titleInput.dispatchEvent(new Event('input', { bubbles: true }));
    await flushUi();

    container.querySelector('form')?.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await flushUi();

    expect(updateSchedule).toHaveBeenCalledWith(
      21,
      5,
      expect.objectContaining({
        title: '图书馆深度阅读',
        locationLat: 31.2304,
        locationLon: 121.4737,
        repeatRule: '{"type":"weekly","weekdays":[2,4]}',
      }),
    );
  });

  it('renders real SchedulesPage UI -> edits legacy days weekly rule -> handles 1409 conflict -> sends canonical weekdays + latest server extensions on second PUT (R4 v1.4)', async () => {
    resetSessionGuardForTest();
    window.localStorage.clear();
    window.sessionStorage.clear();
    expect(writeSessionToken(makeValidTestJwt('sched-1409-ui'))).toBe(true);

    const initialSched: ScheduleItem = {
      id: 81,
      userId: 1,
      title: '周常研讨',
      startDate: '2026-12-01',
      endDate: '2026-12-01',
      startTime: '14:00:00',
      endTime: '15:30:00',
      allDay: false,
      location: '会议室A',
      locationLat: 31.2304,
      locationLon: 121.4737,
      repeatRule: JSON.stringify({
        type: 'weekly',
        days: [1, 3],
        interval: 2,
        customExt: 'mobile-v1',
      }),
      status: 1,
      version: 5,
    };
    const serverLatestSched: ScheduleItem = {
      ...initialSched,
      locationLat: 39.9042,
      locationLon: 116.4074,
      repeatRule: JSON.stringify({
        type: 'weekly',
        days: [1, 3],
        interval: 2,
        customExt: 'mobile-v2',
        skipHolidays: true,
      }),
      version: 6,
    };

    let getSchedulesCount = 0;
    const putCalls: Array<{ url: string; body: Record<string, unknown> }> = [];
    const fetchImpl = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? 'GET').toUpperCase();
      if (method === 'GET' && url === '/api/v1/schedules') {
        getSchedulesCount += 1;
        return new Response(
          JSON.stringify({
            code: 0,
            message: 'ok',
            data: [getSchedulesCount === 1 ? initialSched : serverLatestSched],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (method === 'GET' && url === '/api/v1/plans') {
        return new Response(JSON.stringify({ code: 0, message: 'ok', data: [] }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }
      if (method === 'PUT' && url.startsWith('/api/v1/schedules/81')) {
        const body = JSON.parse(String(init?.body ?? '{}')) as Record<string, unknown>;
        putCalls.push({ url, body });
        if (putCalls.length === 1) {
          return new Response(JSON.stringify({ code: 1409, message: '版本冲突', data: null }), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          });
        }
        return new Response(
          JSON.stringify({
            code: 0,
            message: 'ok',
            data: { ...serverLatestSched, ...body, version: 7 },
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      return new Response(JSON.stringify({ code: 1003, message: 'not found', data: null }), {
        status: 404,
        headers: { 'Content-Type': 'application/json' },
      });
    });

    const realApi = createApiClient({ fetchImpl: fetchImpl as unknown as typeof fetch });
    render(<SchedulesPage api={realApi} onNotify={() => {}} />, container);
    await flushUi();

    // 1) Open edit modal
    const editBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent === '编辑');
    expect(editBtn).toBeDefined();
    editBtn?.click();
    await flushUi();

    // 2) Switch repeat select to weekly -> toggle Friday (周五) so weekdays becomes [1, 3, 5]
    const repeatSelect = container.querySelector('select') as HTMLSelectElement;
    repeatSelect.value = 'weekly';
    repeatSelect.dispatchEvent(new Event('change', { bubbles: true }));
    await flushUi();

    const friBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent === '周五');
    expect(friBtn).toBeDefined();
    friBtn?.click();
    await flushUi();

    // 3) Submit form -> first PUT hits 1409 -> reloads serverLatestSched -> ConflictModal opens
    container.querySelector('form')?.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await flushUi();

    expect(putCalls).toHaveLength(1);
    expect(putCalls[0].url).toContain('baseVersion=5');
    expect(container.textContent).toContain('已在其他设备修改');

    // 4) Click overwrite button in ConflictModal -> triggers second PUT with baseVersion=6
    const overwriteBtn = Array.from(container.querySelectorAll('button')).find((b) =>
      b.textContent?.includes('继续保存我的草稿'),
    );
    expect(overwriteBtn).toBeDefined();
    overwriteBtn?.click();
    await flushUi();

    expect(putCalls).toHaveLength(2);
    expect(putCalls[1].url).toContain('baseVersion=6');
    const secondRule = JSON.parse(String(putCalls[1].body.repeatRule ?? '{}')) as Record<string, unknown>;
    expect(secondRule).toEqual({
      type: 'weekly',
      weekdays: [1, 3, 5],
      interval: 2,
      customExt: 'mobile-v2',
      skipHolidays: true,
    });
    expect('days' in secondRule).toBe(false);
    expect(putCalls[1].body.locationLat).toBe(39.9042);
    expect(putCalls[1].body.locationLon).toBe(116.4074);

    resetSessionGuardForTest();
  });

  it('normalizes legacy days to weekdays on both initial PUT and 1409 overwrite even when only title is edited (R4 v1.5)', async () => {
    resetSessionGuardForTest();
    window.localStorage.clear();
    window.sessionStorage.clear();
    expect(writeSessionToken(makeValidTestJwt('sched-title-only-ui'))).toBe(true);

    const initialSched: ScheduleItem = {
      id: 82,
      userId: 1,
      title: '遗留仅改标题',
      startDate: '2026-12-01',
      endDate: '2026-12-01',
      startTime: '09:00:00',
      endTime: '10:00:00',
      allDay: false,
      repeatRule: JSON.stringify({
        type: 'weekly',
        days: [2, 4],
        interval: 3,
        customExt: 'legacy-v1',
      }),
      status: 1,
      version: 2,
    };
    const serverLatestSched: ScheduleItem = {
      ...initialSched,
      repeatRule: JSON.stringify({
        type: 'weekly',
        days: [2, 5],
        interval: 4,
        customExt: 'mobile-v3',
        skipHolidays: true,
      }),
      version: 3,
    };

    let getCount = 0;
    const putCalls: Array<{ url: string; body: Record<string, unknown> }> = [];
    const fetchImpl = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? 'GET').toUpperCase();
      if (method === 'GET' && url === '/api/v1/schedules') {
        getCount += 1;
        return new Response(
          JSON.stringify({
            code: 0,
            message: 'ok',
            data: [getCount === 1 ? initialSched : serverLatestSched],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (method === 'GET' && url === '/api/v1/plans') {
        return new Response(JSON.stringify({ code: 0, message: 'ok', data: [] }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      }
      if (method === 'PUT' && url.startsWith('/api/v1/schedules/82')) {
        const body = JSON.parse(String(init?.body ?? '{}')) as Record<string, unknown>;
        putCalls.push({ url, body });
        if (putCalls.length === 1) {
          return new Response(JSON.stringify({ code: 1409, message: '版本冲突', data: null }), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          });
        }
        return new Response(
          JSON.stringify({
            code: 0,
            message: 'ok',
            data: { ...serverLatestSched, ...body, version: 4 },
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      return new Response(JSON.stringify({ code: 1003, message: 'not found', data: null }), {
        status: 404,
        headers: { 'Content-Type': 'application/json' },
      });
    });

    const realApi = createApiClient({ fetchImpl: fetchImpl as unknown as typeof fetch });
    render(<SchedulesPage api={realApi} onNotify={() => {}} />, container);
    await flushUi();

    const editBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent === '编辑');
    expect(editBtn).toBeDefined();
    editBtn?.click();
    await flushUi();

    // Edit ONLY the title input; do NOT touch repeatRule controls
    const titleInput = container.querySelector('form input[type="text"]') as HTMLInputElement;
    expect(titleInput).not.toBeNull();
    titleInput.value = '仅修改标题后保存';
    titleInput.dispatchEvent(new Event('input', { bubbles: true }));
    await flushUi();

    container.querySelector('form')?.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await flushUi();

    expect(putCalls).toHaveLength(1);
    const firstRule = JSON.parse(String(putCalls[0].body.repeatRule ?? '{}')) as Record<string, unknown>;
    expect(firstRule).toEqual({
      type: 'weekly',
      weekdays: [2, 4],
      interval: 3,
      customExt: 'legacy-v1',
    });
    expect('days' in firstRule).toBe(false);

    const overwriteBtn = Array.from(container.querySelectorAll('button')).find((b) =>
      b.textContent?.includes('继续保存我的草稿'),
    );
    expect(overwriteBtn).toBeDefined();
    overwriteBtn?.click();
    await flushUi();

    expect(putCalls).toHaveLength(2);
    expect(putCalls[1].url).toContain('baseVersion=3');
    expect(putCalls[1].body.title).toBe('仅修改标题后保存');
    const secondRule = JSON.parse(String(putCalls[1].body.repeatRule ?? '{}')) as Record<string, unknown>;
    expect(secondRule).toEqual({
      type: 'weekly',
      weekdays: [2, 5],
      interval: 4,
      customExt: 'mobile-v3',
      skipHolidays: true,
    });
    expect('days' in secondRule).toBe(false);

    resetSessionGuardForTest();
  });

  it('rejects non-integer boolean weekdays [true] and falls back to valid legacy days [2, 4] on clean/preserve save (R4 v1.6)', () => {
    const legacyMixed: ScheduleItem = {
      id: 83,
      userId: 1,
      title: '布尔干扰旧日程',
      startDate: '2026-12-01',
      endDate: '2026-12-01',
      startTime: '09:00:00',
      endTime: '10:00:00',
      allDay: false,
      repeatRule: JSON.stringify({
        type: 'weekly',
        weekdays: [true, '3', 1.5],
        days: [2, 4],
        interval: 2,
        customExt: 'strict-int',
      }),
      status: 1,
      version: 1,
    };

    const form = scheduleFormFromItem(legacyMixed);
    expect(form.repeatWeekdays).toEqual([2, 4]);

    const onlyTitleEdited = withScheduleField(form, 'title', '新标题');
    const cleanSave = buildScheduleUpsertPayload(onlyTitleEdited);
    expect(JSON.parse(cleanSave.repeatRule ?? '{}')).toEqual({
      type: 'weekly',
      weekdays: [2, 4],
      interval: 2,
      customExt: 'strict-int',
    });

    const serverLatest: ScheduleItem = {
      ...legacyMixed,
      repeatRule: JSON.stringify({
        type: 'weekly',
        weekdays: [false, 9],
        days: [2, 4],
        skipHolidays: true,
      }),
      version: 2,
    };
    const conflictRetry = buildScheduleUpsertPayload(onlyTitleEdited, serverLatest);
    expect(JSON.parse(conflictRetry.repeatRule ?? '{}')).toEqual({
      type: 'weekly',
      weekdays: [2, 4],
      skipHolidays: true,
    });
  });

  it('renders InkDatePicker with lunar labels, 休/班 badges, zero inline style, and TodayPage lunar masthead (CHANGE-074 §4)', async () => {
    const onChange = vi.fn();
    render(
      <InkDatePicker
        mode="single"
        label="测试日期"
        value="2026-02-17"
        todayDate="2026-02-17"
        onChange={onChange}
      />,
      container,
    );
    await flushUi();

    const trigger = container.querySelector<HTMLButtonElement>('.ink-date-trigger')!;
    expect(trigger.textContent).toContain('2026-02-17');
    expect(trigger.textContent).toContain('正月初一 · 春节');
    expect(trigger.textContent).toContain('休');
    trigger.click();
    await flushUi();

    const dialog = container.querySelector('.ink-calendar-panel')!;
    expect(dialog.textContent).toContain('2026 年 2 月');
    expect(dialog.textContent).toContain('丙午马年');
    expect(dialog.querySelector('[data-date="2026-02-16"]')?.textContent).toContain('除夕');
    expect(dialog.querySelector('[data-date="2026-02-17"]')?.textContent).toContain('春节');
    expect(dialog.querySelector('[data-date="2026-02-14"] .ink-cal-badge.is-workday')?.textContent).toBe('班');
    expect(dialog.querySelector('[data-date="2026-02-17"] .ink-cal-badge.is-holiday')?.textContent).toBe('休');
    expect(container.querySelectorAll('[style]')).toHaveLength(0);

    dialog.querySelector<HTMLButtonElement>('[data-date="2026-02-18"]')?.click();
    await flushUi();
    expect(onChange).toHaveBeenCalledWith('2026-02-18');

    // TodayPage displays light lunar + festival + statutory badge on 2026-10-01
    render(null, container);
    const api = baseClientStub({
      getToday: vi.fn().mockResolvedValue({ date: '2026-10-01', executions: [], violationCount: 0, unlockCount: 0 }),
      listPlans: vi.fn().mockResolvedValue([]),
      listSchedules: vi.fn().mockResolvedValue([]),
      pullSyncMetadata: vi.fn().mockResolvedValue(null),
    });
    render(<TodayPage api={api} me={null} now={new Date(2026, 9, 1, 10, 0)} />, container);
    await flushUi();
    expect(container.textContent).toContain('2026 年 10 月 1 日');
    expect(container.textContent).toContain('农历八月廿一 · 国庆节');
    expect(container.querySelector('.ink-cal-inline-badge.is-holiday')?.textContent).toBe('休');
  });

  it('supports JournalPage InkDatePicker single date selection and range filtering without injecting SVG elements (CHANGE-074 §4)', async () => {
    const entries: JournalItem[] = [
      { id: 1, userId: 1, entryDate: '2026-12-01', mood: '平静', tags: [], content: '十二月初一随笔', status: 1, version: 1 },
      { id: 2, userId: 1, entryDate: '2026-12-10', mood: '专注', tags: [], content: '十二月中旬复盘', status: 1, version: 1 },
    ];
    const api = baseClientStub({
      listJournals: vi.fn().mockResolvedValue(entries),
    });

    render(<JournalPage api={api} onNotify={vi.fn()} />, container);
    await flushUi();

    expect(container.querySelectorAll('svg')).toHaveLength(0);
    expect(container.textContent).toContain('十二月初一随笔');
    expect(container.textContent).toContain('十二月中旬复盘');

    // Open range filter picker -> select 2026-12-01 to 2026-12-05 -> only entry 1 remains
    const filterTrigger = container.querySelector<HTMLButtonElement>('#journal-filter-range')!;
    filterTrigger.click();
    await flushUi();
    container.querySelector<HTMLButtonElement>('[data-date="2026-12-01"]')?.click();
    await flushUi();
    expect(container.textContent).toContain('十二月中旬复盘');
    container.querySelector<HTMLButtonElement>('[data-date="2026-12-05"]')?.click();
    await flushUi();

    expect(container.textContent).toContain('十二月初一随笔');
    expect(container.textContent).not.toContain('十二月中旬复盘');

    // Clear filter restores both entries
    container.querySelector<HTMLButtonElement>('.ink-date-clear-btn')?.click();
    await flushUi();
    expect(container.textContent).toContain('十二月中旬复盘');
  });

  it.each([
    ['1901-01-01', '1900-12-31'],
    ['2100-12-31', '2101-01-01'],
  ])('renders Gregorian-only padding next to %s as disabled (%s)', async (value, padding) => {
    const onChange = vi.fn();
    render(<InkDatePicker mode="single" value={` ${value} `} onChange={onChange} defaultOpen />, container);
    await flushUi();

    const cell = container.querySelector<HTMLButtonElement>(`[data-date="${padding}"]`)!;
    expect(cell.disabled).toBe(true);
    expect(cell.querySelector('.ink-cal-day')?.textContent).toBe(String(Number(padding.slice(-2))));
    expect(cell.querySelector('.ink-cal-lunar')?.textContent).toBe('');
    cell.click();
    expect(onChange).not.toHaveBeenCalled();

    const valid = container.querySelector<HTMLButtonElement>(`[data-date="${value}"]`)!;
    expect(valid.getAttribute('aria-pressed')).toBe('true');
    expect(valid.disabled).toBe(false);
    valid.click();
    expect(onChange).toHaveBeenCalledWith(value);
  });

  it('keeps the committed range on Escape or collapse and returns focus to the trigger', async () => {
    const onRangeChange = vi.fn();
    render(
      <InkDatePicker
        mode="range"
        startDate="2026-12-02"
        endDate="2026-12-05"
        onRangeChange={onRangeChange}
        defaultOpen
      />,
      container,
    );
    await flushUi();
    const trigger = container.querySelector<HTMLButtonElement>('.ink-date-trigger')!;
    const choose = (date: string) => {
      const cell = container.querySelector<HTMLButtonElement>(`[data-date="${date}"]`)!;
      cell.focus();
      cell.click();
    };
    for (const dismiss of ['Escape', '收起']) {
      choose('2026-12-12');
      await flushUi();
      expect(container.querySelector('.ink-calendar-range-hint')?.textContent).toContain('2026-12-12');
      expect(onRangeChange).not.toHaveBeenCalled();

      if (dismiss === 'Escape') {
        document.activeElement?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
      } else {
        Array.from(container.querySelectorAll('button')).find((b) => b.textContent === dismiss)!.click();
      }
      await flushUi();
      expect(document.activeElement).toBe(trigger);
      expect(container.querySelector('.ink-calendar-panel')).toBeNull();
      expect(trigger.textContent).toContain('2026-12-02 ~ 2026-12-05');
      trigger.click();
      await flushUi();
      expect(container.querySelector('.ink-calendar-range-hint')).toBeNull();
    }

    choose('2026-12-12');
    await flushUi();
    choose('2026-12-10');
    expect(onRangeChange).toHaveBeenCalledExactlyOnceWith('2026-12-10', '2026-12-12');
  });

  const originalSchedule: ScheduleItem = {
    id: 204,
    userId: 1,
    title: '原日程',
    startDate: '2026-12-02',
    endDate: '2026-12-05',
    allDay: false,
    startTime: '08:03:17',
    endTime: '18:44:43',
    status: 1,
    version: 5,
  };
  const latestSchedule: ScheduleItem = {
    ...originalSchedule,
    startDate: '2026-11-30',
    endDate: '2026-12-01',
    startTime: '09:12:13',
    endTime: '17:34:56',
    version: 6,
  };

  it('marks both dates dirty when either date changes and clears both when the range is restored', () => {
    const form = scheduleFormFromItem(originalSchedule);
    const single = withScheduleSingleDate(form, '2026-12-02');
    expect(single.dirtyFields).toEqual(new Set(['startDate', 'endDate']));

    const range = withScheduleDateRange(form, '2026-12-03', '2026-12-05');
    expect(range.dirtyFields).toEqual(new Set(['startDate', 'endDate']));
    expect(buildScheduleUpsertPayload(range, latestSchedule)).toMatchObject({
      startDate: '2026-12-03',
      endDate: '2026-12-05',
    });

    const renamed = withScheduleField(range, 'title', '已改标题', 'title');
    const restored = withScheduleDateRange(renamed, originalSchedule.startDate, originalSchedule.endDate);
    expect(restored.dirtyFields).toEqual(new Set(['title']));
    expect(buildScheduleUpsertPayload(restored, latestSchedule)).toMatchObject({
      title: '已改标题',
      startDate: latestSchedule.startDate,
      endDate: latestSchedule.endDate,
    });
  });

  it.each([
    { edit: 'single date', chooseSingle: true, retryStart: '2026-12-02', retryEnd: '2026-12-02' },
    { edit: 'title only', chooseSingle: false, retryStart: '2026-11-30', retryEnd: '2026-12-01' },
  ])('retries a 1409 conflict after changing $edit with the latest version and unedited times', async ({
    chooseSingle, retryStart, retryEnd,
  }) => {
    vi.setSystemTime(new Date(2026, 10, 29, 12));
    const updateSchedule = vi.fn<ApiClient['updateSchedule']>()
      .mockRejectedValueOnce(new ApiError(1409, '版本冲突'))
      .mockResolvedValue(latestSchedule);
    const api = baseClientStub({
      listSchedules: vi.fn().mockResolvedValueOnce([originalSchedule]).mockResolvedValue([latestSchedule]),
      listPlans: vi.fn().mockResolvedValue([]),
      updateSchedule,
    });
    render(<SchedulesPage api={api} onNotify={vi.fn()} />, container);
    await flushUi();

    Array.from(container.querySelectorAll('button')).find((b) => b.textContent === '编辑')!.click();
    await flushUi();
    if (chooseSingle) {
      Array.from(container.querySelectorAll('[role="tab"]')).find((b) => b.textContent === '单日')!
        .dispatchEvent(new MouseEvent('click', { bubbles: true }));
    } else {
      const title = container.querySelector<HTMLInputElement>('input[name="scheduleTitle"]')!;
      title.value = '已改标题';
      title.dispatchEvent(new Event('input', { bubbles: true }));
    }
    await flushUi();
    container.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await flushUi();

    const title = chooseSingle ? originalSchedule.title : '已改标题';
    expect(updateSchedule).toHaveBeenCalledTimes(1);
    expect(updateSchedule).toHaveBeenNthCalledWith(1, originalSchedule.id, originalSchedule.version,
      expect.objectContaining({
        title,
        startDate: originalSchedule.startDate,
        endDate: chooseSingle ? originalSchedule.startDate : originalSchedule.endDate,
        startTime: originalSchedule.startTime,
        endTime: originalSchedule.endTime,
      }),
    );
    const dateRow = Array.from(container.querySelectorAll('.diff-table tbody tr'))
      .find((row) => row.querySelector('th')?.textContent === '日期');
    expect(dateRow?.querySelector('td')?.textContent).toBe(
      chooseSingle ? '2026-12-02 ~ 2026-12-02' : '（未修改，将保留最新日期）',
    );

    Array.from(container.querySelectorAll('button'))
      .find((b) => b.textContent === '继续保存我的草稿')!.click();
    await flushUi();

    expect(updateSchedule).toHaveBeenCalledTimes(2);
    expect(updateSchedule).toHaveBeenNthCalledWith(2, originalSchedule.id, latestSchedule.version,
      expect.objectContaining({
        title,
        startDate: retryStart,
        endDate: retryEnd,
        allDay: false,
        startTime: latestSchedule.startTime,
        endTime: latestSchedule.endTime,
      }),
    );
  });

  it('supports single-day all-day schedule creation without time inputs and multi-day lunar range picking (CHANGE-074 §5)', async () => {
    // Unit-level helper checks
    const baseNew = emptyScheduleForm();
    expect(baseNew.allDay).toBe(true);
    const singlePicked = withScheduleSingleDate(baseNew, '2026-12-22');
    expect(singlePicked.startDate).toBe('2026-12-22');
    expect(singlePicked.endDate).toBe('2026-12-22');
    const reversedRange = withScheduleDateRange(singlePicked, '2026-12-25', '2026-12-20');
    expect(reversedRange.startDate).toBe('2026-12-25');
    expect(reversedRange.endDate).toBe('2026-12-25');

    const createSchedule = vi.fn(async (payload) => ({
      id: 200,
      userId: 1,
      status: 1,
      version: 1,
      ...payload,
    }));
    const api = baseClientStub({
      listSchedules: vi.fn().mockResolvedValue([]),
      listPlans: vi.fn().mockResolvedValue([]),
      createSchedule,
    });

    render(<SchedulesPage api={api} onNotify={vi.fn()} />, container);
    await flushUi();

    // 1) Open new schedule modal -> defaults to single day + allDay (no time inputs!)
    Array.from(container.querySelectorAll('button'))
      .find((b) => b.textContent?.includes('+ 新建日程'))!
      .click();
    await flushUi();

    expect(container.querySelectorAll('input[type="time"]')).toHaveLength(0);
    const allDayCheckbox = container.querySelector<HTMLInputElement>('input[name="scheduleAllDay"]')!;
    expect(allDayCheckbox.checked).toBe(true);

    // Fill title and pick single date 2026-12-22 (冬至) via InkDatePicker
    const titleInput = container.querySelector<HTMLInputElement>('input[name="scheduleTitle"]')!;
    titleInput.value = '冬至家宴';
    titleInput.dispatchEvent(new Event('input', { bubbles: true }));

    container.querySelector<HTMLButtonElement>('#schedule-single-date')!.click();
    await flushUi();
    expect(container.querySelector('[data-date="2026-12-22"]')?.textContent).toContain('冬至');
    container.querySelector<HTMLButtonElement>('[data-date="2026-12-22"]')!.click();
    await flushUi();

    // Submit directly without setting any time -> startDate === endDate === '2026-12-22', allDay: true, startTime/endTime: null
    container.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await flushUi();

    expect(createSchedule).toHaveBeenCalledTimes(1);
    expect(createSchedule).toHaveBeenLastCalledWith(
      expect.objectContaining({
        title: '冬至家宴',
        startDate: '2026-12-22',
        endDate: '2026-12-22',
        allDay: true,
        startTime: null,
        endTime: null,
      }),
    );

    // 2) Re-open modal -> switch to multi-day mode, pick range 2026-12-10 ~ 2026-12-12, toggle allDay off/on
    Array.from(container.querySelectorAll('button'))
      .find((b) => b.textContent?.includes('+ 新建日程'))!
      .click();
    await flushUi();

    const multiTab = Array.from(container.querySelectorAll<HTMLButtonElement>('[role="tab"]')).find(
      (b) => b.textContent === '多日跨天',
    )!;
    multiTab.click();
    await flushUi();

    container.querySelector<HTMLButtonElement>('#schedule-range-date')!.click();
    await flushUi();
    container.querySelector<HTMLButtonElement>('[data-date="2026-12-10"]')!.click();
    await flushUi();
    container.querySelector<HTMLButtonElement>('[data-date="2026-12-12"]')!.click();
    await flushUi();
    expect(container.querySelector('#schedule-range-date')?.textContent).toContain('2026-12-10 ~ 2026-12-12');
    expect(container.querySelector('#schedule-range-date')?.textContent).toContain('共 3 天');

    // Toggle allDay off -> time inputs appear; toggle back on -> time inputs vanish again
    const allDayBox2 = container.querySelector<HTMLInputElement>('input[name="scheduleAllDay"]')!;
    allDayBox2.checked = false;
    allDayBox2.dispatchEvent(new Event('change', { bubbles: true }));
    await flushUi();
    expect(container.querySelectorAll('input[type="time"]')).toHaveLength(2);

    allDayBox2.checked = true;
    allDayBox2.dispatchEvent(new Event('change', { bubbles: true }));
    await flushUi();
    expect(container.querySelectorAll('input[type="time"]')).toHaveLength(0);

    // Submit multi-day all-day schedule
    const titleInput2 = container.querySelector<HTMLInputElement>('input[name="scheduleTitle"]')!;
    titleInput2.value = '年度复盘出差';
    titleInput2.dispatchEvent(new Event('input', { bubbles: true }));
    await flushUi();
    container.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await flushUi();

    expect(createSchedule).toHaveBeenCalledTimes(2);
    expect(createSchedule).toHaveBeenLastCalledWith(
      expect.objectContaining({
        title: '年度复盘出差',
        startDate: '2026-12-10',
        endDate: '2026-12-12',
        allDay: true,
        startTime: null,
        endTime: null,
      }),
    );
  });
});
