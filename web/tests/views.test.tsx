import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { render } from 'preact';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../src/App';
import { ApiError, createApiClient, type ApiClient } from '../src/api/client';
import { InkDatePicker } from '../src/components/InkDatePicker';
import { Shell } from '../src/components/Shell';
import { DevicesPage } from '../src/pages/DevicesPage';
import { JournalPage } from '../src/pages/JournalPage';
import { LoginPage } from '../src/pages/LoginPage';
import { PlansPage } from '../src/pages/PlansPage';
import { RhythmPage } from '../src/pages/RhythmPage';
import { SchedulesPage } from '../src/pages/SchedulesPage';
import { TodayPage } from '../src/pages/TodayPage';
import type { JournalItem, MeResponse, PlanItem, RhythmSummary, ScheduleItem, StrategyItem, TodaySummary } from '../src/types';
import {
  buildZhixingBrief,
  evaluatePlanTodayStatus,
  evaluateTodayPlans,
  formatPlanTodayRange,
  formatRepeatRule,
  isPlanScheduledOnDate,
} from '../src/utils/format';
import {
  buildPlanUpsertPayload,
  buildScheduleUpsertPayload,
  buildStrategyUpsertPayload,
  emptyScheduleForm,
  planFormFromItem,
  scheduleFormFromItem,
  withPlanField,
  withScheduleDateRange,
  withScheduleField,
  withScheduleSingleDate,
} from '../src/utils/payloads';
import { resetSessionGuardForTest, writeSessionToken } from '../src/utils/session';

function makeValidTestJwt(sub = 'view-u'): string {
  const encodeB64Url = (raw: string) =>
    btoa(raw).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  const exp = Math.floor(Date.now() / 1000) + 3600;
  return `${encodeB64Url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }))}.${encodeB64Url(JSON.stringify({ sub, exp }))}.${encodeB64Url(`viewsig:${sub}`)}`;
}

async function flushUi(): Promise<void> {
  await Promise.resolve();
  await new Promise((resolve) => setTimeout(resolve, 25));
  await Promise.resolve();
  await new Promise((resolve) => setTimeout(resolve, 25));
}

function baseClientStub(overrides: Partial<ApiClient>): ApiClient {
  return {
    getSessionGeneration: () => 1,
    isGenerationCurrent: () => true,
    ...overrides,
  } as unknown as ApiClient;
}

