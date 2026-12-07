import { useEffect, useRef, useState } from 'preact/hooks';
import { DeleteDialog } from '../components/Dialog';
import type { ApiClient } from '../api/client';
import { ApiError, StaleSessionError } from '../api/client';
import { ConflictModal, type ConflictFieldRow } from '../components/ConflictModal';
import { InkDatePicker } from '../components/InkDatePicker';
import type { JournalItem, JournalUpsertPayload } from '../types';
import { buildSafeJournalMarkdown, triggerTextDownload } from '../utils/export';
import { todayIsoDate } from '../utils/format';
import { formatLunarTriggerHint } from '../utils/lunarCalendar';

export interface JournalPageProps {
  revision?: number;
  api: ApiClient;
  onNotify: (text: string, tone?: 'ok' | 'warn' | 'error') => void;
}

const PRESET_MOODS = ['平静', '专注', '愉悦', '充实', '疲惫', '焦虑'];

interface JournalFormState {
  id: number | null;
  version: number | null;
  clientId: string | null;
  entryDate: string;
  mood: string;
  tagsInput: string;
  content: string;
}

function emptyJournalForm(): JournalFormState {
  return {
    id: null,
    version: null,
    clientId: null,
    entryDate: todayIsoDate(),
    mood: '平静',
    tagsInput: '',
    content: '',
  };
}

function fromJournalItem(item: JournalItem): JournalFormState {
  return {
    id: item.id,
    version: item.version,
    clientId: item.clientId ?? null,
    entryDate: item.entryDate,
    mood: item.mood ?? '',
    tagsInput: (item.tags ?? []).join(', '),
    content: item.content,
  };
}

function parseTagsInput(raw: string): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const part of raw.split(/[,，\s]+/)) {
    const trimmed = part.trim();
    if (!trimmed || seen.has(trimmed)) continue;
    seen.add(trimmed);
    out.push(trimmed.slice(0, 20));
    if (out.length >= 8) break;
  }
  return out;
}

function toJournalPayload(form: JournalFormState): JournalUpsertPayload {
  return {
    clientId: form.clientId || undefined,
    entryDate: form.entryDate,
    mood: form.mood.trim() ? form.mood.trim().slice(0, 24) : null,
    tags: parseTagsInput(form.tagsInput),
    content: form.content,
  };
}

