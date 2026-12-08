import type { PlanItem, PlanRepeatRule, ScheduleItem, SyncPlanTypeView } from '../types';

export interface PlanTypeOption {
  key: string;
  label: string;
  hueClass: string;
  arcClass: string;
}

export const PRESET_PLAN_TYPES: PlanTypeOption[] = [
  { key: '学习', label: '学习', hueClass: 'hue-study', arcClass: 'arc-study' },
  { key: '工作', label: '工作', hueClass: 'hue-work', arcClass: 'arc-work' },
  { key: '运动', label: '运动', hueClass: 'hue-sport', arcClass: 'arc-sport' },
  { key: '阅读', label: '阅读', hueClass: 'hue-amber', arcClass: 'arc-amber' },
  { key: '休息', label: '休息', hueClass: 'hue-sleep', arcClass: 'arc-sleep' },
  { key: '生活', label: '生活', hueClass: 'hue-rose', arcClass: 'arc-rose' },
  { key: '兴趣', label: '兴趣', hueClass: 'hue-ochre', arcClass: 'arc-ochre' },
  { key: '其他', label: '其他', hueClass: 'hue-slate', arcClass: 'arc-slate' },
];

const COLOR_KEY_TO_CLASS: Record<string, { hue: string; arc: string }> = {
  study: { hue: 'hue-study', arc: 'arc-study' },
  work: { hue: 'hue-work', arc: 'arc-work' },
  sport: { hue: 'hue-sport', arc: 'arc-sport' },
  amber: { hue: 'hue-amber', arc: 'arc-amber' },
  sleep: { hue: 'hue-sleep', arc: 'arc-sleep' },
  rose: { hue: 'hue-rose', arc: 'arc-rose' },
  ochre: { hue: 'hue-ochre', arc: 'arc-ochre' },
  slate: { hue: 'hue-slate', arc: 'arc-slate' },
};

export function mergePlanTypes(customTypes?: SyncPlanTypeView[]): PlanTypeOption[] {
  const result = [...PRESET_PLAN_TYPES];
  if (!customTypes) return result;
  for (const item of customTypes) {
    if (item.deleted || !item.typeKey || !item.name) continue;
    const mapped = COLOR_KEY_TO_CLASS[item.color] ?? { hue: 'hue-slate', arc: 'arc-slate' };
    result.push({
      key: item.typeKey,
      label: item.name,
      hueClass: mapped.hue,
      arcClass: mapped.arc,
    });
  }
  return result;
}

export function resolvePlanTypeMeta(typeKey: string, allTypes: PlanTypeOption[] = PRESET_PLAN_TYPES): PlanTypeOption {
  const found = allTypes.find((item) => item.key === typeKey || item.label === typeKey);
  if (found) return found;
  if (typeKey === '睡眠') return PRESET_PLAN_TYPES[4];
  return PRESET_PLAN_TYPES[7];
}

export function formatTimeShort(value?: string | null): string {
  if (!value) return '--:--';
  return value.length >= 5 ? value.slice(0, 5) : value;
}

export function toBackendTime(value: string): string {
  const trimmed = value.trim();
  if (/^\d{2}:\d{2}$/.test(trimmed)) return `${trimmed}:00`;
  return trimmed;
}

export function todayIsoDate(now = new Date()): string {
  const y = now.getFullYear();
  const m = String(now.getMonth() + 1).padStart(2, '0');
  const d = String(now.getDate()).padStart(2, '0');
  return `${y}-${m}-${d}`;
}

export function getBrowserTimeZone(): string {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
  } catch {
    return 'UTC';
  }
}

export function formatMinutes(minutes: unknown): string {
  if (typeof minutes !== 'number' || !Number.isFinite(minutes)) return '时长未知';
  const safe = Math.max(0, Math.round(minutes));
  const h = Math.floor(safe / 60);
  const m = safe % 60;
  if (h === 0) return `${m} 分钟`;
  if (m === 0) return `${h} 小时`;
  return `${h} 小时 ${m} 分`;
}

