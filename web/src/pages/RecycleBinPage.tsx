import { useEffect, useRef, useState } from 'preact/hooks';
import { ApiError, StaleSessionError, type ApiClient } from '../api/client';
import { Dialog } from '../components/Dialog';
import type { RecycleBin, RecycleKind } from '../types';
import { formatRepeatRule, formatTimeShort } from '../utils/format';

type RecycleTab = 'all' | RecycleKind;

const categories: { kind: RecycleKind; label: string }[] = [
  { kind: 'plans', label: '计划' },
  { kind: 'schedules', label: '日程' },
  { kind: 'journals', label: '日常记录' },
];

const tabs: { key: RecycleTab; label: string }[] = [
  { key: 'all', label: '全部' },
  ...categories.map(({ kind, label }) => ({ key: kind, label })),
];

interface RecycleTarget {
  kind: RecycleKind;
  kindLabel: string;
  id: number;
  version: number;
  name: string;
  subtitle: string;
  purgeAt: string;
}

function buildRecycleTargets(data: RecycleBin | null, tab: RecycleTab): RecycleTarget[] {
  if (!data) return [];
  const items: RecycleTarget[] = [];
  if (tab === 'all' || tab === 'plans') {
    for (const plan of data.plans) {
      items.push({
        kind: 'plans',
        kindLabel: '计划',
        id: plan.id,
        version: plan.version,
        name: plan.name,
        subtitle: `${formatTimeShort(plan.startTime)} – ${formatTimeShort(plan.endTime)} · ${formatRepeatRule(plan.repeatRule)}`,
        purgeAt: plan.purgeAt,
      });
    }
  }
  if (tab === 'all' || tab === 'schedules') {
    for (const schedule of data.schedules) {
      const dateSpan = schedule.startDate === schedule.endDate
        ? schedule.startDate
        : `${schedule.startDate} – ${schedule.endDate}`;
      const timeSpan = schedule.allDay
        ? `${dateSpan} · 全天`
        : `${schedule.startDate} ${formatTimeShort(schedule.startTime)}${schedule.endTime ? ` – ${formatTimeShort(schedule.endTime)}` : ''}`;
      items.push({
        kind: 'schedules',
        kindLabel: '日程',
        id: schedule.id,
        version: schedule.version,
        name: schedule.title,
        subtitle: timeSpan,
        purgeAt: schedule.purgeAt,
      });
    }
  }
  if (tab === 'all' || tab === 'journals') {
    for (const journal of data.journals) {
      const snippet = journal.content.trim().slice(0, 80);
      items.push({
        kind: 'journals',
        kindLabel: '日常记录',
        id: journal.id,
        version: journal.version,
        name: journal.entryDate,
        subtitle: snippet || '（无正文）',
        purgeAt: journal.purgeAt,
      });
    }
  }
  return items;
}

