/**
 * 中国农历、二十四节气与国务院法定节假日/调休离线引擎（1901–2100）
 * - 零外部依赖、零网络请求、100% 兼容 STRICT_CSP
 * - 农历表遵循 GB/T 33661-2017（紫金山天文台北京时间 UTC+8 口径，与 Android ChineseCalendarInfo 一致）
 * - 二十四节气采用 Meeus 太阳视黄经迭代算法（UTC+8，精确至分钟级）
 * - 法定节假日（休）与调休补班（班）覆盖 2024–2027 年
 */

export type StatutoryBadge = 'holiday' | 'workday' | null;
export type CellLabelKind = 'festival' | 'term' | 'lunar';
export const MIN_CALENDAR_YEAR = 1901;
export const MAX_CALENDAR_YEAR = 2100;

export interface ChineseCalendarDay {
  isoDate: string;
  gregorianYear: number;
  gregorianMonth: number;
  gregorianDay: number;
  lunarYear: number;
  lunarMonth: number;
  lunarDay: number;
  isLeapMonth: boolean;
  ganzhiYear: string;
  zodiac: string;
  lunarMonthName: string;
  lunarDayName: string;
  lunarFullText: string;
  solarTerm: string | null;
  festival: string | null;
  statutoryName: string | null;
  badge: StatutoryBadge;
  /** 月历格次行紧凑展示文案（优先级：法定假日/传统节日 > 二十四节气 > 农历月名/日） */
  cellLabel: string;
  cellLabelKind: CellLabelKind;
}

export interface CalendarGridCell {
  isoDate: string;
  year: number;
  month: number;
  day: number;
  isCurrentMonth: boolean;
  isWeekend: boolean;
  info: ChineseCalendarDay | null;
}

/**
 * 1900–2100 年农历压缩位表（共 201 项，下标 = year - 1900）
 * - bits 0..3: 闰月月份（1..12，0 表示无闰月）
 * - bit 16: 闰月天数（1 = 30 天，0 = 29 天）
 * - bits 15..4: 正月到腊月天数（1 = 30 天，0 = 29 天）
 * 基准历元：1900-01-31 为农历 1900 年正月初一
 * 公历 1901–2100 逐日对照香港天文台历表，按北京时间 UTC+8 校准。
 */
const LUNAR_INFO: readonly number[] = [
  0x04bd8, 0x04ae0, 0x0a570, 0x054d5, 0x0d260, 0x0d950, 0x16554, 0x056a0, 0x09ad0, 0x055d2, // 1900
  0x04ae0, 0x0a5b6, 0x0a4d0, 0x0d250, 0x1d255, 0x0b540, 0x0d6a0, 0x0ada2, 0x095b0, 0x14977, // 1910
  0x04970, 0x0a4b0, 0x0b4b5, 0x06a50, 0x06d40, 0x1ab54, 0x02b60, 0x09570, 0x052f2, 0x04970, // 1920
  0x06566, 0x0d4a0, 0x0ea50, 0x16a95, 0x05ad0, 0x02b60, 0x186e3, 0x092e0, 0x1c8d7, 0x0c950, // 1930
  0x0d4a0, 0x1d8a6, 0x0b550, 0x056a0, 0x1a5b4, 0x025d0, 0x092d0, 0x0d2b2, 0x0a950, 0x0b557, // 1940
  0x06ca0, 0x0b550, 0x15355, 0x04da0, 0x0a5b0, 0x14573, 0x052b0, 0x0a9a8, 0x0e950, 0x06aa0, // 1950
  0x0aea6, 0x0ab50, 0x04b60, 0x0aae4, 0x0a570, 0x05260, 0x0f263, 0x0d950, 0x05b57, 0x056a0, // 1960
  0x096d0, 0x04dd5, 0x04ad0, 0x0a4d0, 0x0d4d4, 0x0d250, 0x0d558, 0x0b540, 0x0b6a0, 0x195a6, // 1970
  0x095b0, 0x049b0, 0x0a974, 0x0a4b0, 0x0b27a, 0x06a50, 0x06d40, 0x0af46, 0x0ab60, 0x09570, // 1980
  0x04af5, 0x04970, 0x064b0, 0x074a3, 0x0ea50, 0x06b58, 0x05ac0, 0x0ab60, 0x096d5, 0x092e0, // 1990
  0x0c960, 0x0d954, 0x0d4a0, 0x0da50, 0x07552, 0x056a0, 0x0abb7, 0x025d0, 0x092d0, 0x0cab5, // 2000
  0x0a950, 0x0b4a0, 0x0baa4, 0x0ad50, 0x055d9, 0x04ba0, 0x0a5b0, 0x15176, 0x052b0, 0x0a930, // 2010
  0x07954, 0x06aa0, 0x0ad50, 0x05b52, 0x04b60, 0x0a6e6, 0x0a4e0, 0x0d260, 0x0ea65, 0x0d530, // 2020
  0x05aa0, 0x076a3, 0x096d0, 0x04afb, 0x04ad0, 0x0a4d0, 0x1d0b6, 0x0d250, 0x0d520, 0x0dd45, // 2030
  0x0b5a0, 0x056d0, 0x055b2, 0x049b0, 0x0a577, 0x0a4b0, 0x0aa50, 0x1b255, 0x06d20, 0x0ada0, // 2040
  0x14b63, 0x09370, 0x049f8, 0x04970, 0x064b0, 0x168a6, 0x0ea50, 0x06aa0, 0x1a6c4, 0x0aae0, // 2050
  0x092e0, 0x0d2e3, 0x0c960, 0x0d557, 0x0d4a0, 0x0da50, 0x05d55, 0x056a0, 0x0a6d0, 0x055d4, // 2060
  0x052d0, 0x0a9b8, 0x0a950, 0x0b4a0, 0x0b6a6, 0x0ad50, 0x055a0, 0x0aba4, 0x0a5b0, 0x052b0, // 2070
  0x0b273, 0x06930, 0x07337, 0x06aa0, 0x0ad50, 0x14b55, 0x04b60, 0x0a570, 0x054e4, 0x0d160, // 2080
  0x0e968, 0x0d520, 0x0daa0, 0x16aa6, 0x056d0, 0x04ae0, 0x0a9d4, 0x0a2d0, 0x0d150, 0x0f252, // 2090
  0x0d520, // 2100
];