export function formatPreciseDuration(minutes: unknown, seconds?: unknown): string {
  if (typeof seconds !== 'number' || !Number.isInteger(seconds) || seconds < 0) {
    return formatMinutes(minutes);
  }
  if (seconds > 0 && seconds < 60) return `${seconds} 秒`;
  if (seconds >= 60 && seconds < 600) {
    const remainder = seconds % 60;
    if (remainder > 0) return `${Math.floor(seconds / 60)} 分 ${remainder} 秒`;
  }
  return formatMinutes(typeof minutes === 'number' && Number.isFinite(minutes) ? minutes : Math.floor(seconds / 60));
}

export function resolveStrictWeeklyDays(rule?: {
  weekdays?: unknown;
  days?: unknown;
} | null): number[] {
  if (!rule) return [];
  const parseList = (raw: unknown): number[] => {
    if (!Array.isArray(raw)) return [];
    const unique = new Set<number>();
    for (const item of raw) {
      if (typeof item === 'number' && Number.isInteger(item) && item >= 1 && item <= 7) {
        unique.add(item);
      }
    }
    return Array.from(unique).sort((a, b) => a - b);
  };
  if (rule.weekdays !== undefined && rule.weekdays !== null) {
    return parseList(rule.weekdays);
  }
  return parseList(rule.days);
}

export function formatRepeatRule(rule?: PlanRepeatRule | null): string {
  if (!rule || !rule.type) return '单次';
  switch (rule.type) {
    case 'daily':
      return '每天';
    case 'once':
      return '单次';
    case 'weekly': {
      const names = ['', '一', '二', '三', '四', '五', '六', '日'];
      const days = resolveStrictWeeklyDays(rule).map((d) => `周${names[d]}`);
      return days.length ? `每周 ${days.join('、')}` : '每周';
    }
    case 'custom':
      return `自定义（${Array.isArray(rule.dates) ? rule.dates.length : 0} 天）`;
    default:
      return rule.type;
  }
}

export function formatScheduleRepeat(raw?: string | null): string {
  if (!raw) return '单次';
  try {
    const parsed = JSON.parse(raw) as {
      type?: string;
      weekdays?: unknown;
      days?: unknown;
      day?: number;
      month?: number;
    };
    switch (parsed.type) {
      case 'daily':
        return '每天';
      case 'weekly': {
        const validDays = resolveStrictWeeklyDays(parsed);
        return formatRepeatRule({ type: 'weekly', weekdays: validDays });
      }
      case 'monthly':
        return `每月 ${parsed.day ?? 1} 日`;
      case 'yearly':
        return `每年 ${parsed.month ?? 1} 月 ${parsed.day ?? 1} 日`;
      default:
        return '重复';
    }
  } catch {
    return '自定义重复';
  }
}

export function getGreeting(now = new Date()): string {
  const hour = now.getHours();
  if (hour < 6) return '夜深了';
  if (hour < 11) return '早安';
  if (hour < 14) return '午安';
  if (hour < 18) return '下午好';
  return '晚上好';
}

const SHICHEN_NAMES = ['子', '丑', '寅', '卯', '辰', '巳', '午', '未', '申', '酉', '戌', '亥'];
const KE_NAMES = ['初刻', '一刻', '二刻', '三刻'];

export function getShichenLabel(now = new Date()): string {
  const hour = now.getHours();
  const minute = now.getMinutes();
  const idx = Math.floor(((hour + 1) % 24) / 2);
  const isZheng = hour % 2 === 0;
  const ke = KE_NAMES[Math.min(3, Math.floor(minute / 15))];
  return `${SHICHEN_NAMES[idx]}${isZheng ? '正' : '初'}${ke}`;
}

