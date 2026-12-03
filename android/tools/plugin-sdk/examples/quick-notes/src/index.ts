import { createHost, HostError } from '@oriva/plugin-sdk';
import type { HostClient, PluginContribution, PluginEntry, PluginEvent, PluginManifest } from '@oriva/plugin-sdk';
import plugin from '../plugin.json';

const declarations = (plugin as PluginManifest).contributions ?? [];
const tools = declarations.filter(item => item.kind === 'AssistantTool');
const settingsKey = 'settings';
const itemPrefix = 'item.';
const maxTextLength = 120;
// Reserve one of the host's 200 records for preferences and the reset date.
const maxItems = 199;
const isoDay = /^\d{4}-\d{2}-\d{2}$/;
const controlCharacters = /[\u0000-\u001f\u007f-\u009f]/;

type Settings = { autoReset: boolean; observedDate: string | null; lastResetDate: string | null };
type Item = {
  kind: 'task' | 'note'; text: string; createdAt: number;
  checked: boolean; checkedOn: string | null; pinned: boolean;
};
type ItemRow = Item & { id: string };

function record(raw: string | null): Record<string, unknown> {
  if (raw === null) return {};
  try {
    const value: unknown = JSON.parse(raw);
    if (value !== null && typeof value === 'object' && !Array.isArray(value)) return value as Record<string, unknown>;
  } catch {
    // A malformed individual record should not hide other notes or checklist items.
  }
  return {};
}

function date(value: unknown): string | null {
  return typeof value === 'string' && isoDay.test(value) ? value : null;
}

function hostDate(host: HostClient): string | null {
  try {
    return date(host.query.today()?.today);
  } catch (error) {
    if (!(error instanceof HostError)) throw error;
    return null;
  }
}

function isText(value: unknown): value is string {
  return typeof value === 'string' && !!value.trim() && value.length <= maxTextLength && !controlCharacters.test(value);
}

function readItem(id: string, raw: string): ItemRow | undefined {
  const data = record(raw);
  if ((data.kind !== 'task' && data.kind !== 'note') || !isText(data.text) || typeof data.createdAt !== 'number' ||
      !Number.isFinite(data.createdAt)) return;
  return { id, kind: data.kind, text: data.text, createdAt: data.createdAt, checked: data.checked === true,
    checkedOn: date(data.checkedOn), pinned: data.pinned === true };
}

function isChecked(item: Item, settings: Settings): boolean {
  return item.checked && (settings.lastResetDate === null ||
    (item.checkedOn !== null && item.checkedOn >= settings.lastResetDate));
}

function newest(a: ItemRow, b: ItemRow): number {
  return b.createdAt - a.createdAt || (a.id < b.id ? -1 : a.id === b.id ? 0 : 1);
}

function render(slot: PluginEvent['slot'], items: Map<string, ItemRow>, settings: Settings): PluginContribution[] {
  if (slot === 'assistant.tool') return tools;
  const ordered = [...items.values()].sort(newest);
  const tasks = ordered.filter(item => item.kind === 'task');
  const notes = ordered.filter(item => item.kind === 'note').sort((a, b) => Number(b.pinned) - Number(a.pinned));
  const asDisplay = (item: ItemRow) => ({ id: item.id, text: item.text });
  const asDraft = (item: ItemRow) => ({ ...asDisplay(item), actionLabel: '转为正式计划', actionPayload: item.id });
  return declarations.filter(item => !slot || slot === item.slot).flatMap((item): PluginContribution[] => {
    switch (item.kind) {
      case 'Checklist': {
        if (item.id === 'reset-settings') {
          return [{ ...item, items: item.items.map(option => ({ ...option, checked: settings.autoReset })) }];
        }
        const rows = tasks.map(task => ({
          ...(item.slot === 'today.section' ? asDisplay(task) : asDraft(task)),
          checked: isChecked(task, settings),
        }));
        const completed = rows.filter(row => row.checked).length;
        return [{ ...item, items: rows, badge: {
          text: `${completed}/${rows.length} 项已完成`,
          tone: rows.length > 0 && completed === rows.length ? 'active' : 'neutral',
        } }];
      }
      case 'NoteCards': {
        if (item.slot === 'today.section' && notes.length === 0) return [];
        const visible = item.slot === 'today.section' ? notes.slice(0, 3) : notes;
        return [{
          ...item,
          notes: visible.map(note => ({
            ...(item.slot === 'today.section' ? asDisplay(note) : asDraft(note)),
            pinned: note.pinned,
          })),
        }];
      }
      default:
        return [item];
    }
  });
}