describe('B6 & B7 payload fidelity: custom dates, multi-weekday, strategy 1409 & schedule coordinate conflict merge', () => {
  it('preserves plan custom dates on ordinary rename and merges only dirty fields on 1409 overwrite', () => {
    const plan: PlanItem = {
      id: 1,
      userId: 1,
      clientId: 'cli-1',
      name: '备考冲刺',
      type: '学习',
      startTime: '08:00:00',
      endTime: '10:00:00',
      repeatRule: { type: 'custom', dates: ['2026-12-01', '2026-12-03'] },
      color: 'study',
      icon: 'book',
      remindAdvanceMin: 15,
      status: 1,
      version: 2,
    };

    const form = withPlanField(planFormFromItem(plan), 'name', '备考冲刺（改名）', 'name');
    const normalPayload = buildPlanUpsertPayload(form);
    expect(normalPayload.name).toBe('备考冲刺（改名）');
    expect(normalPayload.repeatRule).toEqual({
      type: 'custom',
      dates: ['2026-12-01', '2026-12-03'],
    });

    // Server concurrently updated custom dates and startTime on mobile -> 1409 overwrite MUST keep server's newer dates & startTime!
    const serverLatest: PlanItem = {
      ...plan,
      startTime: '07:30:00',
      repeatRule: { type: 'custom', dates: ['2026-12-01', '2026-12-03', '2026-12-05'] },
      version: 3,
    };
    const mergedPayload = buildPlanUpsertPayload(form, serverLatest);
    expect(mergedPayload.name).toBe('备考冲刺（改名）');
    expect(mergedPayload.startTime).toBe('07:30:00');
    expect(mergedPayload.repeatRule).toEqual({
      type: 'custom',
      dates: ['2026-12-01', '2026-12-03', '2026-12-05'],
    });
  });

  it('takes latest blacklistApps/whitelistApps from 1409 strategy snapshot instead of stale state (B6)', () => {
    const latestServerStrategy: StrategyItem = {
      id: 5,
      planId: 10,
      blacklistApps: [
        { packageName: 'com.game.a', appName: 'A' },
        { packageName: 'com.video.b', appName: 'B' },
      ],
      whitelistApps: [{ packageName: 'com.notes.c', appName: 'C' }],
      autoDnd: false,
      notifySilence: true,
      version: 7,
    };

    const { payload, baseVersion } = buildStrategyUpsertPayload(latestServerStrategy, {
      autoDnd: true,
      notifySilence: false,
    });
    expect(baseVersion).toBe(7);
    expect(payload.autoDnd).toBe(true);
    expect(payload.notifySilence).toBe(false);
    expect(payload.blacklistApps).toEqual(latestServerStrategy.blacklistApps);
    expect(payload.whitelistApps).toEqual(latestServerStrategy.whitelistApps);
  });

  it('preserves multi-weekday schedule repeatRule and concurrent mobile coordinates on 1409 overwrite (B7)', () => {
    const original: ScheduleItem = {
      id: 21,
      userId: 1,
      title: '健身课',
      startDate: '2026-11-30',
      endDate: '2026-11-30',
      startTime: '18:00:00',
      endTime: '19:00:00',
      allDay: false,
      location: '旧馆',
      locationLat: 31.2304,
      locationLon: 121.4737,
      repeatRule: '{"type":"weekly","weekdays":[1,3,5]}',
      status: 1,
      version: 4,
    };

    const renamedForm = withScheduleField(scheduleFormFromItem(original), 'title', '力量训练', 'title');
    const normalPayload = buildScheduleUpsertPayload(renamedForm);
    expect(normalPayload.repeatRule).toBe('{"type":"weekly","weekdays":[1,3,5]}');
    expect(normalPayload.locationLat).toBe(31.2304);
    expect(normalPayload.locationLon).toBe(121.4737);

    // Mobile updated coordinates to new gym -> 1409 overwrite must preserve mobile's new coordinates!
    const serverLatest: ScheduleItem = {
      ...original,
      location: '新馆',
      locationLat: 39.9042,
      locationLon: 116.4074,
      repeatRule: '{"type":"weekly","weekdays":[1,3,5,6]}',
      version: 5,
    };
    const merged = buildScheduleUpsertPayload(renamedForm, serverLatest);
    expect(merged.title).toBe('力量训练');
    expect(merged.location).toBe('新馆');
    expect(merged.locationLat).toBe(39.9042);
    expect(merged.locationLon).toBe(116.4074);
    expect(merged.repeatRule).toBe('{"type":"weekly","weekdays":[1,3,5,6]}');

    // Explicit clear coords still clears on overwrite
    const clearedForm = withScheduleField(renamedForm, 'coordsCleared', true, 'coordsCleared');
    const mergedCleared = buildScheduleUpsertPayload(clearedForm, serverLatest);
    expect(mergedCleared.locationLat).toBeNull();
    expect(mergedCleared.locationLon).toBeNull();
  });

  it('preserves HH:mm:ss seconds, remindAdvanceMin=null, tzId=null on ordinary edit, and clears repeatRule dirty bit when reverted to preserve (R4)', () => {
    const planWithSecondsAndNullRemind: PlanItem = {
      id: 31,
      userId: 1,
      name: '晨间冥想',
      type: '习惯',
      startTime: '06:45:30',
      endTime: '07:15:45',
      repeatRule: { type: 'custom', dates: ['2026-12-01', '2026-12-03'] },
      remindAdvanceMin: null,
      status: 1,
      version: 2,
    };

    // Rename only -> must preserve exact seconds and remindAdvanceMin=null (not coerce to 15!)
    let planForm = withPlanField(planFormFromItem(planWithSecondsAndNullRemind), 'name', '晨间正念', 'name');
    const ordinaryPlanPayload = buildPlanUpsertPayload(planForm);
    expect(ordinaryPlanPayload.startTime).toBe('06:45:30');
    expect(ordinaryPlanPayload.endTime).toBe('07:15:45');
    expect(ordinaryPlanPayload.remindAdvanceMin).toBeNull();

    // Switch custom -> daily -> back to preserve-custom MUST clear 'repeatRule' dirty bit
    planForm = withPlanField(planForm, 'repeatType', 'daily', 'repeatRule');
    expect(planForm.dirtyFields.has('repeatRule')).toBe(true);
    planForm = withPlanField(planForm, 'repeatType', 'preserve-custom', 'repeatRule');
    expect(planForm.dirtyFields.has('repeatRule')).toBe(false);

    // On 1409 overwrite, serverLatest custom dates & remindAdvanceMin=null MUST be preserved
    const serverPlanLatest: PlanItem = {
      ...planWithSecondsAndNullRemind,
      repeatRule: { type: 'custom', dates: ['2026-12-01', '2026-12-03', '2026-12-09'] },
      remindAdvanceMin: null,
      version: 3,
    };
    const mergedPlan = buildPlanUpsertPayload(planForm, serverPlanLatest);
    expect(mergedPlan.repeatRule).toEqual({
      type: 'custom',
      dates: ['2026-12-01', '2026-12-03', '2026-12-09'],
    });
    expect(mergedPlan.remindAdvanceMin).toBeNull();
    expect(mergedPlan.startTime).toBe('06:45:30');

    // Schedule with seconds & tzId: null
    const schedWithSecondsAndNullTz: ScheduleItem = {
      id: 41,
      userId: 1,
      title: '团队周会',
      startDate: '2026-12-01',
      endDate: '2026-12-01',
      startTime: '14:05:30',
      endTime: '15:10:45',
      allDay: false,
      repeatRule: '{"type":"weekly","weekdays":[1,3,5]}',
      tzId: null,
      status: 1,
      version: 1,
    };

    let schedForm = withScheduleField(scheduleFormFromItem(schedWithSecondsAndNullTz), 'title', '产品周会', 'title');
    const ordinarySchedPayload = buildScheduleUpsertPayload(schedForm);
    expect(ordinarySchedPayload.startTime).toBe('14:05:30');
    expect(ordinarySchedPayload.endTime).toBe('15:10:45');
    expect(ordinarySchedPayload.tzId).toBeNull();

    // Switch preserve -> daily -> back to preserve MUST clear 'repeatRule' dirty bit
    schedForm = withScheduleField(schedForm, 'repeatMode', 'daily', 'repeatRule');
    expect(schedForm.dirtyFields.has('repeatRule')).toBe(true);
    schedForm = withScheduleField(schedForm, 'repeatMode', 'preserve', 'repeatRule');
    expect(schedForm.dirtyFields.has('repeatRule')).toBe(false);

    const serverSchedLatest: ScheduleItem = {
      ...schedWithSecondsAndNullTz,
      repeatRule: '{"type":"weekly","weekdays":[1,3,5,6]}',
      tzId: null,
      version: 2,
    };
    const mergedSched = buildScheduleUpsertPayload(schedForm, serverSchedLatest);
    expect(mergedSched.repeatRule).toBe('{"type":"weekly","weekdays":[1,3,5,6]}');
    expect(mergedSched.tzId).toBeNull();
    expect(mergedSched.startTime).toBe('14:05:30');
    expect(mergedSched.endTime).toBe('15:10:45');
  });

  it('compares schedule repeatRule semantically (ignoring whitespace/key order/extra backend fields) and preserves server times when both sides switch allDay->timed on 1409 (R4 v1.2)', () => {
    // 1) Non-canonical whitespace, reversed key order, unsorted weekdays, and extra backend field
    const nonCanonicalRule = '{  "weekdays" : [ 5, 1, 3 ],  "type" : "weekly",  "interval" : 2  }';
    const schedWithNonCanonical: ScheduleItem = {
      id: 51,
      userId: 1,
      title: '英语口语',
      startDate: '2026-12-01',
      endDate: '2026-12-01',
      startTime: '08:00:00',
      endTime: '09:00:00',
      allDay: false,
      repeatRule: nonCanonicalRule,
      status: 1,
      version: 3,
    };

    let form = scheduleFormFromItem(schedWithNonCanonical);
    // Change to daily (dirty), then pick weekly (with parsed [1, 3, 5], semantically identical to original!)
    form = withScheduleField(form, 'repeatMode', 'daily', 'repeatRule');
    expect(form.dirtyFields.has('repeatRule')).toBe(true);
    form = withScheduleField(form, 'repeatMode', 'weekly', 'repeatRule');
    // Semantic match MUST clear repeatRule dirty bit!
    expect(form.dirtyFields.has('repeatRule')).toBe(false);

    // Ordinary save preserves exact original JSON (including whitespace, key order, and unexposed interval=2)
    expect(buildScheduleUpsertPayload(form).repeatRule).toBe(nonCanonicalRule);

    // 1409 overwrite MUST keep server's concurrently updated repeatRule instead of overwriting with local!
    const serverUpdatedRule: ScheduleItem = {
      ...schedWithNonCanonical,
      repeatRule: '{"type":"weekly","weekdays":[1,3,5,6],"interval":2}',
      version: 4,
    };
    expect(buildScheduleUpsertPayload(form, serverUpdatedRule).repeatRule).toBe(
      '{"type":"weekly","weekdays":[1,3,5,6],"interval":2}',
    );

    // 2) Both Web and Mobile switch an allDay=true schedule to timed (allDay=false); only Mobile edits startTime/endTime
    const allDayOrig: ScheduleItem = {
      id: 52,
      userId: 1,
      title: '季度复盘',
      startDate: '2026-12-05',
      endDate: '2026-12-05',
      startTime: null,
      endTime: null,
      allDay: true,
      status: 1,
      version: 1,
    };
    const webSwitchedOnlyAllDay = withScheduleField(scheduleFormFromItem(allDayOrig), 'allDay', false, 'allDay');
    expect(webSwitchedOnlyAllDay.dirtyFields.has('allDay')).toBe(true);
    expect(webSwitchedOnlyAllDay.dirtyFields.has('startTime')).toBe(false);
    expect(webSwitchedOnlyAllDay.dirtyFields.has('endTime')).toBe(false);

    const mobileSwitchedAndSetTime: ScheduleItem = {
      ...allDayOrig,
      allDay: false,
      startTime: '14:30:00',
      endTime: '16:00:00',
      version: 2,
    };
    const mergedAllDayConflict = buildScheduleUpsertPayload(webSwitchedOnlyAllDay, mobileSwitchedAndSetTime);
    expect(mergedAllDayConflict.allDay).toBe(false);
    expect(mergedAllDayConflict.startTime).toBe('14:30:00');
    expect(mergedAllDayConflict.endTime).toBe('16:00:00');

    // If Web explicitly edited startTime only, Web's startTime wins while Mobile's endTime is still preserved
    const webAlsoEditedStart = withScheduleField(webSwitchedOnlyAllDay, 'startTime', '13:45', 'startTime');
    const mergedPartialTime = buildScheduleUpsertPayload(webAlsoEditedStart, mobileSwitchedAndSetTime);
    expect(mergedPartialTime.startTime).toBe('13:45:00');
    expect(mergedPartialTime.endTime).toBe('16:00:00');
  });

  it('preserves server extension fields when actively editing same-type repeatRule on ordinary save & 1409 retry, and drops them cleanly on type switch/none (R4 v1.3)', () => {
    // 1) Schedule weekly rule with extension fields (interval, customExt, tz)
    const schedOrig: ScheduleItem = {
      id: 61,
      userId: 1,
      title: '英语听读',
      startDate: '2026-12-01',
      endDate: '2026-12-01',
      startTime: '08:00:00',
      endTime: '09:00:00',
      allDay: false,
      repeatRule: JSON.stringify({
        type: 'weekly',
        weekdays: [1, 3],
        interval: 2,
        customExt: 'mobile-v1',
      }),
      status: 1,
      version: 2,
    };

    // UI edits weekdays from [1, 3] -> [1, 3, 5]
    let schedForm = withScheduleField(scheduleFormFromItem(schedOrig), 'repeatMode', 'weekly', 'repeatRule');
    schedForm = withScheduleField(schedForm, 'repeatWeekdays', [1, 3, 5], 'repeatRule');
    expect(schedForm.dirtyFields.has('repeatRule')).toBe(true);

    // Ordinary save MUST preserve interval=2 and customExt='mobile-v1' alongside new weekdays [1,3,5]
    const ordinaryRule = JSON.parse(buildScheduleUpsertPayload(schedForm).repeatRule ?? '{}');
    expect(ordinaryRule).toEqual({
      type: 'weekly',
      weekdays: [1, 3, 5],
      interval: 2,
      customExt: 'mobile-v1',
    });

    // 1409 conflict: mobile concurrently updated customExt -> 'mobile-v2' and added skipHolidays: true
    const serverLatestSched: ScheduleItem = {
      ...schedOrig,
      repeatRule: JSON.stringify({
        type: 'weekly',
        weekdays: [1, 3],
        interval: 2,
        customExt: 'mobile-v2',
        skipHolidays: true,
      }),
      version: 3,
    };
    const mergedConflictRule = JSON.parse(
      buildScheduleUpsertPayload(schedForm, serverLatestSched).repeatRule ?? '{}',
    );
    expect(mergedConflictRule).toEqual({
      type: 'weekly',
      weekdays: [1, 3, 5],
      interval: 2,
      customExt: 'mobile-v2',
      skipHolidays: true,
    });

    // Legacy days-alias weekly rule MUST preserve extension fields, drop legacy `days`, and output canonical `weekdays`
    const schedDaysAlias: ScheduleItem = {
      ...schedOrig,
      id: 62,
      repeatRule: JSON.stringify({
        type: 'weekly',
        days: [1, 3],
        interval: 2,
        customExt: 'mobile-v1',
      }),
    };
    let aliasForm = withScheduleField(scheduleFormFromItem(schedDaysAlias), 'repeatMode', 'weekly', 'repeatRule');
    aliasForm = withScheduleField(aliasForm, 'repeatWeekdays', [1, 3, 5], 'repeatRule');
    const canonicalOut = JSON.parse(buildScheduleUpsertPayload(aliasForm).repeatRule ?? '{}');
    expect(canonicalOut).toEqual({
      type: 'weekly',
      weekdays: [1, 3, 5],
      interval: 2,
      customExt: 'mobile-v1',
    });
    expect('days' in canonicalOut).toBe(false);

    // Switching schedule rule to daily or none produces clean new-type contract (no leftover weekly/ext keys)
    const dailyForm = withScheduleField(schedForm, 'repeatMode', 'daily', 'repeatRule');
    expect(JSON.parse(buildScheduleUpsertPayload(dailyForm, serverLatestSched).repeatRule ?? '{}')).toEqual({
      type: 'daily',
    });
    const noneForm = withScheduleField(schedForm, 'repeatMode', 'none', 'repeatRule');
    expect(buildScheduleUpsertPayload(noneForm, serverLatestSched).repeatRule).toBeNull();

    // 2) Plan weekly & custom rules with extension fields
    const planOrig: PlanItem = {
      id: 71,
      userId: 1,
      name: '算法训练',
      type: '学习',
      startTime: '20:00:00',
      endTime: '21:30:00',
      repeatRule: {
        type: 'weekly',
        weekdays: [1, 3],
        interval: 2,
        customExt: 'mobile-v1',
      },
      remindAdvanceMin: 10,
      status: 1,
      version: 4,
    };
    const planEditedWeekly = withPlanField(planFormFromItem(planOrig), 'weekdays', [1, 3, 5], 'repeatRule');
    expect(buildPlanUpsertPayload(planEditedWeekly).repeatRule).toEqual({
      type: 'weekly',
      weekdays: [1, 3, 5],
      interval: 2,
      customExt: 'mobile-v1',
    });

    const serverLatestPlan: PlanItem = {
      ...planOrig,
      repeatRule: {
        type: 'weekly',
        weekdays: [1, 3],
        interval: 2,
        customExt: 'mobile-v2',
        endDate: '2026-12-31',
      },
      version: 5,
    };
    expect(buildPlanUpsertPayload(planEditedWeekly, serverLatestPlan).repeatRule).toEqual({
      type: 'weekly',
      weekdays: [1, 3, 5],
      interval: 2,
      customExt: 'mobile-v2',
      endDate: '2026-12-31',
    });

    // Switching Plan from weekly -> daily drops old weekly & extension keys cleanly
    const planSwitchedDaily = withPlanField(planEditedWeekly, 'repeatType', 'daily', 'repeatRule');
    expect(buildPlanUpsertPayload(planSwitchedDaily, serverLatestPlan).repeatRule).toEqual({
      type: 'daily',
    });

    // Plan custom rule with extension fields preserved intact on ordinary save and 1409 retry
    const customPlan: PlanItem = {
      ...planOrig,
      id: 72,
      repeatRule: {
        type: 'custom',
        dates: ['2026-12-01', '2026-12-03'],
        interval: 1,
        customExt: 'mobile-custom-v1',
      },
    };
    const customRenamed = withPlanField(planFormFromItem(customPlan), 'name', '算法冲刺', 'name');
    expect(buildPlanUpsertPayload(customRenamed).repeatRule).toEqual({
      type: 'custom',
      dates: ['2026-12-01', '2026-12-03'],
      interval: 1,
      customExt: 'mobile-custom-v1',
    });
  });
});