export function timeToMinutes(hhmm: string): number {
  const parts = hhmm.split(':');
  const h = Number(parts[0] ?? 0);
  const m = Number(parts[1] ?? 0);
  if (!Number.isFinite(h) || !Number.isFinite(m)) return 0;
  return h * 60 + m;
}

export function formatPercent(completed: number, total: number): number {
  if (total <= 0) return 0;
  return Math.round((completed / total) * 100);
}

const WEEKDAY_CN = ['日', '一', '二', '三', '四', '五', '六'];

function parseIsoDateLocal(isoDate: string): Date | null {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(isoDate.trim());
  if (!match) return null;
  const y = Number(match[1]);
  const m = Number(match[2]);
  const d = Number(match[3]);
  const dt = new Date(y, m - 1, d);
  if (dt.getFullYear() !== y || dt.getMonth() !== m - 1 || dt.getDate() !== d) return null;
  return dt;
}

export function shiftIsoDate(isoDate: string, deltaDays: number): string {
  const dt = parseIsoDateLocal(isoDate);
  if (!dt) return isoDate;
  dt.setDate(dt.getDate() + deltaDays);
  return todayIsoDate(dt);
}

export function getIsoWeekday(isoDate: string): number {
  const dt = parseIsoDateLocal(isoDate);
  if (!dt) return 1;
  return dt.getDay() === 0 ? 7 : dt.getDay();
}

export function formatFullChineseDate(isoDate: string): string {
  const dt = parseIsoDateLocal(isoDate);
  if (!dt) return isoDate;
  const weekday = WEEKDAY_CN[dt.getDay()];
  return `${dt.getFullYear()} 年 ${dt.getMonth() + 1} 月 ${dt.getDate()} 日 · 周${weekday}`;
}

export type PlanTodayStatus = 'completed' | 'active' | 'upcoming' | 'ended';

export interface PlanTodayEvaluation {
  plan: PlanItem;
  status: PlanTodayStatus;
  label: string;
  tagClass: string;
  isCrossMidnight: boolean;
  isOvernightCarryover: boolean;
  occurrenceDate: string;
  scheduledToday: boolean;
  scheduledYesterday: boolean;
  appliesToday: boolean;
  startMin: number;
  endMin: number;
}

/**
 * 判定计划在指定本地日期（YYYY-MM-DD）是否按 repeatRule 安排生效。
 * 对 weekly 规则统一走严格 1..7 整数与 legacy days 回退校验：全非法或空集合按不生效处理，绝不退化为每天。
 */
export function isPlanScheduledOnDate(
  plan: PlanItem,
  dateIso: string,
  todayDate: string,
  allowDatelessCarryover = false,
): boolean {
  const rule = plan.repeatRule;
  const rawType = typeof rule?.type === 'string' ? rule.type.trim().toLowerCase() : 'once';

  if (rawType === 'daily') {
    return true;
  }
  if (rawType === 'weekly') {
    const weekdays = resolveStrictWeeklyDays(rule);
    if (weekdays.length === 0) return false;
    return weekdays.includes(getIsoWeekday(dateIso));
  }
  if (rawType === 'custom') {
    if (Array.isArray(rule?.dates) && rule.dates.length > 0) {
      return rule.dates.includes(dateIso);
    }
    return false;
  }
  if (rawType === 'once') {
    if (Array.isArray(rule?.dates) && rule.dates.length > 0) {
      return rule.dates.includes(dateIso);
    }
    const singleDate = typeof rule?.date === 'string' ? rule.date.trim().slice(0, 10) : '';
    if (/^\d{4}-\d{2}-\d{2}$/.test(singleDate)) {
      return singleDate === dateIso;
    }
    const createdDate = typeof plan.createdAt === 'string' ? plan.createdAt.trim().slice(0, 10) : '';
    if (/^\d{4}-\d{2}-\d{2}$/.test(createdDate)) {
      return createdDate === dateIso;
    }
    return dateIso === todayDate || allowDatelessCarryover;
  }
  return true;
}