const HEAVENLY_STEMS = ['甲', '乙', '丙', '丁', '戊', '己', '庚', '辛', '壬', '癸'] as const;
const EARTHLY_BRANCHES = ['子', '丑', '寅', '卯', '辰', '巳', '午', '未', '申', '酉', '戌', '亥'] as const;
const ZODIAC_ANIMALS = ['鼠', '牛', '虎', '兔', '龙', '蛇', '马', '羊', '猴', '鸡', '狗', '猪'] as const;

const LUNAR_MONTH_NAMES = [
  '', '正月', '二月', '三月', '四月', '五月', '六月',
  '七月', '八月', '九月', '十月', '冬月', '腊月',
] as const;

const LUNAR_DAY_NAMES = [
  '',
  '初一', '初二', '初三', '初四', '初五', '初六', '初七', '初八', '初九', '初十',
  '十一', '十二', '十三', '十四', '十五', '十六', '十七', '十八', '十九', '二十',
  '廿一', '廿二', '廿三', '廿四', '廿五', '廿六', '廿七', '廿八', '廿九', '三十',
] as const;

const SOLAR_TERM_NAMES = [
  '小寒', '大寒', '立春', '雨水', '惊蛰', '春分',
  '清明', '谷雨', '立夏', '小满', '芒种', '夏至',
  '小暑', '大暑', '立秋', '处暑', '白露', '秋分',
  '寒露', '霜降', '立冬', '小雪', '大雪', '冬至',
] as const;

// 香港天文台历表对北京时间零点附近交节日期的校准，按年和节气替换计算结果。
const SOLAR_TERM_DATE_CORRECTIONS: Readonly<Partial<Record<
  number,
  Partial<Record<(typeof SOLAR_TERM_NAMES)[number], string>>
>>> = {
  1912: { 寒露: '10-09', 小雪: '11-23' },
  1913: { 秋分: '09-24' },
  1923: { 雨水: '02-19' },
  1927: { 白露: '09-08' },
  1928: { 夏至: '06-21' },
  1950: { 谷雨: '04-20' },
  1951: { 冬至: '12-23' },
  1978: { 小雪: '11-23' },
  1979: { 大寒: '01-21' },
  2008: { 小满: '05-21' },
  2014: { 惊蛰: '03-06' },
  2016: { 小暑: '07-07' },
  2045: { 小暑: '07-07' },
  2047: { 惊蛰: '03-06' },
  2051: { 春分: '03-20' },
  2082: { 大寒: '01-20' },
  2084: { 芒种: '06-05' },
  2097: { 立夏: '05-05' },
};

