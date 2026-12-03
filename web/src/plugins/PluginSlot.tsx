import { createContext } from 'preact';
import { useContext, useEffect, useRef, useState } from 'preact/hooks';
import { matchesSlot, parseContributions, type Contribution, type Slot } from './contributions';
import type { PluginEvent } from './sandbox';
import { configFor, type ActivePlugin, type PluginSession } from './session';

export const PluginContext = createContext<{
  session: PluginSession;
  active: ActivePlugin[];
  revision: number;
  draftPlan: (title: string) => void;
  notify: (text: string, tone?: 'ok' | 'warn' | 'error') => void;
} | null>(null);

export function declaresSlot(plugin: ActivePlugin, slot: Slot) {
  return plugin.manifest.contributions?.some(item => matchesSlot(item, slot)) ?? false;
}

export function PluginSlot({ slot, planId }: { slot: Slot; planId?: number }) {
  const context = useContext(PluginContext);
  return <>{context?.active.filter(plugin => declaresSlot(plugin, slot)).map(plugin => (
    <PluginContributionSlot key={JSON.stringify([plugin.manifest.id, plugin.manifest.version, plugin.manifest.sourceId, planId])}
      plugin={plugin} slot={slot} planId={planId} />
  ))}</>;
}

function PluginContributionSlot({ plugin, slot, planId }: { plugin: ActivePlugin; slot: Slot; planId?: number }) {
  const context = useContext(PluginContext)!;
  const { session, draftPlan, notify, revision } = context;
  const [views, setViews] = useState(() => parseContributions(plugin.manifest.contributions, slot));
  const [assistantMessage, setAssistantMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const inFlight = useRef(false);
  const sequence = useRef(0);
  const pluginId = plugin.manifest.id;
  const config = configFor(plugin.install, planId);
  const configJson = plugin.install.configJson;

  useEffect(() => () => { sequence.current += 1; }, []);

  useEffect(() => {
    if (inFlight.current) return;
    const request = ++sequence.current;
    void session.execute(pluginId, { kind: 'load', slot, planId }).then(result => {
      if (request === sequence.current && Array.isArray(result.contributions)) {
        setViews(parseContributions(result.contributions, slot));
      }
    }).catch(() => {
      // Static contributions can still render if the runtime cannot produce a view.
    });
  }, [session, pluginId, plugin.script, slot, planId, revision]);

  async function invoke(event: Partial<PluginEvent> & { actionId: string }, form = false) {
    if (inFlight.current) return false;
    inFlight.current = true;
    setBusy(true);
    const request = ++sequence.current;
    try {
      const result = await session.execute(pluginId, { kind: 'action', ...event, slot, planId }, form);
      if (request !== sequence.current) return false;
      if (Array.isArray(result.contributions)) setViews(parseContributions(result.contributions, slot));
      if (result.draftTitle) draftPlan(result.draftTitle);
      else if (event.kind === 'assistant') setAssistantMessage(result.message ?? result.feedback ?? '');
      else if (result.feedback || result.message) notify(result.feedback || result.message!);
      return true;
    } catch (error) {
      if (request === sequence.current) {
        notify(error instanceof Error ? error.message : '插件操作未完成。', 'warn');
        const fresh = await session.execute(pluginId, { kind: 'load', slot, planId }).catch(() => null);
        if (request === sequence.current && Array.isArray(fresh?.contributions)) {
          setViews(parseContributions(fresh.contributions, slot));
        }
      }
      return false;
    } finally {
      inFlight.current = false;
      if (request === sequence.current) setBusy(false);
    }
  }

  if (!views.length) return null;
  const widgets = <>
    {views.map(view => <Widget key={view.id} view={view} disabled={busy} invoke={invoke} config={config} configJson={configJson} />)}
    {assistantMessage && <p class="plugin-note notice" role="status">{assistantMessage}</p>}
  </>;
  return slot === 'assistant.tool'
    ? <details class="plugin-slot plugin-assistant paper-card">
      <summary>{plugin.manifest.name} · 助理工具</summary>
      <div class="stack-sm">{widgets}</div>
    </details>
    : <div class="plugin-slot stack-sm" aria-label={plugin.manifest.name}>{widgets}</div>;
}

type Invoke = (event: Partial<PluginEvent> & { actionId: string }, form?: boolean) => Promise<boolean>;

function ChecklistAddRow({ placeholder, disabled, onAdd }: {
  placeholder: string; disabled: boolean; onAdd: (text: string) => Promise<boolean>;
}) {
  const [value, setValue] = useState('');
  async function submit() {
    const text = value.trim();
    if (text && !disabled && await onAdd(text)) setValue(current => current === value ? '' : current);
  }
  return <div class="plugin-inline-add">
    <span class="ink-check-circle is-add" aria-hidden="true" />
    <input class="plugin-inline-add-input" value={value} aria-label={placeholder} placeholder={placeholder} maxLength={200}
      onInput={event => setValue(event.currentTarget.value)} onKeyDown={event => {
        if (event.key !== 'Enter' || event.isComposing) return;
        event.preventDefault();
        void submit();
      }} />
    <button type="button" class={`btn btn-sm btn-primary plugin-inline-add-btn${value.trim() ? ' is-ready' : ''}`}
      disabled={disabled || !value.trim()} onClick={() => void submit()}>添加</button>
  </div>;
}

function Capture({ label, placeholder, action, disabled, command }: {
  label: string; placeholder?: string; action: (text: string) => Promise<boolean>; disabled: boolean; command?: string;
}) {
  const [value, setValue] = useState('');
  async function submit() {
    const text = value.trim() || command;
    if (text && !disabled && await action(text)) setValue(current => current === value ? '' : current);
  }
  return <div class="row-wrap plugin-capture">
    <input class="input" value={value} aria-label={placeholder || label} placeholder={placeholder} maxLength={2000}
      onInput={event => setValue(event.currentTarget.value)} onKeyDown={event => {
        if (event.key !== 'Enter' || event.isComposing) return;
        event.preventDefault();
        void submit();
      }} />
    <button type="button" class="btn btn-sm" disabled={disabled || (!value.trim() && !command)}
      onClick={() => void submit()}>{label}</button>
  </div>;
}

function Widget({ view, disabled, invoke, config, configJson }: {
  view: Contribution; disabled: boolean; invoke: Invoke; config: Record<string, string>; configJson: string | null;
}) {
  const run = (actionId: string, value?: string, itemId?: string, payload?: string) =>
    invoke({ actionId, value, itemId, payload, fieldId: itemId });
  const button = (label: string, actionId: string, id: string, value?: string, payload?: string, ariaLabel?: string) =>
    actionId ? <button type="button" class="btn btn-sm" disabled={disabled} aria-label={ariaLabel}
      onClick={() => void run(actionId, value, id, payload)}>{label}</button> : null;
  const tag = (text: string, tone: string) =>
    <span class={`tag ${tone === 'active' ? 'tag-jade' : tone === 'warn' ? 'tag-brass' : 'tag-stone'}`}>{text}</span>;
  switch (view.kind) {
    case 'StatusLine': return <p class={`plugin-status plugin-tone-${view.tone}`}>{view.text}</p>;
    case 'Badge': return <div>{tag(view.text, view.tone)}</div>;
    case 'ActionRow': return <div><button type="button" class="btn btn-sm" disabled={disabled}
      onClick={() => void run(view.actionId)}>{view.label}</button></div>;
    case 'AssistantTool': return <section class="plugin-tool stack-sm">
      <h3 class="section-title">{view.label}</h3>
      {view.description && <p class="muted">{view.description}</p>}
      <Capture label="运行工具" placeholder={view.hints[0]} command={view.hints[0] ?? view.label} disabled={disabled}
        action={queryText => invoke({ kind: 'assistant', actionId: view.actionId, queryText, value: queryText })} />
    </section>;
    case 'QuickCapture': return <Capture label={view.submitLabel} placeholder={view.placeholder}
      disabled={disabled} action={value => run(view.submitEvent, value)} />;
    case 'Checklist': return <section class="ledger-section plugin-checklist">
      <div class="ledger-section-head">
        <h3 class="ledger-section-title">{view.title}</h3>
        {view.badge?.text && tag(view.badge.text, view.badge.tone)}
      </div>
      {view.items.length > 0 ? <ul class="plugin-items">
        {view.items.map(item => <li class={`plugin-check-row${item.checked ? ' is-done' : ''}`} key={item.id}>
          <label class="plugin-check-label">
            <input type="checkbox" class="ink-check-input" checked={item.checked} disabled={disabled}
              onChange={event => {
                const next = event.currentTarget.checked;
                event.currentTarget.checked = item.checked;
                void run(view.toggleEvent, String(next), item.id);
              }} />
            <span class="ink-check-circle" aria-hidden="true" />
            <span class="plugin-check-text">{item.text}</span>
          </label>
          {(item.actionLabel && view.itemActionEvent || view.deleteEvent) && (
            <div class="plugin-row-actions">
              {item.actionLabel && view.itemActionEvent && (
                <button type="button" class="plugin-row-action" disabled={disabled}
                  onClick={() => void run(view.itemActionEvent, item.actionPayload, item.id, item.actionPayload)}>
                  {item.actionLabel}
                </button>
              )}
              {view.deleteEvent && (
                <button type="button" class="plugin-row-delete" disabled={disabled} aria-label={`删除 ${item.text}`}
                  onClick={() => void run(view.deleteEvent, undefined, item.id)}>
                  <svg viewBox="0 0 16 16" aria-hidden="true"><path d="M4 4l8 8M12 4l-8 8" /></svg>
                </button>
              )}
            </div>
          )}
        </li>)}
      </ul> : !view.allowAdd && (
        <p class="muted plugin-empty-hint">暂无条目，可在「扩展」中添加</p>
      )}
      {view.allowAdd && view.addEvent && <ChecklistAddRow placeholder="新增事项" disabled={disabled}
        onAdd={value => run(view.addEvent, value)} />}
    </section>;
    case 'NoteCards': return <section class="ledger-section">
      {view.title && <div class="ledger-section-head"><h3 class="ledger-section-title">{view.title}</h3></div>}
      {view.notes.length > 0 && <ul class="plugin-items">
        {view.notes.map(item => <li class="plugin-item stack-sm" key={item.id}>
          <p class="plugin-note">{item.text}</p>
          {item.meta && <small class="muted">{item.meta}</small>}
          <div class="row-wrap">
            {button(item.pinned ? '取消置顶' : '置顶', view.pinEvent, item.id, String(!item.pinned))}
            {item.actionLabel && button(item.actionLabel, view.itemActionEvent, item.id, item.actionPayload, item.actionPayload)}
            {button('删除', view.deleteEvent, item.id, undefined, undefined, `删除 ${item.text}`)}
          </div>
        </li>)}
      </ul>}
    </section>;
    case 'FormSection': return <fieldset class="plugin-form stack-sm">
      {view.title && <legend>{view.title}</legend>}
      {view.fields.map(field => {
        const value = Object.hasOwn(config, field.id) ? config[field.id] : String(field.value);
        const save = (next: string) => next === value ? undefined
          : invoke({ actionId: field.onEvent, fieldId: field.id, value: next }, true);
        return <label class="field" key={field.id}>
          <span class="field-label">{field.label}</span>
          {field.kind === 'switch' ? <input type="checkbox" checked={value === 'true'} disabled={disabled}
            onChange={event => {
              const next = event.currentTarget.checked;
              event.currentTarget.checked = value === 'true';
              void save(String(next));
            }} />
            : field.kind === 'choice' ? <select class="input" value={value} disabled={disabled}
              onChange={event => void save(event.currentTarget.value)}>
              {field.options.map(option => <option key={option.value} value={option.value}>{option.label}</option>)}
            </select>
              : <input class="input" key={configJson ?? value} defaultValue={value} maxLength={2000} disabled={disabled}
                onBlur={event => void save(event.currentTarget.value)} />}
        </label>;
      })}
    </fieldset>;
  }
}
