import { useEffect, useRef, useState } from 'preact/hooks';
import { ApiError, StaleSessionError, type ApiClient } from '../api/client';
import { Dialog } from '../components/Dialog';
import type { RecycleBin, RecycleKind } from '../types';

const categories: { kind: RecycleKind; label: string }[] = [
  { kind: 'plans', label: '计划' },
  { kind: 'schedules', label: '日程' },
  { kind: 'journals', label: '日常记录' },
];

interface RecycleTarget {
  id: number;
  version: number;
  name: string;
  purgeAt: string;
}

export function RecycleBinPage({ api, revision = 0 }: { api: ApiClient; revision?: number }) {
  const [data, setData] = useState<RecycleBin | null>(null);
  const [kind, setKind] = useState<RecycleKind>('plans');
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
      if (operation === 'restore' && item) await api.restoreRecycled(kind, item.id, item.version);
      if (operation === 'purge' && item) await api.purgeRecycled(kind, item.id, item.version);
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

  const entries: RecycleTarget[] = (data?.[kind] ?? []).map((item) => ({
    id: item.id, version: item.version, purgeAt: item.purgeAt,
    name: 'name' in item ? item.name : 'title' in item ? item.title : `${item.entryDate} · ${item.content.slice(0, 60)}`,
  }));
  const hasItems = !!data && categories.some(({ kind: category }) => data[category].length > 0);
  return <div class="stack-lg">
    <header class="page-header">
      <div>
        <h1 class="page-title">回收站</h1>
        {data && <p class="page-subtitle">移入回收站的项目保留 {data.retentionDays} 天。</p>}
      </div>
      <button class="btn btn-danger" type="button" disabled={!hasItems || busy} onClick={() => setConfirm('all')}>清空回收站</button>
    </header>
    <nav class="row-wrap" aria-label="回收站分类">
      {categories.map((category) => <button key={category.kind} type="button" class="btn" disabled={busy}
        aria-pressed={kind === category.kind} onClick={() => setKind(category.kind)}>{category.label}</button>)}
    </nav>
    {error && <p role="alert" class="notice notice-crimson">{error}</p>}
    {status && <p role="status">{status}</p>}
    {!data && !error && <p class="paper-card muted">正在加载回收站…</p>}
    {data && entries.length === 0 && <p class="paper-card muted">此分类暂无项目。</p>}
    {entries.length > 0 && <ul class="ledger-list recycle-list">
      {entries.map((item) => {
        const remaining = Math.max(0, Date.parse(item.purgeAt) - now);
        const countdown = remaining >= 86_400_000 ? `${Math.ceil(remaining / 86_400_000)} 天`
          : remaining > 0 ? `${Math.ceil(remaining / 3_600_000)} 小时` : '即将清理';
        return <li key={item.id} class="ledger-item">
          <div class="ledger-body">
            <h2 class="ledger-title">{item.name}</h2>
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
