export type Slot = 'today.section' | 'nav.extension' | 'assistant.tool' | 'plan.detail.protection' | 'plan.edit.configuration';

type Tone = 'neutral' | 'active' | 'warn';
type Badge = { text: string; tone: Tone };
type Item = { id: string; text: string; checked: boolean; pinned: boolean; meta: string; actionLabel: string; actionPayload: string };
type Field = { id: string; label: string; onEvent: string } & (
  { kind: 'switch'; value: boolean } |
  { kind: 'text'; value: string } |
  { kind: 'choice'; value: string; options: { value: string; label: string }[] }
);

export type Contribution = { id: string } & (
  | ({ kind: 'Badge' | 'StatusLine' } & Badge)
  | { kind: 'ActionRow'; label: string; actionId: string }
  | { kind: 'AssistantTool'; toolName: string; label: string; description: string; actionId: string; hints: string[] }
  | { kind: 'QuickCapture'; placeholder: string; submitLabel: string; submitEvent: string }
  | { kind: 'Checklist'; title: string; items: Item[]; allowAdd: boolean; toggleEvent: string; addEvent: string;
      deleteEvent: string; itemActionEvent: string; badge: Badge | null }
  | { kind: 'NoteCards'; title: string; notes: Item[]; pinEvent: string; deleteEvent: string; itemActionEvent: string }
  | { kind: 'FormSection'; title: string; fields: Field[] }
);

const allowed: Record<Slot, string[]> = {
  'today.section': ['Badge', 'Checklist', 'NoteCards', 'QuickCapture', 'FormSection'],
  'nav.extension': ['Badge', 'Checklist', 'NoteCards', 'QuickCapture', 'FormSection'],
  'assistant.tool': ['AssistantTool', 'ActionRow'],
  'plan.detail.protection': ['StatusLine', 'ActionRow'],
  'plan.edit.configuration': ['FormSection'],
};

export function matchesSlot(value: unknown, slot: Slot) {
  const item = object(value);
  return item.slot === slot && Boolean(text(item.id)) && allowed[slot].includes(text(item.kind)) &&
    (item.shapeVersion === undefined || item.shapeVersion === 1);
}

function object(value: unknown): Record<string, unknown> {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};
}

function text(value: unknown, limit = 120) {
  return typeof value === 'string' ? value.slice(0, limit) : '';
}

function list(value: unknown, limit: number) {
  return Array.isArray(value) ? value.slice(0, limit) as unknown[] : [];
}

function badge(value: unknown): Badge {
  const item = object(value);
  return { text: text(item.text, 500), tone: item.tone === 'active' || item.tone === 'warn' ? item.tone : 'neutral' };
}

function unique<T extends { id: string }>(items: T[]) {
  const seen = new Set<string>();
  return items.filter(item => {
    if (!item.id || seen.has(item.id)) return false;
    seen.add(item.id);
    return true;
  });
}

function rows(value: unknown): Item[] {
  return unique(list(value, 200).map(raw => {
    const item = object(raw);
    return { id: text(item.id), text: text(item.text, 2000), checked: item.checked === true,
      pinned: item.pinned === true, meta: text(item.meta), actionLabel: text(item.actionLabel), actionPayload: text(item.actionPayload, 2000) };
  })).filter(item => item.text.trim());
}

function fields(value: unknown): Field[] {
  return unique(list(value, 32).flatMap((raw): Field[] => {
    const item = object(raw);
    const base = { id: text(item.id), label: text(item.label), onEvent: text(item.onEvent) };
    if (!base.label || !base.onEvent) return [];
    if (item.kind === 'switch' && typeof item.value === 'boolean') return [{ ...base, kind: item.kind, value: item.value }];
    if (item.kind === 'text' && typeof item.value === 'string') return [{ ...base, kind: item.kind, value: text(item.value, 2000) }];
    if (item.kind !== 'choice' || typeof item.value !== 'string') return [];
    const options = list(item.options, 32).map(object).flatMap(option =>
      typeof option.label === 'string' && typeof option.value === 'string'
        ? [{ value: text(option.value), label: text(option.label) }] : []);
    return options.length ? [{ ...base, kind: item.kind, value: text(item.value), options }] : [];
  }));
}

export function parseContributions(value: unknown, slot: Slot): Contribution[] {
  return unique(list(value, 40).flatMap((raw): Contribution[] => {
    const item = object(raw);
    const id = text(item.id);
    const kind = text(item.kind);
    if (!matchesSlot(item, slot)) return [];
    const title = text(item.title);
    const label = text(item.label);
    const actionId = text(item.actionId);
    switch (kind) {
      case 'Badge':
      case 'StatusLine': {
        const display = badge(item);
        if (kind === 'StatusLine' && item.requiresCapability) display.text = text(item.unavailableText);
        return display.text.trim() ? [{ id, kind, ...display }] : [];
      }
      case 'ActionRow':
        return label && actionId && (!item.input || item.input === 'NONE') ? [{ id, kind, label, actionId }] : [];
      case 'AssistantTool':
        return label && text(item.toolName) && actionId ? [{ id, kind, label, actionId, toolName: text(item.toolName),
          description: text(item.description, 300), hints: list(item.hints, 5).map(hint => text(hint)).filter(Boolean) }] : [];
      case 'QuickCapture':
        return text(item.submitLabel) && text(item.submitEvent) ? [{ id, kind, placeholder: text(item.placeholder),
          submitLabel: text(item.submitLabel), submitEvent: text(item.submitEvent) }] : [];
      case 'Checklist':
        return title && text(item.toggleEvent) && Array.isArray(item.items) ? [{ id, kind, title, items: rows(item.items), allowAdd: item.allowAdd === true,
          toggleEvent: text(item.toggleEvent), addEvent: text(item.addEvent), deleteEvent: text(item.deleteEvent),
          itemActionEvent: text(item.itemActionEvent), badge: item.badge ? badge(item.badge) : null }] : [];
      case 'NoteCards': {
        const notes = rows(item.notes);
        return title || notes.length ? [{ id, kind, title, notes, pinEvent: text(item.pinEvent), deleteEvent: text(item.deleteEvent),
          itemActionEvent: text(item.itemActionEvent) }] : [];
      }
      case 'FormSection': {
        const entries = fields(item.fields);
        return entries.length ? [{ id, kind, title, fields: entries }] : [];
      }
      default: return [];
    }
  }));
}
