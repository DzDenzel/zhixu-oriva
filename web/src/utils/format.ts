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

export function formatMinutes(minutes: number): string {
  const safe = Math.max(0, Math.round(minutes));
  const h = Math.floor(safe / 60);
  const m = safe % 60;
  if (h === 0) return `${m} 分钟`;
  if (m === 0) return `${h} 小时`;
  return `${h} 小时 ${m} 分`;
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
      const days = (rule.weekdays ?? [])
        .filter((d) => d >= 1 && d <= 7)
        .sort((a, b) => a - b)
        .map((d) => `周${names[d]}`);
      return days.length ? `每周 ${days.join('、')}` : '每周';
    }
    case 'custom':
      return `自定义（${rule.dates?.length ?? 0} 天）`;
    default:
      return rule.type;
  }
}

export function formatScheduleRepeat(raw?: string | null): string {
  if (!raw) return '单次';
  try {
    const parsed = JSON.parse(raw) as {
      type?: string;
      weekdays?: number[];
      days?: number[];
      day?: number;
      month?: number;
    };
    switch (parsed.type) {
      case 'daily':
        return '每天';
      case 'weekly':
        return formatRepeatRule({ type: 'weekly', weekdays: parsed.weekdays ?? parsed.days });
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
  scheduledToday: boolean;
  scheduledYesterday: boolean;
  appliesToday: boolean;
  startMin: number;
  endMin: number;
}

function extractStrictWeekdays(rule: PlanRepeatRule): number[] {
  const raw = Array.isArray(rule.weekdays)
    ? rule.weekdays
    : Array.isArray((rule as Record<string, unknown>).days)
      ? ((rule as Record<string, unknown>).days as unknown[])
      : [];
  const valid: number[] = [];
  for (const item of raw) {
    if (typeof item === 'number' && Number.isInteger(item) && item >= 1 && item <= 7) {
      valid.push(item);
    }
  }
  return valid;
}

/**
 * 判定计划在指定本地日期（YYYY-MM-DD）是否按 repeatRule 安排生效。
 * 支持 daily / weekly（1..7）/ custom（dates）/ once（dates / date / createdAt 兜底）。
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
    const weekdays = rule ? extractStrictWeekdays(rule) : [];
    if (weekdays.length === 0) return true;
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
 * 计算单条启用计划在当前时刻的今日执行状态（BUG-147）：
 * - 优先判定今日已达成（completedIds）；
 * - 同日计划（endMin > startMin）：[startMin, endMin) 正在进行，< startMin 待执行，>= endMin 已结束；
 * - 跨午夜计划（endMin < startMin，如 23:00–08:00）：
 *   - 凌晨延续段 [0, endMin)：若昨日按规则生效则为「正在进行」（除非昨日场次已结束），否则「待执行」；
 *   - 今晚新开段 [startMin, 1440)：若今日按规则生效则为「正在进行」（除非今日场次已结束），否则「已结束」；
 *   - 白日空档 [endMin, startMin)：若今日按规则生效则为「待执行」，若仅昨日单次延续且今晚无安排则为「已结束」。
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

  if (completedIds.has(plan.id)) {
    status = 'completed';
  } else if (!isCrossMidnight) {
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
    if (scheduledYesterday) {
      if (plan.endedOccurrenceDate === yesterdayDate) {
        status = 'ended';
      } else {
        status = 'active';
        isOvernightCarryover = true;
      }
    } else {
      status = 'upcoming';
    }
  } else if (nowMin >= startMin) {
    if (scheduledToday) {
      status = plan.endedOccurrenceDate === todayDate ? 'ended' : 'active';
    } else {
      status = 'ended';
    }
  } else {
    status = scheduledToday ? 'upcoming' : 'ended';
  }

  return {
    plan,
    status,
    label: STATUS_META[status].label,
    tagClass: STATUS_META[status].tagClass,
    isCrossMidnight,
    isOvernightCarryover,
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