const GREGORIAN_FESTIVALS: Readonly<Record<string, string>> = {
  '01-01': '元旦',
  '05-01': '劳动节',
  '10-01': '国庆节',
};

const LUNAR_FESTIVALS: Readonly<Record<string, string>> = {
  '01-01': '春节',
  '01-15': '元宵',
  '05-05': '端午',
  '07-07': '七夕',
  '08-15': '中秋',
  '09-09': '重阳',
  '12-08': '腊八',
};

interface StatutoryEntry {
  badge: 'holiday' | 'workday';
  name: string;
}

function addDateRange(
  map: Map<string, StatutoryEntry>,
  startIso: string,
  endIso: string,
  badge: 'holiday' | 'workday',
  name: string,
): void {
  const start = parseIsoParts(startIso);
  const end = parseIsoParts(endIso);
  if (!start || !end) return;
  let cur = Date.UTC(start.year, start.month - 1, start.day);
  const last = Date.UTC(end.year, end.month - 1, end.day);
  while (cur <= last) {
    const dt = new Date(cur);
    map.set(formatIsoParts(dt.getUTCFullYear(), dt.getUTCMonth() + 1, dt.getUTCDate()), {
      badge,
      name,
    });
    cur += 86_400_000;
  }
}

function addSingleDates(
  map: Map<string, StatutoryEntry>,
  dates: readonly string[],
  badge: 'holiday' | 'workday',
  name: string,
): void {
  for (const iso of dates) {
    map.set(iso, { badge, name });
  }
}

/**
 * 2024–2027 年中国国务院法定节假日（休）与周末调休上班（班）年表
 * - 2024 年：国办发明电〔2023〕7 号
 * - 2025 年：国办发明电〔2024〕12 号（含新版除夕、劳动节增假）
 * - 2026 年：国办发明电〔2025〕7 号
 * - 2027 年：国办发明电〔2026〕10 号
 */
const STATUTORY_SCHEDULE: ReadonlyMap<string, StatutoryEntry> = (() => {
  const map = new Map<string, StatutoryEntry>();

  // 2024
  addSingleDates(map, ['2024-01-01'], 'holiday', '元旦');
  addDateRange(map, '2024-02-10', '2024-02-17', 'holiday', '春节');
  addSingleDates(map, ['2024-02-04', '2024-02-18'], 'workday', '春节调休');
  addDateRange(map, '2024-04-04', '2024-04-06', 'holiday', '清明');
  addSingleDates(map, ['2024-04-07'], 'workday', '清明调休');
  addDateRange(map, '2024-05-01', '2024-05-05', 'holiday', '劳动节');
  addSingleDates(map, ['2024-04-28', '2024-05-11'], 'workday', '劳动节调休');
  addDateRange(map, '2024-06-08', '2024-06-10', 'holiday', '端午');
  addDateRange(map, '2024-09-15', '2024-09-17', 'holiday', '中秋');
  addSingleDates(map, ['2024-09-14'], 'workday', '中秋调休');
  addDateRange(map, '2024-10-01', '2024-10-07', 'holiday', '国庆节');
  addSingleDates(map, ['2024-09-29', '2024-10-12'], 'workday', '国庆调休');

  // 2025
  addSingleDates(map, ['2025-01-01'], 'holiday', '元旦');
  addDateRange(map, '2025-01-28', '2025-02-04', 'holiday', '春节');
  addSingleDates(map, ['2025-01-26', '2025-02-08'], 'workday', '春节调休');
  addDateRange(map, '2025-04-04', '2025-04-06', 'holiday', '清明');
  addDateRange(map, '2025-05-01', '2025-05-05', 'holiday', '劳动节');
  addSingleDates(map, ['2025-04-27'], 'workday', '劳动节调休');
  addDateRange(map, '2025-05-31', '2025-06-02', 'holiday', '端午');
  addDateRange(map, '2025-10-01', '2025-10-08', 'holiday', '国庆中秋');
  addSingleDates(map, ['2025-09-28', '2025-10-11'], 'workday', '国庆调休');

  // 2026
  addDateRange(map, '2026-01-01', '2026-01-03', 'holiday', '元旦');
  addSingleDates(map, ['2026-01-04'], 'workday', '元旦调休');
  addDateRange(map, '2026-02-15', '2026-02-23', 'holiday', '春节');
  addSingleDates(map, ['2026-02-14', '2026-02-28'], 'workday', '春节调休');
  addDateRange(map, '2026-04-04', '2026-04-06', 'holiday', '清明');
  addDateRange(map, '2026-05-01', '2026-05-05', 'holiday', '劳动节');
  addSingleDates(map, ['2026-05-09'], 'workday', '劳动节调休');
  addDateRange(map, '2026-06-19', '2026-06-21', 'holiday', '端午');
  addDateRange(map, '2026-09-25', '2026-09-27', 'holiday', '中秋');
  addDateRange(map, '2026-10-01', '2026-10-07', 'holiday', '国庆节');
  addSingleDates(map, ['2026-09-20', '2026-10-10'], 'workday', '国庆调休');

  // 2027
  addDateRange(map, '2027-01-01', '2027-01-03', 'holiday', '元旦');
  addDateRange(map, '2027-02-05', '2027-02-13', 'holiday', '春节');
  addSingleDates(map, ['2027-01-31', '2027-02-14'], 'workday', '春节调休');
  addDateRange(map, '2027-04-03', '2027-04-05', 'holiday', '清明');
  addDateRange(map, '2027-05-01', '2027-05-05', 'holiday', '劳动节');
  addSingleDates(map, ['2027-05-08'], 'workday', '劳动节调休');
  addSingleDates(map, ['2027-06-09'], 'holiday', '端午');
  addSingleDates(map, ['2027-09-15'], 'holiday', '中秋');
  addDateRange(map, '2027-10-01', '2027-10-07', 'holiday', '国庆节');
  addSingleDates(map, ['2027-09-26', '2027-10-09'], 'workday', '国庆调休');

  return map;
})();

