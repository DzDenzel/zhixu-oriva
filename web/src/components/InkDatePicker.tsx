import { useEffect, useRef, useState } from 'preact/hooks';
import { todayIsoDate } from '../utils/format';
import {
  countInclusiveDays,
  formatLunarTriggerHint,
  getChineseCalendarDay,
  getGanzhiYearLabel,
  getMonthCalendarGrid,
  MAX_CALENDAR_YEAR,
  MIN_CALENDAR_YEAR,
  parseIsoParts,
} from '../utils/lunarCalendar';

export type InkDatePickerProps =
  | {
      mode: 'single';
      id?: string;
      label?: string;
      value: string;
      onChange: (isoDate: string) => void;
      allowClear?: boolean;
      placeholder?: string;
      presentation?: 'popover' | 'inline';
      defaultOpen?: boolean;
      ariaLabel?: string;
      todayDate?: string;
    }
  | {
      mode: 'range';
      id?: string;
      label?: string;
      startDate: string;
      endDate: string;
      onRangeChange: (startDate: string, endDate: string) => void;
      allowClear?: boolean;
      placeholder?: string;
      presentation?: 'popover' | 'inline';
      defaultOpen?: boolean;
      ariaLabel?: string;
      todayDate?: string;
    };

const WEEKDAY_HEADERS = ['一', '二', '三', '四', '五', '六', '日'] as const;

function resolveInitialViewMonth(
  props: InkDatePickerProps,
  today: string,
): { year: number; month: number } {
  const anchor = props.mode === 'single' ? props.value.trim() : props.startDate.trim() || props.endDate.trim();
  const parsed = parseIsoParts(anchor || today) ?? parseIsoParts(today);
  if (parsed) {
    return clampYearMonth(parsed.year, parsed.month);
  }
  const now = new Date();
  return clampYearMonth(now.getFullYear(), now.getMonth() + 1);
}

function clampYearMonth(year: number, month: number): { year: number; month: number } {
  let y = year;
  let m = month;
  while (m < 1) {
    m += 12;
    y -= 1;
  }
  while (m > 12) {
    m -= 12;
    y += 1;
  }
  if (y < MIN_CALENDAR_YEAR) return { year: MIN_CALENDAR_YEAR, month: 1 };
  if (y > MAX_CALENDAR_YEAR) return { year: MAX_CALENDAR_YEAR, month: 12 };
  return { year: y, month: m };
}