describe('Core views: XSS neutralization, 1409 conflict reload/merge, and B5 trust copy', () => {
  let container: HTMLDivElement;

  beforeEach(() => {
    container = document.createElement('div');
    document.body.appendChild(container);
  });

  afterEach(() => {
    render(null, container);
    container.remove();
  });

  it('keeps the server address available when an invalid device QR label is refused', async () => {
    const api = baseClientStub({ listDevices: vi.fn().mockResolvedValue([]) });
    let me: MeResponse = {
      userId: 1, deviceId: null, accountMasked: 'ow***@example.com', userType: 'OWNER', guest: false,
      deviceName: null, devicePlatform: 'web', instanceLabel: '书房 📚', deploymentEnabled: true, version: '2.4',
    };
    const showDevices = () => render(<DevicesPage api={api} me={me} onNotify={() => {}} onLogout={() => {}} />, container);
    showDevices();
    await flushUi();
    Array.from(container.querySelectorAll('button')).find((button) => button.textContent?.trim() === '获取接入二维码')!.click();
    await flushUi();
    const dialog = container.querySelector('dialog[open]')!;
    const address = dialog.querySelector<HTMLInputElement>('input[type="text"]')!;
    address.value = 'https://oriva.example';
    address.dispatchEvent(new Event('input', { bubbles: true }));
    await flushUi();
    expect(dialog.querySelector('svg[aria-label="手机接入二维码"]')).not.toBeNull();

    for (const instanceLabel of ['\t书房', '书房\n', '\u0085书房', '\ud800书房', '书房\udc00']) {
      me = { ...me, instanceLabel };
      showDevices();
      expect(dialog.querySelector('svg[aria-label="手机接入二维码"]')).toBeNull();
      expect(dialog.textContent).toContain('请在手机上输入服务器地址');
      const copy = Array.from(dialog.querySelectorAll('button')).find((button) => button.textContent === '复制地址');
      expect(copy?.disabled).toBe(false);
      expect(address.value).toBe('https://oriva.example');
    }
  });

  it.each([
    [new ApiError(1002, '登录尝试过多，请 15 分钟后重试'), '15 分钟内最多 5 次'],
    [new ApiError(1001, '账号或密码错误'), '账号或密码错误'],
    [new Error('Offline'), '登录失败，请稍后重试'],
  ])('masks the password while submitting and after a failed login', async (error, message) => {
    let rejectLogin!: (reason: Error) => void;
    const api = baseClientStub({
      login: vi.fn(() => new Promise<never>((_, reject) => { rejectLogin = reject; })),
    });

    render(
      <LoginPage
        api={api}
        theme="light"
        noticeMessage={null}
        onToggleTheme={() => {}}
        onLoginSuccess={async () => {}}
      />,
      container,
    );

    const accountInput = container.querySelector('input[name="account"]') as HTMLInputElement;
    const pwdInput = container.querySelector('input[name="password"]') as HTMLInputElement;
    accountInput.value = 'owner@example.com';
    accountInput.dispatchEvent(new Event('input', { bubbles: true }));
    pwdInput.value = 'wrong';
    pwdInput.dispatchEvent(new Event('input', { bubbles: true }));
    const toggle = container.querySelector<HTMLButtonElement>('[aria-controls="login-password"]')!;
    toggle.click();
    await flushUi();
    expect(pwdInput.type).toBe('text');

    container.querySelector('form')?.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await flushUi();
    expect(pwdInput.type).toBe('password');
    expect(toggle.disabled).toBe(true);
    rejectLogin(error);
    await flushUi();

    expect(container.textContent).toContain(message);
    expect(pwdInput.type).toBe('password');
    expect(pwdInput.value).toBe('wrong');
    expect(toggle.disabled).toBe(false);
  });

  it('returns to an empty masked password field after a successful login and logout', async () => {
    window.history.replaceState(null, '', '/login');
    let token: string | null = null;
    const jwt = makeValidTestJwt('login-mask');
    const api = baseClientStub({
      getToken: () => token,
      login: vi.fn().mockImplementation(async () => { token = jwt; }),
      clearSession: vi.fn(() => {
        token = null;
        return { storageCleared: true, revocationPersisted: true, durableRevocationPersisted: true };
      }),
      getMe: vi.fn().mockResolvedValue({ userId: 1, accountMasked: 'ow***@example.com', instanceLabel: '书房' }),
      getToday: vi.fn().mockResolvedValue({ date: '2026-12-01', executions: [], violationCount: 0, unlockCount: 0 }),
      listPlans: vi.fn().mockResolvedValue([]),
      listSchedules: vi.fn().mockResolvedValue([]),
      pullSyncMetadata: vi.fn().mockResolvedValue({ planTypes: [] }),
    });

    render(<App apiClient={api} initialPath="/login" />, container);
    await flushUi();
    const account = container.querySelector<HTMLInputElement>('[name="account"]')!;
    const password = container.querySelector<HTMLInputElement>('#login-password')!;
    account.value = 'owner@example.com';
    account.dispatchEvent(new Event('input', { bubbles: true }));
    password.value = 'example-password';
    password.dispatchEvent(new Event('input', { bubbles: true }));
    container.querySelector<HTMLButtonElement>('[aria-label="显示密码"]')!.click();
    await flushUi();
    expect(password.type).toBe('text');

    container.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await flushUi();
    expect(api.login).toHaveBeenCalledWith('owner@example.com', 'example-password');
    expect(container.querySelector('#login-password')).toBeNull();
    Array.from(container.querySelectorAll('button')).find((button) => button.textContent === '退出登录')!.click();
    await flushUi();
    const returnedPassword = container.querySelector<HTMLInputElement>('#login-password')!;
    expect(returnedPassword.type).toBe('password');
    expect(returnedPassword.value).toBe('');
    expect(container.textContent).toContain('您已安全退出当前浏览器会话');
  });

  it('preserves latest mobile blacklistApps when retrying strategy after 1409 conflict on PlansPage (B6)', async () => {
    const plan: PlanItem = {
      id: 10,
      userId: 1,
      name: '晨间学习',
      type: '学习',
      startTime: '08:00:00',
      endTime: '09:00:00',
      status: 1,
      version: 1,
      remindAdvanceMin: 15,
    };
    const oldStrategy: StrategyItem = {
      id: 99,
      planId: 10,
      blacklistApps: [{ packageName: 'com.old.app', appName: '旧应用' }],
      whitelistApps: [],
      autoDnd: false,
      notifySilence: false,
      version: 3,
    };
    const latestStrategy: StrategyItem = {
      id: 99,
      planId: 10,
      blacklistApps: [
        { packageName: 'com.old.app', appName: '旧应用' },
        { packageName: 'com.mobile.added', appName: '手机新增' },
      ],
      whitelistApps: [{ packageName: 'com.mobile.white', appName: '白名单' }],
      autoDnd: false,
      notifySilence: true,
      version: 4,
    };

    let getStrategyCalls = 0;
    let upsertCalls = 0;
    const upsertPlanStrategy = vi.fn(async () => {
      upsertCalls += 1;
      if (upsertCalls === 1) {
        throw new ApiError(1409, '版本冲突');
      }
      return { ...latestStrategy, autoDnd: true, version: 5 };
    });

    const api = baseClientStub({
      listPlans: vi.fn(async () => [plan]),
      pullSyncMetadata: vi.fn(async () => ({ planTypes: [] })),
      getPlanStrategy: vi.fn(async () => {
        getStrategyCalls += 1;
        return getStrategyCalls === 1 ? oldStrategy : latestStrategy;
      }),
      upsertPlanStrategy,
    });

    render(<PlansPage api={api} onNotify={() => {}} />, container);
    await flushUi();

    const strategyBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent === '策略');
    strategyBtn?.click();
    await flushUi();

    // Toggle autoDnd and submit -> hits 1409 -> fetches latestStrategy (v4 with 2 blacklist apps)
    const checkboxes = container.querySelectorAll('input[type="checkbox"]');
    (checkboxes[0] as HTMLInputElement).checked = true;
    checkboxes[0]?.dispatchEvent(new Event('change', { bubbles: true }));
    await flushUi();

    const saveBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent === '保存策略');
    saveBtn?.click();
    await flushUi();

    expect(container.textContent).toContain('策略已在其他设备上更新');
    expect(container.textContent).toContain('黑名单：2 项');

    const retryBtn = Array.from(container.querySelectorAll('button')).find((b) =>
      b.textContent?.includes('保留最新名单并保存开关'),
    );
    retryBtn?.click();
    await flushUi();

    // Second PUT MUST send v4 AND latestStrategy's 2 blacklistApps + 1 whitelistApp!
    expect(upsertPlanStrategy).toHaveBeenLastCalledWith(
      10,
      {
        blacklistApps: latestStrategy.blacklistApps,
        whitelistApps: latestStrategy.whitelistApps,
        autoDnd: true,
        notifySilence: false,
      },
      4,
    );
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

  it('renders Journal XSS payloads strictly as inert text nodes with zero injected HTML elements', async () => {
    const xssPayload = '<img src=x onerror=alert(1)><script>window.__xss=1</script>';
    const entries: JournalItem[] = [
      {
        id: 1,
        userId: 1,
        entryDate: '2026-11-26',
        mood: '<b>平静</b>',
        tags: ['<svg onload=alert(1)>'],
        content: xssPayload,
        status: 1,
        version: 1,
      },
    ];
    const api = baseClientStub({
      listJournals: vi.fn(async () => entries),
    });

    render(<JournalPage api={api} onNotify={() => {}} />, container);
    await flushUi();

    expect(container.querySelectorAll('img')).toHaveLength(0);
    expect(container.querySelectorAll('script')).toHaveLength(0);
    expect(container.querySelectorAll('svg')).toHaveLength(0);
    expect(container.textContent).toContain(xssPayload);
  });

  it('exits bootstrapping to LoginPage when cold-start token receives 1001 or HTTP 401 on App mount (R1)', async () => {
    for (const statusCase of ['code-1001', 'http-401'] as const) {
      render(null, container);
      resetSessionGuardForTest();
      window.localStorage.clear();
      window.sessionStorage.clear();
      expect(writeSessionToken(makeValidTestJwt(`cold-${statusCase}`))).toBe(true);
      window.history.replaceState(null, '', '/today');

      const fetchSpy = vi.spyOn(window, 'fetch').mockResolvedValue(
        statusCase === 'code-1001'
          ? new Response(JSON.stringify({ code: 1001, message: '登录会话已失效', data: null }), {
              status: 200,
              headers: { 'Content-Type': 'application/json' },
            })
          : new Response('Unauthorized', { status: 401 }),
      );

      render(<App />, container);
      await flushUi();

      expect(container.textContent).not.toContain('正在载入知序…');
      expect(container.querySelector('input[name="account"]')).not.toBeNull();
      expect(container.textContent).toContain('登录会话已失效');

      fetchSpy.mockRestore();
    }
    resetSessionGuardForTest();
    window.sessionStorage.clear();
  });

  it('displays honest close-tab/window warning on App logout when storage and window.name writes fail (R1 v1.4)', async () => {
    resetSessionGuardForTest();
    window.localStorage.clear();
    window.sessionStorage.clear();
    const jwt = makeValidTestJwt('logout-warn');
    expect(writeSessionToken(jwt)).toBe(true);
    window.history.replaceState(null, '', '/today');

    const mockApi = baseClientStub({
      getToken: () => jwt,
      getMe: vi.fn(async () => ({
        userId: 1,
        deviceId: 10,
        accountMasked: 'ow***@example.com',
        userType: 'OWNER',
        guest: false,
        deviceName: 'Web',
        devicePlatform: 'web',
        instanceLabel: '书房主机',
        deploymentEnabled: true,
        version: '2.2.0',
      })),
      getToday: vi.fn(async () => ({
        date: '2026-11-27',
        executions: [],
        violationCount: 0,
        unlockCount: 0,
      })),
      listPlans: vi.fn(async () => []),
      listSchedules: vi.fn(async () => []),
      pullSyncMetadata: vi.fn(async () => ({ planTypes: [] })),
      clearSession: vi.fn(() => ({
        storageCleared: false,
        revocationPersisted: false,
        durableRevocationPersisted: false,
      })),
    });

    render(<App apiClient={mockApi} initialPath="/today" />, container);
    await flushUi();

    const logoutBtn = Array.from(container.querySelectorAll('button')).find(
      (b) => b.textContent === '退出登录',
    );
    expect(logoutBtn).toBeDefined();
    logoutBtn?.click();
    await flushUi();

    expect(container.textContent).toContain('请立即关闭当前标签页或浏览器窗口');
    expect(container.textContent).not.toContain('不可逆');
    resetSessionGuardForTest();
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

  it('isolates strategy modal per planId+requestSeq so delayed Plan A GET/1409 cannot pollute Plan B (R3)', async () => {
    const planA: PlanItem = {
      id: 10,
      userId: 1,
      name: '计划A',
      type: '学习',
      startTime: '08:00:00',
      endTime: '09:00:00',
      repeatRule: { type: 'custom', dates: ['2026-12-01'] },
      remindAdvanceMin: null,
      status: 1,
      version: 1,
    };
    const planB: PlanItem = {
      id: 20,
      userId: 1,
      name: '计划B',
      type: '工作',
      startTime: '10:00:00',
      endTime: '11:00:00',
      status: 1,
      version: 1,
    };

    const strategyA: StrategyItem = {
      id: 101,
      planId: 10,
      blacklistApps: [
        { packageName: 'com.planA.one', appName: 'A1' },
        { packageName: 'com.planA.two', appName: 'A2' },
      ],
      whitelistApps: [{ packageName: 'com.planA.white', appName: 'AW' }],
      autoDnd: true,
      notifySilence: true,
      version: 3,
    };
    const strategyB: StrategyItem = {
      id: 202,
      planId: 20,
      blacklistApps: [{ packageName: 'com.planB.only', appName: 'B1' }],
      whitelistApps: [],
      autoDnd: false,
      notifySilence: false,
      version: 3,
    };

    let resolveStrategyA!: (s: StrategyItem) => void;
    const getPlanStrategy = vi.fn((planId: number) => {
      if (planId === 10) {
        return new Promise<StrategyItem>((resolve) => {
          resolveStrategyA = resolve;
        });
      }
      return Promise.resolve(strategyB);
    });
    const upsertPlanStrategy = vi.fn(async () => ({ ...strategyB, autoDnd: true, version: 4 }));

    const api = baseClientStub({
      listPlans: vi.fn(async () => [planA, planB]),
      pullSyncMetadata: vi.fn(async () => ({ planTypes: [] })),
      getPlanStrategy,
      upsertPlanStrategy,
    });

    render(<PlansPage api={api} onNotify={() => {}} />, container);
    await flushUi();

    // Open Plan A's strategy modal (GET A pending)
    const strategyBtns = Array.from(container.querySelectorAll('button')).filter(
      (b) => b.textContent === '策略',
    );
    strategyBtns[0]?.click();
    await flushUi();

    // Close Plan A's modal and immediately open Plan B's strategy modal
    const closeBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent === '关闭');
    closeBtn?.click();
    await flushUi();
    strategyBtns[1]?.click();
    await flushUi();

    // Now delayed Plan A response arrives while Plan B modal is open
    resolveStrategyA(strategyA);
    await flushUi();

    expect(container.textContent).toContain('执行策略 · 计划B');
    expect(container.textContent).toContain('黑名单应用：1 项');

    // Toggle autoDnd and save Plan B -> MUST submit Plan B's blacklistApps, NEVER Plan A's!
    const checkboxes = container.querySelectorAll('input[type="checkbox"]');
    (checkboxes[0] as HTMLInputElement).checked = true;
    checkboxes[0]?.dispatchEvent(new Event('change', { bubbles: true }));
    await flushUi();

    const saveBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent === '保存策略');
    saveBtn?.click();
    await flushUi();

    expect(upsertPlanStrategy).toHaveBeenCalledWith(
      20,
      {
        blacklistApps: strategyB.blacklistApps,
        whitelistApps: strategyB.whitelistApps,
        autoDnd: true,
        notifySilence: false,
      },
      3,
    );

    // Also verify R4 in PlansPage UI: custom repeat option stays selectable after switching to daily
    const editBtns = Array.from(container.querySelectorAll('button')).filter(
      (b) => b.textContent === '编辑',
    );
    editBtns[0]?.click();
    await flushUi();
    const selectEl = container.querySelector('select') as HTMLSelectElement;
    expect(selectEl.value).toBe('preserve-custom');
    selectEl.value = 'daily';
    selectEl.dispatchEvent(new Event('change', { bubbles: true }));
    await flushUi();
    const optionValues = Array.from(selectEl.options).map((o) => o.value);
    expect(optionValues).toContain('preserve-custom');
  });
});