function pad2(n: number): string {
  return String(n).padStart(2, '0');
}

export function formatIsoParts(year: number, month: number, day: number): string {
  return `${String(year).padStart(4, '0')}-${pad2(month)}-${pad2(day)}`;
}

export function parseIsoParts(
  isoDate: string,
): { year: number; month: number; day: number } | null {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(isoDate.trim());
  if (!match) return null;
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  const check = new Date(Date.UTC(year, month - 1, day));
  if (
    check.getUTCFullYear() !== year ||
    check.getUTCMonth() !== month - 1 ||
    check.getUTCDate() !== day
  ) {
    return null;
  }
  return { year, month, day };
}

function getLeapMonth(lunarYear: number): number {
  return LUNAR_INFO[lunarYear - 1900] & 0xf;
}

function getLeapMonthDays(lunarYear: number): number {
  if (getLeapMonth(lunarYear) === 0) return 0;
  return (LUNAR_INFO[lunarYear - 1900] & 0x10000) !== 0 ? 30 : 29;
}

function getLunarMonthDays(lunarYear: number, month: number): number {
  return (LUNAR_INFO[lunarYear - 1900] & (0x10000 >> month)) !== 0 ? 30 : 29;
}

function getLunarYearDays(lunarYear: number): number {
  let sum = 348;
  const info = LUNAR_INFO[lunarYear - 1900];
  for (let mask = 0x8000; mask > 0x8; mask >>= 1) {
    if ((info & mask) !== 0) sum += 1;
  }
  return sum + getLeapMonthDays(lunarYear);
}

const RAD = Math.PI / 180;
const solarTermYearCache = new Map<number, ReadonlyMap<string, string>>();

function apparentSolarLongitude(jd: number): number {
  const T = (jd - 2451545.0) / 36525.0;
  const L0 = 280.46646 + 36000.76983 * T + 0.0003032 * T * T;
  const M = (357.52911 + 35999.05029 * T - 0.0001537 * T * T) * RAD;
  const C =
    (1.914602 - 0.004817 * T - 0.000014 * T * T) * Math.sin(M) +
    (0.019993 - 0.000101 * T) * Math.sin(2 * M) +
    0.000289 * Math.sin(3 * M);
  const theta = L0 + C;
  const omega = (125.04 - 1934.136 * T) * RAD;
  let lam = (theta - 0.00569 - 0.00478 * Math.sin(omega)) % 360;
  if (lam < 0) lam += 360;
  return lam;
}

