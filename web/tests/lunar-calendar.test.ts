import { describe, expect, it } from 'vitest';
import {
  countInclusiveDays,
  formatLunarTriggerHint,
  formatTodayLunarSummary,
  getChineseCalendarDay,
  getGanzhiYearLabel,
  getMonthCalendarGrid,
} from '../src/utils/lunarCalendar';

describe('offline Chinese lunar calendar, 24 solar terms, and 2024–2027 statutory holidays (CHANGE-074 §4)', () => {
  it('converts Gregorian dates across 1901–2100 including leap months and rejects out-of-range/invalid inputs', () => {
    const startBound = getChineseCalendarDay('1901-02-19');
    expect(startBound?.lunarYear).toBe(1901);
    expect(startBound?.lunarMonth).toBe(1);
    expect(startBound?.lunarDay).toBe(1);
    expect(startBound?.festival).toBe('春节');

    const endBound = getChineseCalendarDay('2100-02-09');
    expect(endBound?.lunarYear).toBe(2100);
    expect(endBound?.lunarMonth).toBe(1);
    expect(endBound?.lunarDay).toBe(1);

    expect(getChineseCalendarDay('1900-12-31')).toBeNull();
    expect(getChineseCalendarDay('2101-01-01')).toBeNull();
    expect(getChineseCalendarDay('2026-02-30')).toBeNull();
    expect(getChineseCalendarDay('not-a-date')).toBeNull();

    // 2020 闰四月初一
    const leap2020 = getChineseCalendarDay('2020-05-23');
    expect(leap2020?.isLeapMonth).toBe(true);
    expect(leap2020?.lunarMonth).toBe(4);
    expect(leap2020?.lunarDay).toBe(1);
    expect(leap2020?.cellLabel).toBe('闰四月');

    // 2023 闰二月初一
    const leap2023 = getChineseCalendarDay('2023-03-22');
    expect(leap2023?.isLeapMonth).toBe(true);
    expect(leap2023?.lunarMonth).toBe(2);
    expect(leap2023?.lunarDay).toBe(1);
    expect(leap2023?.cellLabel).toBe('闰二月');

    // 2025 闰六月初一与前一日六月三十
    const beforeLeap2025 = getChineseCalendarDay('2025-07-24');
    expect(beforeLeap2025?.isLeapMonth).toBe(false);
    expect(beforeLeap2025?.lunarMonth).toBe(6);
    expect(beforeLeap2025?.lunarDay).toBe(30);
    expect(beforeLeap2025?.cellLabel).toBe('三十');

    const leap2025 = getChineseCalendarDay('2025-07-25');
    expect(leap2025?.isLeapMonth).toBe(true);
    expect(leap2025?.lunarMonth).toBe(6);
    expect(leap2025?.lunarDay).toBe(1);
    expect(leap2025?.lunarMonthName).toBe('闰六月');
    expect(leap2025?.cellLabel).toBe('闰六月');
    expect(getGanzhiYearLabel(2025)).toBe('乙巳蛇年');
    expect(getGanzhiYearLabel(2026)).toBe('丙午马年');
  });

  it('resolves traditional festivals including 29-day and 30-day 除夕 and accurate 24 solar terms', () => {
    // 2024 腊月三十除夕 + 正月初一春节
    expect(getChineseCalendarDay('2024-02-09')?.festival).toBe('除夕');
    expect(getChineseCalendarDay('2024-02-10')?.festival).toBe('春节');

    // 2025 腊月廿九除夕 + 正月初一春节 + 端午 + 中秋
    expect(getChineseCalendarDay('2025-01-28')?.festival).toBe('除夕');
    expect(getChineseCalendarDay('2025-01-29')?.festival).toBe('春节');
    expect(getChineseCalendarDay('2025-05-31')?.festival).toBe('端午');
    expect(getChineseCalendarDay('2025-10-06')?.festival).toBe('中秋');

    // 2026 腊月廿九除夕 + 丙午年正月初一春节 + 端午 + 中秋
    expect(getChineseCalendarDay('2026-02-16')?.festival).toBe('除夕');
    expect(getChineseCalendarDay('2026-02-17')?.festival).toBe('春节');
    expect(getChineseCalendarDay('2026-06-19')?.festival).toBe('端午');
    expect(getChineseCalendarDay('2026-09-25')?.festival).toBe('中秋');

    // 2027 GB/T 33661（2027-02-06 23:56 CST 朔）除夕 02-05、春节 02-06
    expect(getChineseCalendarDay('2027-02-05')?.festival).toBe('除夕');
    expect(getChineseCalendarDay('2027-02-06')?.festival).toBe('春节');

    // 二十四节气精度（UTC+8 北京时间）
    expect(getChineseCalendarDay('2025-02-03')?.solarTerm).toBe('立春');
    expect(getChineseCalendarDay('2025-04-04')?.solarTerm).toBe('清明');
    expect(getChineseCalendarDay('2025-06-21')?.solarTerm).toBe('夏至');
    expect(getChineseCalendarDay('2025-12-21')?.solarTerm).toBe('冬至');

    expect(getChineseCalendarDay('2026-02-04')?.solarTerm).toBe('立春');
    expect(getChineseCalendarDay('2026-04-05')?.solarTerm).toBe('清明');
    expect(getChineseCalendarDay('2026-06-21')?.solarTerm).toBe('夏至');
    expect(getChineseCalendarDay('2026-12-22')?.solarTerm).toBe('冬至');

    // 次行标签优先级：节日 > 节气 > 初一月名 > 农历日
    const oct1 = getChineseCalendarDay('2026-10-01')!;
    expect(oct1.cellLabel).toBe('国庆节');
    expect(oct1.cellLabelKind).toBe('festival');

    expect(getChineseCalendarDay('2026-05-02')).toMatchObject({
      badge: 'holiday',
      cellLabel: '劳动节',
      cellLabelKind: 'festival',
    });
    expect(getChineseCalendarDay('2026-05-09')).toMatchObject({
      badge: 'workday',
      cellLabelKind: 'lunar',
    });
    expect(getChineseCalendarDay('2027-02-05')?.cellLabel).toBe('除夕');

    const winterSolstice = getChineseCalendarDay('2026-12-22')!;
    expect(winterSolstice.cellLabel).toBe('冬至');
    expect(winterSolstice.cellLabelKind).toBe('term');
    expect(formatTodayLunarSummary(winterSolstice)).toContain('冬至');

    const lunarNov1 = getChineseCalendarDay('2026-12-09')!;
    expect(lunarNov1.lunarMonth).toBe(11);
    expect(lunarNov1.lunarDay).toBe(1);
    expect(lunarNov1.cellLabel).toBe('冬月');
    expect(lunarNov1.cellLabelKind).toBe('lunar');
  });

  it('matches HKO calendar dates at lunar-month and solar-term boundaries', () => {
    expect(getChineseCalendarDay('2016-07-06')?.solarTerm).toBeNull();
    expect(getChineseCalendarDay('2016-07-07')?.solarTerm).toBe('小暑');
    expect(getChineseCalendarDay('2018-11-07')).toMatchObject({ lunarMonth: 9, lunarDay: 30 });
    expect(getChineseCalendarDay('2018-11-08')).toMatchObject({ lunarMonth: 10, lunarDay: 1 });
    expect(getChineseCalendarDay('2027-02-05')).toMatchObject({ lunarMonth: 12, festival: '除夕' });
    expect(getChineseCalendarDay('2027-02-06')).toMatchObject({ lunarMonth: 1, lunarDay: 1, festival: '春节' });
    expect(getChineseCalendarDay('2030-02-02')).toMatchObject({ lunarMonth: 12, lunarDay: 30, festival: '除夕' });
    expect(getChineseCalendarDay('2030-02-03')).toMatchObject({ lunarMonth: 1, lunarDay: 1, festival: '春节' });
    expect(getChineseCalendarDay('2033-12-22')).toMatchObject({
      lunarMonth: 11,
      lunarDay: 1,
      isLeapMonth: true,
      lunarMonthName: '闰冬月',
    });
  });

  it('includes exactly 24 distinct solar terms each year from 1901 through 2100', () => {
    for (let year = 1901; year <= 2100; year++) {
      const terms: string[] = [];
      for (let month = 1; month <= 12; month++) {
        for (const cell of getMonthCalendarGrid(year, month)) {
          if (cell.isCurrentMonth && cell.info?.solarTerm) terms.push(cell.info.solarTerm);
        }
      }
      expect(terms, `solar-term dates in ${year}`).toHaveLength(24);
      expect(new Set(terms).size, `distinct solar terms in ${year}`).toBe(24);
    }
  });

  it('marks 2024–2027 Chinese statutory holidays (休) and weekend makeup workdays (班)', () => {
    // 2025
    expect(getChineseCalendarDay('2025-01-26')?.badge).toBe('workday');
    expect(getChineseCalendarDay('2025-01-28')?.badge).toBe('holiday');
    expect(getChineseCalendarDay('2025-02-04')?.badge).toBe('holiday');
    expect(getChineseCalendarDay('2025-02-08')?.badge).toBe('workday');
    expect(getChineseCalendarDay('2025-04-27')?.badge).toBe('workday');
    expect(getChineseCalendarDay('2025-05-01')?.badge).toBe('holiday');
    expect(getChineseCalendarDay('2025-09-28')?.badge).toBe('workday');
    expect(getChineseCalendarDay('2025-10-06')?.badge).toBe('holiday');
    expect(getChineseCalendarDay('2025-10-11')?.badge).toBe('workday');

    // 2026
    expect(getChineseCalendarDay('2026-01-01')?.badge).toBe('holiday');
    expect(getChineseCalendarDay('2026-01-04')?.badge).toBe('workday');
    expect(getChineseCalendarDay('2026-02-14')?.badge).toBe('workday');
    expect(getChineseCalendarDay('2026-02-15')?.badge).toBe('holiday');
    expect(getChineseCalendarDay('2026-02-23')?.badge).toBe('holiday');
    expect(getChineseCalendarDay('2026-02-28')?.badge).toBe('workday');
    expect(getChineseCalendarDay('2026-05-05')?.badge).toBe('holiday');
    expect(getChineseCalendarDay('2026-05-09')?.badge).toBe('workday');
    expect(getChineseCalendarDay('2026-09-20')?.badge).toBe('workday');
    expect(getChineseCalendarDay('2026-10-01')?.badge).toBe('holiday');
    expect(getChineseCalendarDay('2026-10-10')?.badge).toBe('workday');

    // 2024 & 2027 spot checks
    expect(getChineseCalendarDay('2024-02-04')?.badge).toBe('workday');
    expect(getChineseCalendarDay('2024-10-01')?.badge).toBe('holiday');
    expect(getChineseCalendarDay('2027-01-31')?.badge).toBe('workday');
    for (let day = 5; day <= 13; day++) {
      expect(getChineseCalendarDay(`2027-02-${String(day).padStart(2, '0')}`)?.badge).toBe('holiday');
    }
    expect(getChineseCalendarDay('2027-02-14')?.badge).toBe('workday');
    expect(getChineseCalendarDay('2027-02-04')?.badge).toBeNull();
    expect(getChineseCalendarDay('2027-02-15')?.badge).toBeNull();
    expect(getChineseCalendarDay('2026-12-02')?.badge).toBeNull();
  });

  it('builds Monday-first month grids and helper summaries accurately', () => {
    const feb2026 = getMonthCalendarGrid(2026, 2);
    expect(feb2026.length % 7).toBe(0);
    // 2026-02-01 is Sunday, so Monday-first grid leads with 2026-01-26
    expect(feb2026[0].isoDate).toBe('2026-01-26');
    expect(feb2026[0].isCurrentMonth).toBe(false);
    expect(feb2026[6].isoDate).toBe('2026-02-01');
    expect(feb2026[6].isCurrentMonth).toBe(true);
    expect(feb2026[6].isWeekend).toBe(true);

    const springFestivalCell = feb2026.find((c) => c.isoDate === '2026-02-17');
    expect(springFestivalCell?.info?.cellLabel).toBe('春节');
    expect(springFestivalCell?.info?.badge).toBe('holiday');

    expect(formatLunarTriggerHint('2026-02-17')).toBe('正月初一 · 春节');
    expect(getChineseCalendarDay(' 2026-04-05\t')).toEqual(getChineseCalendarDay('2026-04-05'));
    expect(getMonthCalendarGrid(2026, 0)).toEqual([]);
    expect(getMonthCalendarGrid(2026, 13)).toEqual([]);
    expect(countInclusiveDays('2026-10-01', '2026-10-07')).toBe(7);
    expect(countInclusiveDays('2026-10-05', '2026-10-05')).toBe(1);
  });

  it('produces strictly non-repeating, continuous lunar days across an entire leap year (2025) and normal year (2026)', () => {
    const seen = new Set<string>();
    let cur = Date.UTC(2025, 0, 1);
    const end = Date.UTC(2026, 11, 31);
    while (cur <= end) {
      const dt = new Date(cur);
      const iso = `${dt.getUTCFullYear()}-${String(dt.getUTCMonth() + 1).padStart(2, '0')}-${String(dt.getUTCDate()).padStart(2, '0')}`;
      const info = getChineseCalendarDay(iso);
      expect(info, `date ${iso} must convert`).not.toBeNull();
      const lunarKey = `${info!.lunarYear}-${info!.lunarMonth}-${info!.isLeapMonth ? 'L' : 'R'}-${info!.lunarDay}`;
      expect(seen.has(lunarKey), `duplicate lunar date ${lunarKey} on ${iso}`).toBe(false);
      seen.add(lunarKey);
      cur += 86_400_000;
    }
    expect(seen.size).toBe(730);
  });
});