const STATUS_META: Record<PlanTodayStatus, { label: string; tagClass: string }> = {
  completed: { label: '今日已达成', tagClass: 'tag-jade' },
  active: { label: '正在进行', tagClass: 'tag-vermilion' },
  upcoming: { label: '待执行', tagClass: 'tag-indigo' },
  ended: { label: '已结束', tagClass: 'tag-stone' },
};

/**
 * 计算单条启用计划在当前时刻的今日执行状态与归属场次（BUG-147 + Astra §3 收口）：
 * - 优先判定今日已达成（completedIds，仅当摘要日期与本地日期一致时传入）；
 * - 跨午夜计划（endMin < startMin）严格以归属场次日期（occurrenceDate = yesterdayDate | todayDate）驱动状态、时段文本与简报：
 *   - 凌晨 [0, endMin)：昨日生效且昨日未提前结束 -> 昨日场次正在进行（昨日 HH:mm – HH:mm）；
 *     若昨日未安排或昨日已提前结束，但今日仍安排了今晚新场次，则明确切至今日场次（待执行 / 今日已提前结束，HH:mm – 次日 HH:mm）；
 *     仅昨日有延续且今晚无安排时，才保留昨日场次收为「已结束（昨日 HH:mm – HH:mm）」。
 *   - 白日 [endMin, startMin)：今日场次有效 -> 待执行/提前结束（HH:mm – 次日 HH:mm）；仅昨日单次延续 -> 已结束（昨日 HH:mm – HH:mm）。
 *   - 今晚 [startMin, 1440)：今日场次有效 -> 正在进行/提前结束（HH:mm – 次日 HH:mm）；否则保留昨日已结束。
 */
export function evaluatePlanTodayStatus(
  plan: PlanItem,
  completedIds: ReadonlySet<number>,
  now = new Date(),
  todayDate = todayIsoDate(now),
): PlanTodayEvaluation {
  const startMin = timeToMinutes(formatTimeShort(plan.startTime));
  const endMin = timeToMinutes(formatTimeShort(plan.endTime));
  const isCrossMidnight = endMin < startMin;
  const nowMin = now.getHours() * 60 + now.getMinutes();
  const yesterdayDate = shiftIsoDate(todayDate, -1);

  const scheduledToday = isPlanScheduledOnDate(plan, todayDate, todayDate, false);
  const scheduledYesterday = isCrossMidnight
    ? isPlanScheduledOnDate(plan, yesterdayDate, todayDate, true)
    : false;
  const appliesToday = scheduledToday || (isCrossMidnight && scheduledYesterday);

  let status: PlanTodayStatus;
  let isOvernightCarryover = false;
  let occurrenceDate = scheduledToday ? todayDate : yesterdayDate;

  if (completedIds.has(plan.id)) {
    status = 'completed';
    if (isCrossMidnight && !scheduledToday && scheduledYesterday) {
      isOvernightCarryover = true;
      occurrenceDate = yesterdayDate;
    } else if (isCrossMidnight && nowMin < endMin && scheduledYesterday && plan.endedOccurrenceDate !== yesterdayDate) {
      isOvernightCarryover = true;
      occurrenceDate = yesterdayDate;
    }
  } else if (!isCrossMidnight) {
    occurrenceDate = todayDate;
    if (plan.endedOccurrenceDate === todayDate) {
      status = 'ended';
    } else if (nowMin >= startMin && nowMin < endMin) {
      status = 'active';
    } else if (nowMin < startMin) {
      status = 'upcoming';
    } else {
      status = 'ended';
    }
  } else if (nowMin < endMin) {
    if (scheduledYesterday && plan.endedOccurrenceDate !== yesterdayDate) {
      status = 'active';
      isOvernightCarryover = true;
      occurrenceDate = yesterdayDate;
    } else if (scheduledToday) {
      isOvernightCarryover = false;
      occurrenceDate = todayDate;
      status = plan.endedOccurrenceDate === todayDate ? 'ended' : 'upcoming';
    } else {
      isOvernightCarryover = true;
      occurrenceDate = yesterdayDate;
      status = 'ended';
    }
  } else if (nowMin >= startMin) {
    if (scheduledToday) {
      isOvernightCarryover = false;
      occurrenceDate = todayDate;
      status = plan.endedOccurrenceDate === todayDate ? 'ended' : 'active';
    } else {
      isOvernightCarryover = true;
      occurrenceDate = yesterdayDate;
      status = 'ended';
    }
  } else if (scheduledToday) {
    isOvernightCarryover = false;
    occurrenceDate = todayDate;
    status = plan.endedOccurrenceDate === todayDate ? 'ended' : 'upcoming';
  } else {
    isOvernightCarryover = true;
    occurrenceDate = yesterdayDate;
    status = 'ended';
  }

  return {
    plan,
    status,
    label: STATUS_META[status].label,
    tagClass: STATUS_META[status].tagClass,
    isCrossMidnight,
    isOvernightCarryover,
    occurrenceDate,
    scheduledToday,
    scheduledYesterday,
    appliesToday,
    startMin,
    endMin,
  };
}