export function InkDatePicker(props: InkDatePickerProps) {
  const today = props.todayDate?.trim() || todayIsoDate();
  const todayParts = parseIsoParts(today);
  const canSelectToday =
    todayParts !== null && todayParts.year >= MIN_CALENDAR_YEAR && todayParts.year <= MAX_CALENDAR_YEAR;
  const presentation = props.presentation ?? 'popover';
  const [open, setOpen] = useState(Boolean(props.defaultOpen));
  const [view, setView] = useState(() => resolveInitialViewMonth(props, today));
  const [rangeDraftStart, setRangeDraftStart] = useState<string | null>(null);
  const [focusedDate, setFocusedDate] = useState<string | null>(null);
  const wrapRef = useRef<HTMLDivElement>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);

  const selectedStart = (props.mode === 'single' ? props.value : props.startDate).trim();
  const selectedEnd = (props.mode === 'single' ? props.value : props.endDate).trim();

  useEffect(() => {
    setRangeDraftStart(null);
  }, [props.mode]);

  // 当外部受控值切换到新月份且日历未展开时，同步待展开月视图
  useEffect(() => {
    if (open) return;
    const next = resolveInitialViewMonth(props, today);
    setView((prev) => (prev.year === next.year && prev.month === next.month ? prev : next));
  }, [selectedStart, selectedEnd, open, today]);

  // 弹出层点击外部与 Escape 关闭
  useEffect(() => {
    if (!open) return;
    const handleMouseDown = (evt: MouseEvent) => {
      if (presentation !== 'popover') return;
      if (wrapRef.current && !wrapRef.current.contains(evt.target as Node)) {
        setOpen(false);
        setRangeDraftStart(null);
      }
    };
    const handleKeyDown = (evt: KeyboardEvent) => {
      if (evt.key === 'Escape') {
        evt.stopPropagation();
        setOpen(false);
        setRangeDraftStart(null);
        triggerRef.current?.focus();
      }
    };
    document.addEventListener('mousedown', handleMouseDown);
    document.addEventListener('keydown', handleKeyDown);
    return () => {
      document.removeEventListener('mousedown', handleMouseDown);
      document.removeEventListener('keydown', handleKeyDown);
    };
  }, [open, presentation]);

  const cells = getMonthCalendarGrid(view.year, view.month);
  const firstInMonth = cells.find((c) => c.isCurrentMonth)?.info ?? null;
  const lastInMonth = [...cells].reverse().find((c) => c.isCurrentMonth)?.info ?? null;
  const ganzhiHeader =
    firstInMonth && lastInMonth && firstInMonth.lunarYear !== lastInMonth.lunarYear
      ? `${getGanzhiYearLabel(firstInMonth.lunarYear)} · ${getGanzhiYearLabel(lastInMonth.lunarYear)}`
      : firstInMonth
        ? getGanzhiYearLabel(firstInMonth.lunarYear)
        : '';

  const activeDetailIso = focusedDate || selectedStart || today;
  const activeDetail = getChineseCalendarDay(activeDetailIso);

  function shiftMonth(deltaMonths: number) {
    setView((prev) => clampYearMonth(prev.year, prev.month + deltaMonths));
  }

  function handleSelectDate(iso: string) {
    const parsed = parseIsoParts(iso);
    if (!parsed || parsed.year < MIN_CALENDAR_YEAR || parsed.year > MAX_CALENDAR_YEAR) return;
    if (parsed.year !== view.year || parsed.month !== view.month) {
      setView({ year: parsed.year, month: parsed.month });
    }
    setFocusedDate(iso);

    if (props.mode === 'single') {
      props.onChange(iso);
      setOpen(false);
      triggerRef.current?.focus();
      return;
    }

    if (rangeDraftStart === null) {
      setRangeDraftStart(iso);
    } else {
      const start = iso < rangeDraftStart ? iso : rangeDraftStart;
      const end = iso < rangeDraftStart ? rangeDraftStart : iso;
      props.onRangeChange(start, end);
      setRangeDraftStart(null);
      if (presentation === 'popover') {
        setOpen(false);
        triggerRef.current?.focus();
      }
    }
  }

  function handleGoToday() {
    if (!canSelectToday) return;
    setView({ year: todayParts.year, month: todayParts.month });
    setFocusedDate(today);
    if (props.mode === 'single') {
      props.onChange(today);
      if (presentation === 'popover') {
        setOpen(false);
        triggerRef.current?.focus();
      }
    } else {
      setRangeDraftStart(null);
      props.onRangeChange(today, today);
    }
  }

  function handleClear(evt: Event) {
    evt.stopPropagation();
    setRangeDraftStart(null);
    if (props.mode === 'single') {
      props.onChange('');
    } else {
      props.onRangeChange('', '');
    }
    setOpen(false);
  }

  const hasValue = Boolean(selectedStart || selectedEnd);
  let primaryDisplay = props.placeholder || '选择日期';
  let secondaryHint = '';
  let triggerBadge: 'holiday' | 'workday' | null = null;

  if (props.mode === 'single' && selectedStart) {
    primaryDisplay = selectedStart;
    secondaryHint = formatLunarTriggerHint(selectedStart);
    triggerBadge = getChineseCalendarDay(selectedStart)?.badge ?? null;
  } else if (props.mode === 'range' && selectedStart) {
    const effEnd = selectedEnd || selectedStart;
    if (effEnd === selectedStart) {
      primaryDisplay = selectedStart;
      secondaryHint = formatLunarTriggerHint(selectedStart);
      triggerBadge = getChineseCalendarDay(selectedStart)?.badge ?? null;
    } else {
      const days = countInclusiveDays(selectedStart, effEnd);
      primaryDisplay = `${selectedStart} ~ ${effEnd}`;
      secondaryHint = `共 ${days} 天`;
    }
  }

  const triggerAriaLabel =
    props.ariaLabel ||
    (props.label ? `${props.label}：${primaryDisplay}` : `选择日期：${primaryDisplay}`);

  const calendarPanel = open && (
    <div
      class={
        presentation === 'inline'
          ? 'ink-calendar-panel is-inline'
          : 'ink-calendar-panel is-popover'
      }
      role="dialog"
      aria-label={props.label ? `${props.label}月历` : '农历月历选择器'}
    >
      <div class="ink-calendar-head">
        <div class="ink-calendar-nav">
          <button
            type="button"
            class="ink-cal-nav-btn"
            aria-label="上一年"
            title="上一年"
            onClick={() => shiftMonth(-12)}
          >
            «
          </button>
          <button
            type="button"
            class="ink-cal-nav-btn"
            aria-label="上一月"
            title="上一月"
            onClick={() => shiftMonth(-1)}
          >
            ‹
          </button>
        </div>

        <div class="ink-calendar-title-wrap">
          <div class="ink-calendar-title numeral">
            {view.year} 年 {view.month} 月
          </div>
          {ganzhiHeader && <div class="ink-calendar-subtitle">{ganzhiHeader}</div>}
        </div>

        <div class="ink-calendar-nav">
          <button
            type="button"
            class="ink-cal-nav-btn"
            aria-label="下一月"
            title="下一月"
            onClick={() => shiftMonth(1)}
          >
            ›
          </button>
          <button
            type="button"
            class="ink-cal-nav-btn"
            aria-label="下一年"
            title="下一年"
            onClick={() => shiftMonth(12)}
          >
            »
          </button>
        </div>
      </div>

      <div class="ink-calendar-weekdays" aria-hidden="true">
        {WEEKDAY_HEADERS.map((wd, idx) => (
          <span key={wd} class={idx >= 5 ? 'ink-cal-wd is-weekend' : 'ink-cal-wd'}>
            {wd}
          </span>
        ))}
      </div>

      <div class="ink-calendar-grid" role="grid" aria-label={`${view.year} 年 ${view.month} 月`}>
        {cells.map((cell) => {
          const isStart = cell.isoDate === (rangeDraftStart ?? selectedStart);
          const isEnd = rangeDraftStart === null && cell.isoDate === selectedEnd;
          const isSelected = props.mode === 'single' ? isStart : isStart || isEnd;
          const isInRange =
            props.mode === 'range' &&
            rangeDraftStart === null &&
            Boolean(selectedStart && selectedEnd && selectedEnd > selectedStart) &&
            cell.isoDate > selectedStart &&
            cell.isoDate < selectedEnd;
          const isToday = cell.isoDate === today;

          const cellClassNames = ['ink-calendar-cell'];
          if (!cell.isCurrentMonth) cellClassNames.push('is-outside');
          if (cell.isWeekend) cellClassNames.push('is-weekend');
          if (isToday) cellClassNames.push('is-today');
          if (isSelected) cellClassNames.push('is-selected');
          if (props.mode === 'range' && isStart) cellClassNames.push('is-range-start');
          if (props.mode === 'range' && isEnd) cellClassNames.push('is-range-end');
          if (isInRange) cellClassNames.push('is-in-range');

          const info = cell.info;
          const lunarClassNames = ['ink-cal-lunar'];
          if (info?.cellLabelKind === 'festival') lunarClassNames.push('is-festival');
          else if (info?.cellLabelKind === 'term') lunarClassNames.push('is-term');

          const ariaParts = [cell.isoDate];
          if (info) {
            ariaParts.push(`${info.lunarMonthName}${info.lunarDayName}`);
            if (info.festival) ariaParts.push(info.festival);
            if (info.solarTerm && info.solarTerm !== info.festival) ariaParts.push(info.solarTerm);
            if (info.badge === 'holiday' && info.statutoryName && info.statutoryName !== info.festival && info.statutoryName !== info.solarTerm) {
              ariaParts.push(info.statutoryName);
            }
            if (info.badge === 'holiday') ariaParts.push('法定节假日 休');
            if (info.badge === 'workday') ariaParts.push('调休补班 班');
          }

          return (
            <button
              key={cell.isoDate}
              type="button"
              class={cellClassNames.join(' ')}
              data-date={cell.isoDate}
              aria-label={ariaParts.join(' ')}
              aria-pressed={isSelected}
              disabled={!info}
              onMouseEnter={() => setFocusedDate(cell.isoDate)}
              onFocus={() => setFocusedDate(cell.isoDate)}
              onClick={() => handleSelectDate(cell.isoDate)}
            >
              {info?.badge === 'holiday' && (
                <span class="ink-cal-badge is-holiday" aria-hidden="true">
                  休
                </span>
              )}
              {info?.badge === 'workday' && (
                <span class="ink-cal-badge is-workday" aria-hidden="true">
                  班
                </span>
              )}
              <span class="ink-cal-day numeral">{cell.day}</span>
              <span class={lunarClassNames.join(' ')}>{info?.cellLabel ?? ''}</span>
            </button>
          );
        })}
      </div>

      <div class="ink-calendar-foot">
        <div class="ink-calendar-foot-meta">
          {props.mode === 'range' && rangeDraftStart ? (
            <span class="ink-calendar-range-hint">
              已选起日 {rangeDraftStart}，请再点选结束日期
            </span>
          ) : activeDetail ? (
            <span class="ink-calendar-lunar-detail">
              {activeDetail.lunarFullText}
              {activeDetail.festival ? ` · ${activeDetail.festival}` : ''}
              {activeDetail.solarTerm && activeDetail.solarTerm !== activeDetail.festival
                ? ` · ${activeDetail.solarTerm}`
                : ''}
              {activeDetail.badge === 'holiday'
                ? ` · 休（${activeDetail.statutoryName}）`
                : activeDetail.badge === 'workday'
                  ? ` · 班（${activeDetail.statutoryName}）`
                  : ''}
            </span>
          ) : null}
        </div>
        <div class="ink-calendar-foot-actions">
          <button type="button" class="btn btn-sm btn-ghost" disabled={!canSelectToday} onClick={handleGoToday}>
            今天
          </button>
          {props.allowClear && hasValue && (
            <button type="button" class="btn btn-sm btn-ghost" onClick={handleClear}>
              清空
            </button>
          )}
          <button
            type="button"
            class="btn btn-sm"
            onClick={() => {
              setOpen(false);
              setRangeDraftStart(null);
              triggerRef.current?.focus();
            }}
          >
            收起
          </button>
        </div>
      </div>
    </div>
  );

  return (
    <div ref={wrapRef} class="ink-date-picker field">
      {props.label && (
        <span class="field-label" id={props.id ? `${props.id}-label` : undefined}>
          {props.label}
        </span>
      )}
      <div class="ink-date-trigger-row">
        <button
          ref={triggerRef}
          type="button"
          id={props.id}
          class={`ink-date-trigger${open ? ' is-open' : ''}${!hasValue ? ' is-placeholder' : ''}`}
          aria-expanded={open}
          aria-haspopup="dialog"
          aria-label={triggerAriaLabel}
          onClick={() => {
            setOpen((prev) => {
              if (prev) setRangeDraftStart(null);
              return !prev;
            });
          }}
        >
          <span class="ink-date-trigger-copy">
            <span class="ink-date-trigger-main numeral">{primaryDisplay}</span>
            {secondaryHint && <span class="ink-date-trigger-sub">{secondaryHint}</span>}
            {triggerBadge === 'holiday' && <span class="ink-cal-inline-badge is-holiday">休</span>}
            {triggerBadge === 'workday' && <span class="ink-cal-inline-badge is-workday">班</span>}
          </span>
          <span class="ink-date-trigger-caret" aria-hidden="true">
            {open ? '▴' : '▾'}
          </span>
        </button>
        {props.allowClear && hasValue && (
          <button
            type="button"
            class="btn btn-sm btn-ghost ink-date-clear-btn"
            aria-label={props.label ? `清空${props.label}` : '清空日期'}
            onClick={handleClear}
          >
            清空
          </button>
        )}
      </div>
      {calendarPanel}
    </div>
  );
}
