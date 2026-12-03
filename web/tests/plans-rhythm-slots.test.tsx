import { render } from 'preact';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { PlansPage } from '../src/pages/PlansPage';
import { RhythmPage } from '../src/pages/RhythmPage';
import type { PlanItem, RhythmSummary } from '../src/types';
import { baseClientStub, flushUi, readCombinedInkCss, useTestContainer } from './viewTestHarness';

describe('v2.5-v2.6 plans toolbar, rhythm distractions, and card harmony', () => {
  const getContainer = useTestContainer();
  let container: HTMLDivElement;
  beforeEach(() => {
    container = getContainer();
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

  it('harmonizes light/dark Rhythm distraction card tokens without black #1a1d1b island and exposes accessible region (CHANGE-074 §1)', async () => {
    const inkCss = readCombinedInkCss();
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
});