const STATUS_SORT_RANK: Record<PlanTodayStatus, number> = {
  active: 0,
  upcoming: 1,
  completed: 2,
  ended: 3,
};

export function evaluateTodayPlans(
  plans: PlanItem[],
  completedIds: ReadonlySet<number>,
  now = new Date(),
  todayDate = todayIsoDate(now),
): PlanTodayEvaluation[] {
  return plans
    .filter((p) => p.status === 1)
    .map((p) => evaluatePlanTodayStatus(p, completedIds, now, todayDate))
    .filter((ev) => ev.appliesToday)
    .sort((a, b) => {
      const rankDiff = STATUS_SORT_RANK[a.status] - STATUS_SORT_RANK[b.status];
      if (rankDiff !== 0) return rankDiff;
      if (a.isOvernightCarryover !== b.isOvernightCarryover) {
        return a.isOvernightCarryover ? -1 : 1;
      }
      if (a.startMin !== b.startMin) return a.startMin - b.startMin;
      return a.plan.id - b.plan.id;
    });
}

export function formatPlanTodayRange(ev: PlanTodayEvaluation): string {
  const start = formatTimeShort(ev.plan.startTime);
  const end = formatTimeShort(ev.plan.endTime);
  if (!ev.isCrossMidnight) {
    return `${start} – ${end}`;
  }
  if (ev.isOvernightCarryover || (!ev.scheduledToday && ev.scheduledYesterday)) {
    return `昨日 ${start} – ${end}`;
  }
  return `${start} – 次日 ${end}`;
}

/**
 * 生成今日顶部知行一句话简报（优先级：正在进行 > 下一项待执行 > 全天/今日日程 > 已达成/已结束 > 空态）
 */