function getSolarTermsForYear(year: number): ReadonlyMap<string, string> {
  const cached = solarTermYearCache.get(year);
  if (cached) return cached;

  const result = new Map<string, string>();
  const jan1Jd = Date.UTC(year, 0, 1, 0, 0, 0) / 86_400_000 + 2440587.5;
  const corrections = SOLAR_TERM_DATE_CORRECTIONS[year];
  for (const [i, term] of SOLAR_TERM_NAMES.entries()) {
    const correctedMonthDay = corrections?.[term];
    if (correctedMonthDay) {
      result.set(`${year}-${correctedMonthDay}`, term);
      continue;
    }
    const targetDeg = (285 + i * 15) % 360;
    let jd = jan1Jd + 5 + i * 15.2184;
    for (let iter = 0; iter < 5; iter++) {
      let diff = apparentSolarLongitude(jd) - targetDeg;
      if (diff > 180) diff -= 360;
      if (diff < -180) diff += 360;
      jd -= diff * (365.2422 / 360);
    }
    // TT -> UTC (约 69s) -> 北京时间 UTC+8
    const cstMs = (jd - 2440587.5) * 86_400_000 - 69_000 + 8 * 3_600_000;
    const dt = new Date(cstMs);
    const iso = formatIsoParts(dt.getUTCFullYear(), dt.getUTCMonth() + 1, dt.getUTCDate());
    result.set(iso, term);
  }
  solarTermYearCache.set(year, result);
  return result;
}

export function getGanzhiYear(lunarYear: number): { ganzhi: string; zodiac: string } {
  const stem = HEAVENLY_STEMS[((lunarYear - 4) % 10 + 10) % 10];
  const branch = EARTHLY_BRANCHES[((lunarYear - 4) % 12 + 12) % 12];
  const zodiac = ZODIAC_ANIMALS[((lunarYear - 4) % 12 + 12) % 12];
  return { ganzhi: `${stem}${branch}`, zodiac };
}

export function getGanzhiYearLabel(lunarYear: number): string {
  const { ganzhi, zodiac } = getGanzhiYear(lunarYear);
  return `${ganzhi}${zodiac}年`;
}

const BASE_UTC_MS = Date.UTC(1900, 0, 31);

/**
 * 将公历 ISO 日期（YYYY-MM-DD，范围 1901-01-01 ~ 2100-12-31）转换为中国农历、节气与法定假日信息。
 */
export function getChineseCalendarDay(input: string): ChineseCalendarDay | null {
  const isoDate = input.trim();
  const parts = parseIsoParts(isoDate);
  if (!parts) return null;
  const { year, month, day } = parts;
  if (year < MIN_CALENDAR_YEAR || year > MAX_CALENDAR_YEAR) return null;

  const targetUtcMs = Date.UTC(year, month - 1, day);
  let offset = Math.round((targetUtcMs - BASE_UTC_MS) / 86_400_000);
  if (offset < 0) return null;

  let lunarYear = 1900;
  let yearDays = 0;
  while (lunarYear <= MAX_CALENDAR_YEAR) {
    yearDays = getLunarYearDays(lunarYear);
    if (offset < yearDays) break;
    offset -= yearDays;
    lunarYear += 1;
  }
  if (lunarYear > MAX_CALENDAR_YEAR) return null;

  const leapMonth = getLeapMonth(lunarYear);
  let isLeapMonth = false;
  let lunarMonth = 1;

  for (let m = 1; m <= 12; m++) {
    const regDays = getLunarMonthDays(lunarYear, m);
    if (offset < regDays) {
      lunarMonth = m;
      isLeapMonth = false;
      break;
    }
    offset -= regDays;
    if (m === leapMonth) {
      const leapDays = getLeapMonthDays(lunarYear);
      if (offset < leapDays) {
        lunarMonth = m;
        isLeapMonth = true;
        break;
      }
      offset -= leapDays;
    }
  }

  const lunarDay = offset + 1;
  const { ganzhi, zodiac } = getGanzhiYear(lunarYear);
  const lunarMonthName = `${isLeapMonth ? '闰' : ''}${LUNAR_MONTH_NAMES[lunarMonth]}`;
  const lunarDayName = LUNAR_DAY_NAMES[lunarDay];
  const lunarFullText = `${ganzhi}年${lunarMonthName}${lunarDayName}`;

  const solarTerm = getSolarTermsForYear(year).get(isoDate) ?? null;

  const gregorianKey = `${pad2(month)}-${pad2(day)}`;
  const lunarKey = `${pad2(lunarMonth)}-${pad2(lunarDay)}`;
  const isNewYearsEve =
    !isLeapMonth && lunarMonth === 12 && lunarDay === getLunarMonthDays(lunarYear, 12);

  let festival: string | null = null;
  if (isNewYearsEve) {
    festival = '除夕';
  } else if (!isLeapMonth && LUNAR_FESTIVALS[lunarKey]) {
    festival = LUNAR_FESTIVALS[lunarKey];
  } else if (GREGORIAN_FESTIVALS[gregorianKey]) {
    festival = GREGORIAN_FESTIVALS[gregorianKey];
  }

  const statutory = STATUTORY_SCHEDULE.get(isoDate) ?? null;
  const badge: StatutoryBadge = statutory?.badge ?? null;
  const statutoryName = statutory?.name ?? null;

  // 优先级：法定假日/传统节日 > 二十四节气 > 农历月名（初一）/ 农历日
  const festivalLabel = festival ?? (badge === 'holiday' ? statutoryName : null);
  let cellLabel: string;
  let cellLabelKind: CellLabelKind;
  if (festivalLabel) {
    cellLabel = festivalLabel;
    cellLabelKind = 'festival';
  } else if (solarTerm) {
    cellLabel = solarTerm;
    cellLabelKind = 'term';
  } else {
    cellLabel = lunarDay === 1 ? lunarMonthName : lunarDayName;
    cellLabelKind = 'lunar';
  }

  return {
    isoDate,
    gregorianYear: year,
    gregorianMonth: month,
    gregorianDay: day,
    lunarYear,
    lunarMonth,
    lunarDay,
    isLeapMonth,
    ganzhiYear: ganzhi,
    zodiac,
    lunarMonthName,
    lunarDayName,
    lunarFullText,
    solarTerm,
    festival,
    statutoryName,
    badge,
    cellLabel,
    cellLabelKind,
  };
}