export function RecycleBinPage({ api, revision = 0 }: { api: ApiClient; revision?: number }) {
  const [data, setData] = useState<RecycleBin | null>(null);
  const [tab, setTab] = useState<RecycleTab>('all');
  const [error, setError] = useState('');
  const [status, setStatus] = useState('');
  const [busy, setBusy] = useState(false);
  const [confirm, setConfirm] = useState<RecycleTarget | 'all' | null>(null);
  const [now, setNow] = useState(Date.now);
  const lastLoad = useRef(0);

  async function load() {
    const seq = ++lastLoad.current;
    try {
      const result = await api.listRecycleBin();
      if (seq === lastLoad.current) setData(result);
    } catch (failure) {
      if (seq === lastLoad.current && !(failure instanceof StaleSessionError)) {
        setError(failure instanceof ApiError ? failure.message : '无法读取回收站');
      }
    }
  }

  useEffect(() => {
    void load();
    return () => { lastLoad.current += 1; };
  }, [api, revision]);

  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 60_000);
    return () => clearInterval(timer);
  }, []);

  async function change(operation: 'restore' | 'purge' | 'empty', item?: RecycleTarget) {
    if (busy) return;
    setBusy(true);
    setError('');
    setStatus('');
    try {
      if (operation === 'restore' && item) await api.restoreRecycled(item.kind, item.id, item.version);
      if (operation === 'purge' && item) await api.purgeRecycled(item.kind, item.id, item.version);
      if (operation === 'empty') await api.emptyRecycleBin();
      setStatus(operation === 'restore' ? '已恢复' : operation === 'purge' ? '已永久删除' : '已清空回收站');
    } catch (failure) {
      if (!(failure instanceof StaleSessionError)) {
        setError(failure instanceof ApiError ? failure.message : '操作失败，请重试');
      }
    } finally {
      setConfirm(null);
      await load();
      setBusy(false);
    }
  }

  const totalCount = data ? data.plans.length + data.schedules.length + data.journals.length : 0;
  const countFor = (key: RecycleTab): number => {
    if (!data) return 0;
    return key === 'all' ? totalCount : data[key].length;
  };
  const entries = buildRecycleTargets(data, tab);
  const hasItems = totalCount > 0;
  return <div class="stack-lg">
    <header class="page-header">
      <div>
        <h1 class="page-title">回收站</h1>
        {data && <p class="page-subtitle">移入回收站的项目保留 {data.retentionDays} 天。</p>}
      </div>
      <button class="btn btn-danger" type="button" disabled={!hasItems || busy} onClick={() => setConfirm('all')}>清空回收站</button>
    </header>
    <nav class="row-wrap" aria-label="回收站分类">
      {tabs.map((item) => <button key={item.key} type="button" class="btn btn-tab" disabled={busy}
        aria-pressed={tab === item.key} onClick={() => setTab(item.key)}>
        {data ? `${item.label} (${countFor(item.key)})` : item.label}
      </button>)}
    </nav>
    {error && <p role="alert" class="notice notice-crimson">{error}</p>}
    {status && <p role="status">{status}</p>}
    {!data && !error && <p class="paper-card muted">正在加载回收站…</p>}
    {data && entries.length === 0 && <p class="paper-card muted">{tab === 'all' ? '回收站暂无项目。' : '此分类暂无项目。'}</p>}
    {entries.length > 0 && <ul class="ledger-list recycle-list">
      {entries.map((item) => {
        const remaining = Math.max(0, Date.parse(item.purgeAt) - now);
        const countdown = remaining >= 86_400_000 ? `${Math.ceil(remaining / 86_400_000)} 天`
          : remaining > 0 ? `${Math.ceil(remaining / 3_600_000)} 小时` : '即将清理';
        return <li key={`${item.kind}-${item.id}`} class="ledger-item">
          <div class="ledger-body">
            <div class="row-wrap">
              <span class="tag tag-stone">{item.kindLabel}</span>
              <h2 class="ledger-title">{item.name}</h2>
            </div>
            <p class="ledger-meta">{item.subtitle}</p>
            <p class="ledger-meta">距离自动清理 {countdown}</p>
          </div>
          <div class="row-wrap">
            <button class="btn" type="button" disabled={busy} onClick={() => void change('restore', item)}>恢复</button>
            <button class="btn btn-danger" type="button" disabled={busy} onClick={() => setConfirm(item)}>永久删除</button>
          </div>
        </li>;
      })}
    </ul>}
    {confirm && <Dialog title={confirm === 'all' ? '清空回收站？' : `永久删除「${confirm.name}」？`}
      titleId="recycle-purge-title" onClose={() => { if (!busy) setConfirm(null); }}>
      <p>此操作不可撤销。</p>
      <div class="row-wrap">
        <button class="btn" type="button" disabled={busy} onClick={() => setConfirm(null)} autoFocus>取消</button>
        <button class="btn btn-danger" type="button" disabled={busy}
          onClick={() => void (confirm === 'all' ? change('empty') : change('purge', confirm))}>确认永久删除</button>
      </div>
    </Dialog>}
  </div>;
}