export const entryPoint: PluginEntry = (event, nativeHost) => {
  if (event.kind === 'decision') return { message: '' };
  const host = createHost(nativeHost);
  try {
    const rawSettings = record(host.storage.get(settingsKey).value);
    const settings: Settings = { autoReset: rawSettings.autoReset === true, observedDate: date(rawSettings.observedDate),
      lastResetDate: date(rawSettings.lastResetDate) };
    const originalSettings = JSON.stringify(settings);
    const today = hostDate(host);
    if (settings.autoReset && today && (!settings.observedDate || today > settings.observedDate)) {
      if (settings.observedDate && (!settings.lastResetDate || today > settings.lastResetDate)) settings.lastResetDate = today;
      settings.observedDate = today;
    }
    const records = host.storage.list(itemPrefix).items;
    const items = new Map<string, ItemRow>();
    for (const { key, value } of records) {
      const item = readItem(key, value);
      if (key.startsWith(itemPrefix) && item) items.set(key, item);
    }
    const assistant = event.kind === 'assistant';
    const query = event.queryText?.trim() ?? '';
    const action = event.actionId ?? (assistant
      ? tools.find(item => item.hints?.some(hint => query.startsWith(hint)))?.actionId
      : undefined);
    const draftId = event.payload ?? event.itemId ?? event.fieldId;
    const selected = draftId ? items.get(draftId) : undefined;
    let message = '';
    let draftPlan: { title: string } | undefined;
    if (action === 'tasks.resetPreference' && draftId === 'daily-reset' && (event.value === 'true' || event.value === 'false')) {
      const enabled = event.value === 'true';
      if (settings.autoReset !== enabled) {
        settings.autoReset = enabled;
        settings.observedDate = enabled ? today : null;
      }
      message = enabled ? '已开启每日自动重置。' : '已关闭每日自动重置。';
    }
    const nextSettings = JSON.stringify(settings);
    if (nextSettings !== originalSettings) host.storage.set(settingsKey, nextSettings);

    const saveItem = (id: string, item: Item) => {
      host.storage.set(id, JSON.stringify(item));
      items.set(id, { ...item, id });
    };

    switch (action) {
      case 'tasks.add':
      case 'notes.add': {
        const text = (assistant ? (event.queryText ?? event.value ?? event.payload ?? '').trim().replace(/^记便签(?:\s*[:：])?/, '') :
          event.value ?? event.payload ?? '').trim();
        const task = action === 'tasks.add';
        if (!isText(text)) {
          message = assistant ? '请输入「记便签」和要保存的内容，内容限 120 字。' : '请输入 1 至 120 字的单行内容。';
        } else if (records.length >= maxItems) {
          message = '便签与轻单已达上限，请删除一些条目后再添加。';
        } else {
          const createdAt = Date.now();
          const base = `${itemPrefix}${createdAt.toString(36)}-${Math.random().toString(36).slice(2)}`;
          const keys = new Set(records.map(row => row.key));
          let id = base;
          for (let suffix = 1; keys.has(id); suffix++) id = `${base}-${suffix}`;
          saveItem(id, { kind: task ? 'task' : 'note', text, createdAt, checked: false, checkedOn: null, pinned: false });
          message = task ? '已添加到每日轻单。' : '已记下便签。';
        }
        break;
      }
      case 'tasks.toggle': {
        if (selected?.kind !== 'task') { message = '这条轻单已不存在。'; break; }
        const checked = event.value === 'true' || (event.value !== 'false' && !isChecked(selected, settings));
        const checkedOn = today && (!settings.lastResetDate || today >= settings.lastResetDate) ? today : settings.lastResetDate;
        const { id, ...item } = selected;
        saveItem(id, { ...item, checked, checkedOn: checked ? checkedOn : null });
        break;
      }
      case 'notes.pin': {
        if (selected?.kind !== 'note') { message = '这条便签已不存在。'; break; }
        const pinned = event.value === 'true' || (event.value !== 'false' && !selected.pinned);
        const { id, ...item } = selected;
        saveItem(id, { ...item, pinned });
        message = pinned ? '已置顶便签。' : '已取消置顶。';
        break;
      }
      case 'tasks.delete':
      case 'notes.delete':
        if (selected?.kind === (action === 'tasks.delete' ? 'task' : 'note')) {
          host.storage.remove(selected.id);
          items.delete(selected.id);
          message = '已删除。';
        }
        break;
      case 'draft.open':
        if (selected) draftPlan = { title: selected.text };
        else message = '这条记录已不存在。';
        break;
      case 'tasks.show': {
        const tasks = [...items.values()].filter(item => item.kind === 'task').sort(newest);
        const completed = tasks.filter(item => isChecked(item, settings)).length;
        const preview = tasks.slice(0, 3).map(item => `${isChecked(item, settings) ? '☑' : '☐'} ${item.text}`);
        if (tasks.length > preview.length) preview.push(`其余 ${tasks.length - preview.length} 项可在每日轻单查看。`);
        message = tasks.length ? [`每日轻单，${completed}/${tasks.length} 项已完成。`, ...preview].join('\n') : '每日轻单暂无条目。';
        break;
      }
      default:
        if (assistant) message = '可以说「记便签 加上内容」或「查看今天轻单」。';
    }
    return { message, contributions: render(event.slot, items, settings), ...(draftPlan ? { draftPlan } : {}) };
  } catch (error) {
    if (!(error instanceof HostError)) throw error;
    return { message: '暂时无法读取或更新便签与轻单，请稍后重试。' };
  }
};