export function JournalPage({ revision = 0, api, onNotify }: JournalPageProps) {
  const [entries, setEntries] = useState<JournalItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [errorText, setErrorText] = useState<string | null>(null);

  const [fromDate, setFromDate] = useState('');
  const [toDate, setToDate] = useState('');
  const [moodFilter, setMoodFilter] = useState('');
  const [keyword, setKeyword] = useState('');

  const [editorOpen, setEditorOpen] = useState(false);
  const [form, setForm] = useState<JournalFormState>(emptyJournalForm());
  const [pendingDelete, setPendingDelete] = useState<JournalItem | null>(null);
  const [saving, setSaving] = useState(false);
  const [conflictServer, setConflictServer] = useState<JournalItem | null>(null);

  const loadSequence = useRef(0);

  async function loadEntries(silent = false) {
    const sequence = ++loadSequence.current;
    const generation = api.getSessionGeneration();
    const current = () => sequence === loadSequence.current && api.isGenerationCurrent(generation);
    if (!silent) {
      setLoading(true);
      setErrorText(null);
    }
    try {
      const list = await api.listJournals();
      if (current()) setEntries(list);
    } catch (err) {
      if (err instanceof ApiError && !err.isUnauthorized && current()) {
        setErrorText(err.message);
      }
    } finally {
      if (current()) setLoading(false);
    }
  }

  function closeEditor() {
    setEditorOpen(false);
    setForm(emptyJournalForm());
    setConflictServer(null);
  }

  const lastRevision = useRef(revision);
  useEffect(() => {
    if (lastRevision.current === revision) return;
    lastRevision.current = revision;
    void loadEntries(true);
  }, [revision]);

  useEffect(() => {
    void loadEntries();
  }, []);

  async function handleSubmit(evt?: Event, overrideVersion?: number) {
    evt?.preventDefault();
    if (!form.content.trim()) {
      onNotify('请填写日常记录正文', 'warn');
      return;
    }
    setSaving(true);
    try {
      const payload = toJournalPayload(form);
      if (form.id === null) {
        await api.createJournal(payload);
        onNotify('已保存日常记录');
      } else {
        await api.updateJournal(form.id, overrideVersion ?? form.version ?? 0, payload);
        onNotify('已更新日常记录');
      }
      closeEditor();
      await loadEntries();
    } catch (err) {
      if (err instanceof ApiError && err.isConflict && form.id !== null) {
        try {
          const latestList = await api.listJournals();
          setEntries(latestList);
          const latest = latestList.find((j) => j.id === form.id) ?? null;
          setConflictServer(latest);
          if (!latest) {
            onNotify('该记录已在其他设备删除', 'warn');
            closeEditor();
          }
        } catch {
          onNotify('内容已在其他设备上更新，请刷新后重试', 'warn');
        }
      } else if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
      }
    } finally {
      setSaving(false);
    }
  }

  async function handleDelete(item: JournalItem) {
    const generation = api.getSessionGeneration();
    try {
      await api.deleteJournal(item.id, item.version);
      if (!api.isGenerationCurrent(generation)) return;
      loadSequence.current += 1;
      setLoading(false);
      setEntries((prev) => prev.filter((e) => e.id !== item.id));
      if (form.id === item.id) closeEditor();
      onNotify('已将该条日常记录移入回收站');
    } catch (err) {
      if (err instanceof ApiError && err.isConflict) {
        onNotify('记录已在其他设备上更新，已刷新列表', 'warn');
        await loadEntries();
      } else if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
      }
    }
  }

  async function handleServerExportMarkdown() {
    const gen = api.getSessionGeneration();
    try {
      const md = await api.exportJournalsMarkdown();
      if (!api.isGenerationCurrent(gen)) return;
      triggerTextDownload(
        `oriva-journals-${todayIsoDate()}.md`,
        md,
        'text/markdown;charset=utf-8',
      );
      onNotify('已导出全部日常记录');
    } catch (err) {
      if (err instanceof StaleSessionError) return;
      if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
      }
    }
  }

  function handleFilteredExportMarkdown() {
    const md = buildSafeJournalMarkdown(filteredEntries);
    triggerTextDownload(
      `oriva-journals-filtered-${todayIsoDate()}.md`,
      md,
      'text/markdown;charset=utf-8',
    );
    onNotify(`已导出当前筛选结果（${filteredEntries.length} 条记录）`);
  }

  const moods = [...new Set([...PRESET_MOODS, ...entries.flatMap((item) => item.mood ? [item.mood] : [])])];
  const filteredEntries = entries.filter((item) => {
    if ((fromDate && item.entryDate < fromDate) || (toDate && item.entryDate > toDate)) return false;
    if (moodFilter && item.mood !== moodFilter) return false;
    if (!keyword.trim()) return true;
    const q = keyword.trim().toLowerCase();
    return (
      item.content.toLowerCase().includes(q) ||
      (item.mood ?? '').toLowerCase().includes(q) ||
      (item.tags ?? []).some((t) => t.toLowerCase().includes(q))
    );
  });

  const conflictRows: ConflictFieldRow[] = conflictServer
    ? [
        { label: '日期', draftValue: form.entryDate, serverValue: conflictServer.entryDate },
        { label: '心情', draftValue: form.mood || '（空）', serverValue: conflictServer.mood || '（空）' },
        {
          label: '正文摘要',
          draftValue: form.content.slice(0, 80),
          serverValue: conflictServer.content.slice(0, 80),
        },
      ]
    : [];

  return (
    <div class="stack-lg">
      <header class="page-header">
        <div>
          <p class="eyebrow">随笔与复盘</p>
          <h1 class="page-title">日常记录</h1>
          <p class="page-subtitle">
            记录每日想法与心境，按日期或心情查找。
          </p>
        </div>
        <div class="header-actions">
          <button type="button" class="btn btn-primary" onClick={() => {
            setForm(emptyJournalForm());
            setEditorOpen(true);
          }} disabled={editorOpen}>新建记录</button>
          <button type="button" class="btn" onClick={handleFilteredExportMarkdown}>
            导出筛选结果
          </button>
          <button
            type="button"
            class="btn"
            onClick={() => void handleServerExportMarkdown()}
          >
            导出全部记录
          </button>
        </div>
      </header>

      {errorText && (
        <div class="notice notice-crimson" role="alert">
          <span>{errorText}</span>
        </div>
      )}

      {editorOpen && <section class="paper-card stack-md" aria-labelledby="journal-editor">
        <div class="row-between">
          <h2 id="journal-editor" class="section-title">{form.id === null ? '新建记录' : '编辑记录'}</h2>
          <button type="button" class="btn btn-sm" disabled={saving} onClick={closeEditor}>取消</button>
        </div>

        <form class="stack-md" onSubmit={(evt) => void handleSubmit(evt)}>
          <div class="grid-3">
            <InkDatePicker
              mode="single"
              id="journal-entry-date"
              label="记录日期"
              value={form.entryDate}
              onChange={(picked) => setForm({ ...form, entryDate: picked })}
            />
            <label class="field">
              <span class="field-label">心情</span>
              <select class="input" value={form.mood} onChange={(event) =>
                setForm({ ...form, mood: event.currentTarget.value })}>
                <option value="">暂不选择</option>
                {[...new Set([...PRESET_MOODS, ...(form.mood ? [form.mood] : [])])].map((mood) =>
                  <option key={mood} value={mood}>{mood}</option>)}
              </select>
            </label>
            <label class="field">
              <span class="field-label">标签（逗号分隔，最多 8 个）</span>
              <input
                type="text"
                class="input"
                placeholder="复盘, 阅读, 散步"
                value={form.tagsInput}
                onInput={(evt) =>
                  setForm({ ...form, tagsInput: (evt.currentTarget as HTMLInputElement).value })
                }
              />
            </label>
          </div>

          <label class="field">
            <span class="field-label">正文</span>
            <textarea
              class="textarea"
              name="journalContent"
              autoFocus
              required
              maxLength={10000}
              placeholder="记录今天的想法、进展或微小的收获…"
              value={form.content}
              onInput={(evt) =>
                setForm({ ...form, content: (evt.currentTarget as HTMLTextAreaElement).value })
              }
            />
          </label>

          <div class="row-wrap">
            <button type="submit" class="btn btn-vermilion" disabled={saving}>
              {saving ? '保存中…' : form.id === null ? '保存记录' : '保存修改'}
            </button>
          </div>
        </form>
      </section>}

      <section class="paper-card-sunk stack-sm">
        <div class="grid-3">
          <InkDatePicker
            mode="range"
            id="journal-filter-range"
            label="日期范围"
            allowClear
            placeholder="全部日期"
            startDate={fromDate}
            endDate={toDate}
            onRangeChange={(start, end) => {
              setFromDate(start);
              setToDate(end);
            }}
          />
          <label class="field">
            <span class="field-label">心情筛选</span>
            <select class="input" value={moodFilter} onChange={(event) => setMoodFilter(event.currentTarget.value)}>
              <option value="">全部心情</option>
              {moods.map((mood) => <option key={mood} value={mood}>{mood}</option>)}
            </select>
          </label>
          <label class="field">
            <span class="field-label">关键词</span>
            <input
              type="search"
              class="input"
              placeholder="正文/标签关键词"
              value={keyword}
              onInput={(evt) => setKeyword((evt.currentTarget as HTMLInputElement).value)}
            />
          </label>
        </div>
        {(fromDate || toDate || moodFilter || keyword) && (
          <button type="button" class="btn btn-sm btn-ghost" onClick={() => {
            setFromDate('');
            setToDate('');
            setMoodFilter('');
            setKeyword('');
          }}>重置筛选</button>
        )}
      </section>

      {loading ? (
        <div class="paper-card muted">正在加载日常记录…</div>
      ) : filteredEntries.length === 0 ? (
        <div class="paper-card empty-state stack-sm">
          <p>{entries.length ? '没有符合条件的记录。' : '还没有日常记录。'}</p>
          {entries.length === 0 && !editorOpen && <button type="button" class="btn btn-sm"
            onClick={() => setEditorOpen(true)}>写下第一条记录</button>}
        </div>
      ) : (
        <div class="ledger-list">
          {filteredEntries.map((item) => (
            <article key={item.id} class="paper-card stack-sm">
              <div class="row-between">
                <div class="row-wrap">
                  <strong class="numeral">{item.entryDate}</strong>
                  {formatLunarTriggerHint(item.entryDate) && (
                    <span class="faint">{formatLunarTriggerHint(item.entryDate)}</span>
                  )}
                  {item.mood && <span class="tag tag-jade">{item.mood}</span>}
                  {(item.tags ?? []).map((t) => (
                    <span key={t} class="tag">
                      #{t}
                    </span>
                  ))}
                </div>
                <div class="row-wrap">
                  <button
                    type="button"
                    class="btn btn-sm"
                    onClick={() => {
                      setForm(fromJournalItem(item));
                      setEditorOpen(true);
                    }}
                  >
                    编辑
                  </button>
                  <button
                    type="button"
                    class="btn btn-sm btn-danger"
                    onClick={() => setPendingDelete(item)}
                  >
                    删除
                  </button>
                </div>
              </div>
              <p class="journal-content">{item.content}</p>
            </article>
          ))}
        </div>
      )}

      {conflictServer && (
        <ConflictModal
          title="这条记录已更新"
          description="其他设备已更新这条记录。你可以查看最新内容，或保存这份草稿。"
          rows={conflictRows}
          busy={saving}
          onReloadServer={() => {
            setForm(fromJournalItem(conflictServer));
            setConflictServer(null);
            onNotify('已载入最新记录');
          }}
          onOverwriteWithLatest={() => {
            void handleSubmit(undefined, conflictServer.version);
          }}
          onCancel={() => setConflictServer(null)}
        />
      )}
      {pendingDelete && (
        <DeleteDialog title={pendingDelete.entryDate + ' 的日常记录'} onClose={() => setPendingDelete(null)} onDelete={() => {
          setPendingDelete(null);
          void handleDelete(pendingDelete);
        }} />
      )}
    </div>
  );
}