describe('BUG-147 & CHANGE-068: cross-midnight plan status, official BrandMark SVG, linear nav icons, and de-jargoned Ink UI', () => {
  let container: HTMLDivElement;

  beforeEach(() => {
    container = document.createElement('div');
    document.body.appendChild(container);
  });

  afterEach(() => {
    render(null, container);
    container.remove();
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
});

describe('v2.5 plans toolbar, today summary, and rhythm distractions', () => {
  let container: HTMLDivElement;

  beforeEach(() => {
    container = document.createElement('div');
    document.body.append(container);
  });

  afterEach(() => {
    render(null, container);
    container.remove();
  });

  it('puts the three plan tabs and search in the plans toolbar and filters by both', async () => {
    const plan: PlanItem = {
      id: 1, userId: 1, name: '晨间阅读', type: '阅读',
      startTime: '08:00:00', endTime: '10:00:00', status: 1, version: 1,
    };
    const api = baseClientStub({
      listPlans: vi.fn().mockResolvedValue([plan]),
      pullSyncMetadata: vi.fn().mockResolvedValue(null),
    });
    render(<PlansPage api={api} onNotify={vi.fn()} />, container);
    await flushUi();

    const toolbar = container.querySelector('.plans-toolbar')!;
    const tabs = toolbar.querySelectorAll<HTMLButtonElement>('.segmented [role="tab"]');
    const search = toolbar.querySelector<HTMLInputElement>('input.plans-search[type="search"]')!;
    expect(Array.from(tabs, (tab) => tab.textContent)).toEqual(['全部（1）', '启用中（1）', '已暂停（0）']);
    expect(search.getAttribute('aria-label')).toBe('搜索计划');

    tabs[2].click();
    await flushUi();
    expect(tabs[2].getAttribute('aria-selected')).toBe('true');
    expect(container.textContent).toContain('没有匹配的计划');
    tabs[1].click();
    await flushUi();
    expect(container.textContent).toContain('晨间阅读');
    search.value = 'no match';
    search.dispatchEvent(new Event('input', { bubbles: true }));
    await flushUi();
    expect(container.textContent).toContain('没有匹配的计划');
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

  const summary: RhythmSummary = {
    headline: '我的统计', streakDays: 0,
    completionRate7d: { completed: 0, total: 0 }, completionRatePrev7d: { completed: 0, total: 0 },
    focusMinutes30d: 0, focusMinutesPrev30d: 0, earlyEnds30d: 0, earlyEndsPrev30d: 0,
    days: [], plans: [], distraction: null, source: 'server',
  };

  it('shows sub-minute totals, treats names as text, and expands and collapses recent events', async () => {
    const event = {
      appName: '<img src=x>', packageName: 'com.example.reader', planId: 1, planName: '晨间阅读',
      startedAt: '2026-12-02T12:00:00', endedAt: '2026-12-02T12:00:15',
      durationSec: 15, sourceLevel: 'ACCESSIBILITY',
    };
    const api = baseClientStub({
      getRhythm: vi.fn().mockResolvedValue({
        ...summary,
        distraction: {
          minutes7d: 0, seconds7d: 43, eventCount7d: 2,
          topSources: [{ appName: event.appName, minutes: 0, seconds: 43, count: 2 }],
          recentEvents: [event, {
            ...event, startedAt: '2026-12-01T11:00:00', endedAt: '2026-12-01T11:00:28',
            durationSec: 28, sourceLevel: 'USAGE_STATS_APPROXIMATE',
          }],
        },
      }),
      pullSyncMetadata: vi.fn().mockResolvedValue(null),
    });
    render(<RhythmPage api={api} onNotify={vi.fn()} />, container);
    await flushUi();

    const card = container.querySelector('.ink-block')!;
    const toggle = card.querySelector<HTMLButtonElement>('.distraction-toggle')!;
    expect(card.querySelector('.numeral')?.textContent).toBe('43 秒');
    expect(card.querySelector('.distraction-count')?.textContent).toBe('共 2 次');
    expect(card.querySelector('.distraction-row')?.textContent).toContain('2 次43 秒');
    expect(card.textContent).toContain('不采集聊天或屏幕内容');
    expect(toggle.getAttribute('aria-expanded')).toBe('false');
    expect(toggle.textContent).toBe('最近分心明细（展开）');
    expect(card.querySelector('.distraction-events')).toBeNull();

    toggle.click();
    await flushUi();
    const events = card.querySelectorAll('.distraction-events li');
    expect(toggle.getAttribute('aria-expanded')).toBe('true');
    expect(toggle.textContent).toBe('最近分心明细（收起）');
    expect(events).toHaveLength(2);
    expect(events[0].querySelector('time')?.textContent).toMatch(/12:00$/);
    expect(events[0].textContent).toContain('<img src=x>');
    expect(events[0].textContent).toContain('在「晨间阅读」期间');
    expect(events[0].textContent).toContain('15 秒 · 无障碍观测');
    expect(events[1].textContent).toContain('28 秒 · 系统使用统计');
    expect(card.querySelector('img')).toBeNull();

    toggle.click();
    await flushUi();
    expect(toggle.getAttribute('aria-expanded')).toBe('false');
    expect(card.querySelector('.distraction-events')).toBeNull();
  });

  it('renders old rhythm responses with minute totals and no detail toggle or count', async () => {
    const api = baseClientStub({
      getRhythm: vi.fn().mockResolvedValue({
        ...summary,
        distraction: { minutes7d: 12, topSources: [{ appName: '浏览器', minutes: 12 }] },
      }),
      pullSyncMetadata: vi.fn().mockResolvedValue(null),
    });
    render(<RhythmPage api={api} onNotify={vi.fn()} />, container);
    await flushUi();

    const card = container.querySelector('.ink-block')!;
    expect(card.querySelector('.numeral')?.textContent).toBe('12 分钟');
    expect(card.querySelector('.distraction-row .mono')?.textContent).toBe('12 分钟');
    expect(card.querySelector('.distraction-count, .distraction-toggle')).toBeNull();
  });

  it('keeps the rhythm panel usable when event timestamps and durations are malformed', async () => {
    const event = {
      appName: '浏览器', packageName: 'com.example.browser', planId: 1, planName: '晨间阅读',
      startedAt: '2026-12-02T12:00:00', endedAt: '2026-12-02T12:00:15',
      durationSec: 15, sourceLevel: 'ACCESSIBILITY',
    };
    const api = baseClientStub({
      getRhythm: vi.fn().mockResolvedValue({
        ...summary,
        distraction: {
          seconds7d: '43',
          topSources: [{ appName: event.appName, minutes: Infinity, seconds: null }],
          recentEvents: [
            { ...event, startedAt: null, durationSec: undefined },
            { ...event, startedAt: 42, durationSec: '15' },
            event,
          ],
        },
      }),
      pullSyncMetadata: vi.fn().mockResolvedValue(null),
    });
    render(<RhythmPage api={api} onNotify={vi.fn()} />, container);
    await flushUi();

    const card = container.querySelector('.ink-block')!;
    expect(card.querySelector('.numeral')?.textContent).toBe('时长未知');
    expect(card.querySelector('.distraction-row .mono')?.textContent).toBe('时长未知');
    const toggle = card.querySelector<HTMLButtonElement>('.distraction-toggle')!;
    toggle.click();
    await flushUi();

    const events = card.querySelectorAll('.distraction-events li');
    expect(events).toHaveLength(3);
    for (const malformed of [events[0], events[1]]) {
      const time = malformed.querySelector('time');
      expect(time?.textContent).toBe('未知');
      expect(time?.hasAttribute('datetime')).toBe(false);
      expect(malformed.textContent).toContain('时长未知 · 无障碍观测');
    }
    expect(events[2].querySelector('time')?.getAttribute('datetime')).toBe(event.startedAt);
    expect(events[2].textContent).toContain('15 秒 · 无障碍观测');
    expect(card.textContent).not.toContain('NaN');
  });
});

describe('CHANGE-074: Rhythm distraction card harmony, InkDatePicker lunar calendar, and Schedules single/range all-day refactor', () => {
  let container: HTMLDivElement;

  beforeEach(() => {
    container = document.createElement('div');
    document.body.append(container);
  });

  afterEach(() => {
    render(null, container);
    container.remove();
  });

  it('harmonizes light/dark Rhythm distraction card tokens without black #1a1d1b island and exposes accessible region (CHANGE-074 §1)', async () => {
    const currentDir = path.dirname(fileURLToPath(import.meta.url));
    const inkCss = fs.readFileSync(path.resolve(currentDir, '../src/styles/ink.css'), 'utf-8');
    expect(inkCss).not.toContain('--ink-block-bg: #1a1d1b');
    expect(inkCss).toContain('--ink-block-bg: var(--ink-surface-container);');
    expect(inkCss).toContain('--ink-block-fg: var(--ink-text);');
    expect(inkCss).toContain('--ink-block-soft: var(--ink-text-soft);');
    expect(inkCss).toContain('--ink-block-accent: #a8321f;');
    expect(inkCss).toContain('--ink-block-accent: var(--ink-vermilion);');
    expect(inkCss).toContain('border: 1px solid var(--ink-block-border);');
    expect(inkCss).toContain('.distraction-toggle:hover,');

    const api = baseClientStub({
      getRhythm: vi.fn().mockResolvedValue({
        headline: '节奏稳定',
        streakDays: 3,
        completionRate7d: { completed: 5, total: 6 },
        completionRatePrev7d: { completed: 4, total: 6 },
        focusMinutes30d: 320,
        focusMinutesPrev30d: 260,
        earlyEnds30d: 1,
        earlyEndsPrev30d: 2,
        days: [],
        plans: [],
        distraction: {
          minutes7d: 5,
          seconds7d: 300,
          eventCount7d: 1,
          topSources: [{ appName: '资讯', minutes: 5, seconds: 300, count: 1 }],
          recentEvents: [
            {
              appName: '资讯',
              packageName: 'com.example.news',
              planId: 1,
              planName: '晚间写作',
              startedAt: '2026-12-02T20:10:00',
              endedAt: '2026-12-02T20:15:00',
              durationSec: 300,
              sourceLevel: 'ACCESSIBILITY',
            },
          ],
        },
        source: 'server',
      }),
      pullSyncMetadata: vi.fn().mockResolvedValue(null),
    });

    render(<RhythmPage api={api} onNotify={vi.fn()} />, container);
    await flushUi();

    const block = container.querySelector('.ink-block');
    expect(block?.getAttribute('role')).toBe('region');
    expect(block?.getAttribute('aria-label')).toBe('近 7 天分心时长');
    expect(block?.querySelector('.ink-block-accent')?.textContent).toBe('近 7 天分心时长');
    expect(block?.querySelector('.distraction-count')?.textContent).toBe('共 1 次');
    const toggle = block?.querySelector<HTMLButtonElement>('.distraction-toggle');
    expect(toggle?.getAttribute('aria-expanded')).toBe('false');
    toggle?.click();
    await flushUi();
    expect(toggle?.getAttribute('aria-expanded')).toBe('true');
    expect(block?.querySelectorAll('.distraction-events li')).toHaveLength(1);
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