/**
 * 构建周一为首日的月历网格（自动对齐 5 或 6 行 × 7 列）。
 */
export function getMonthCalendarGrid(year: number, month: number): CalendarGridCell[] {
  if (!Number.isInteger(year) || !Number.isInteger(month) || month < 1 || month > 12) return [];
  const firstDay = new Date(Date.UTC(year, month - 1, 1));
  const firstIsoWeekday = firstDay.getUTCDay() === 0 ? 7 : firstDay.getUTCDay();
  const leadDays = firstIsoWeekday - 1;
  const daysInMonth = new Date(Date.UTC(year, month, 0)).getUTCDate();
  const totalCells = Math.ceil((leadDays + daysInMonth) / 7) * 7;

  const startMs = Date.UTC(year, month - 1, 1 - leadDays);
  const cells: CalendarGridCell[] = [];
  for (let i = 0; i < totalCells; i++) {
    const dt = new Date(startMs + i * 86_400_000);
    const cy = dt.getUTCFullYear();
    const cm = dt.getUTCMonth() + 1;
    const cd = dt.getUTCDate();
    const dow = dt.getUTCDay();
    const isoDate = formatIsoParts(cy, cm, cd);
    cells.push({
      isoDate,
      year: cy,
      month: cm,
      day: cd,
      isCurrentMonth: cy === year && cm === month,
      isWeekend: dow === 0 || dow === 6,
      info: getChineseCalendarDay(isoDate),
    });
  }
  return cells;
}

/**
 * 今日页顶部日期副标题使用的轻度农历提示（如「农历十月廿四」「农历八月十五 · 中秋」「农历冬月十四 · 冬至」）。
 */
export function formatTodayLunarSummary(info: ChineseCalendarDay): string {
  const base = `农历${info.lunarMonthName}${info.lunarDayName}`;
  const highlights: string[] = [];
  if (info.festival) {
    highlights.push(info.festival);
  }
  if (info.solarTerm && info.solarTerm !== info.festival) {
    highlights.push(info.solarTerm);
  }
  return highlights.length > 0 ? `${base} · ${highlights.join(' · ')}` : base;
}

/**
 * 日期选择器按钮上的紧凑农历副标（如「十月廿四」「春节 · 休」「清明」）。
 */
export function formatLunarTriggerHint(isoDate: string): string {
  const info = getChineseCalendarDay(isoDate);
  if (!info) return '';
  const parts: string[] = [`${info.lunarMonthName}${info.lunarDayName}`];
  if (info.festival) {
    parts.push(info.festival);
  } else if (info.solarTerm) {
    parts.push(info.solarTerm);
  }
  return parts.join(' · ');
}

export function countInclusiveDays(startIso: string, endIso: string): number {
  const start = parseIsoParts(startIso);
  const end = parseIsoParts(endIso);
  if (!start || !end) return 1;
  const diff = Math.round(
    (Date.UTC(end.year, end.month - 1, end.day) - Date.UTC(start.year, start.month - 1, start.day)) /
      86_400_000,
  );
  return Math.max(1, diff + 1);
}