export function buildZhixingBrief(
  evaluations: PlanTodayEvaluation[],
  todaySchedules: ScheduleItem[],
): string {
  const activeList = evaluations.filter((e) => e.status === 'active');
  if (activeList.length === 1) {
    const cur = activeList[0];
    const start = formatTimeShort(cur.plan.startTime);
    const end = formatTimeShort(cur.plan.endTime);
    const span = cur.isOvernightCarryover
      ? `昨晚 ${start} 至今日 ${end}`
      : cur.isCrossMidnight
        ? `${start} 至次日 ${end}`
        : `${start}–${end}`;
    return `正在进行「${cur.plan.name}」（${span}），专心就好。`;
  }
  if (activeList.length > 1) {
    return `正在进行「${activeList[0].plan.name}」等 ${activeList.length} 项计划，专心当下。`;
  }

  const upcomingList = evaluations
    .filter((e) => e.status === 'upcoming')
    .sort((a, b) => a.startMin - b.startMin);
  if (upcomingList.length > 0) {
    const next = upcomingList[0];
    const start = formatTimeShort(next.plan.startTime);
    const end = formatTimeShort(next.plan.endTime);
    const span = next.isCrossMidnight ? `${start}–次日 ${end}` : `${start}–${end}`;
    if (upcomingList.length === 1) {
      return `下一项安排是「${next.plan.name}」（${span}）。`;
    }
    return `今日还有 ${upcomingList.length} 项待开始，下一项为「${next.plan.name}」（${span}）。`;
  }

  const allDaySchedules = todaySchedules.filter((s) => s.allDay);
  if (allDaySchedules.length > 0) {
    return allDaySchedules.length === 1
      ? `今天：「${allDaySchedules[0].title}」。`
      : `今天：「${allDaySchedules[0].title}」等 ${allDaySchedules.length} 项全天日程。`;
  }
  if (todaySchedules.length > 0) {
    return todaySchedules.length === 1
      ? `今日日程：「${todaySchedules[0].title}」。`
      : `今日有「${todaySchedules[0].title}」等 ${todaySchedules.length} 项日程。`;
  }

  if (evaluations.length > 0) {
    const completedCount = evaluations.filter((e) => e.status === 'completed').length;
    if (completedCount === evaluations.length) {
      return `今日 ${evaluations.length} 项计划均已达成，辛苦了。`;
    }
    if (completedCount > 0) {
      return `今日安排已告一段落，已达成 ${completedCount} / ${evaluations.length} 项。`;
    }
    return '今天的安排都结束了，好好休息。';
  }

  return '今日纸面清静，按自己的节奏安排即可。';
}
export function formatLocalDeviceTime(value: unknown, now = new Date()): string {
  if (typeof value !== 'string' || !value) return '未知';
  // Older device responses omitted the UTC suffix. Explicit offsets are already absolute.
  const iso = value.trim().replace(' ', 'T');
  const date = new Date(/T.*(?:z|[+-]\d{2}:?\d{2})$/i.test(iso) ? iso : `${iso}Z`);
  return formatLocalDateTime(date, now);
}

export function formatLocalEventTime(value: unknown, now = new Date()): string {
  if (typeof value !== 'string') return '未知';
  // Offset-less behavior timestamps are local wall time.
  return formatLocalDateTime(new Date(value.trim().replace(' ', 'T')), now);
}

export function formatDevicePlatformLabel(platform?: string | null): string {
  switch (platform?.trim().toLowerCase()) {
    case 'web':
      return '网页端';
    case 'android':
      return '手机端';
    case 'ios':
      return 'iOS 端';
    default:
      return platform?.trim() || '未知端';
  }
}

export function formatDeviceLoginLocation(ip?: string | null, location?: string | null): string {
  const cleanIp = ip?.trim() ?? '';
  const rawLoc = location?.trim() ?? '';
  if (!cleanIp) return rawLoc;
  if (!rawLoc || rawLoc === cleanIp) return cleanIp;
  const stripped = rawLoc
    .replaceAll(`(${cleanIp})`, '')
    .replaceAll(`（${cleanIp}）`, '')
    .trim();
  return stripped ? `${cleanIp} · ${stripped}` : cleanIp;
}

function formatLocalDateTime(date: Date, now: Date): string {
  if (Number.isNaN(date.getTime())) return '未知';
  const pad = (part: number) => String(part).padStart(2, '0');
  const day = date.toDateString() === now.toDateString() ? '今天'
    : `${date.getFullYear() === now.getFullYear() ? '' : `${date.getFullYear()}-`}${pad(date.getMonth() + 1)}-${pad(date.getDate())}`;
  return `${day} ${pad(date.getHours())}:${pad(date.getMinutes())}`;
}
