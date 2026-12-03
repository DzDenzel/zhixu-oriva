import { before, after, test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { buildExample, validateManifest } from '../../../tools/toolkit.mjs';
import { authorHost, loadExample } from '../../../tools/author-host.mjs';

let dir, plugin;
before(async () => {
  dir = await mkdtemp(join(tmpdir(), 'oriva-quick-notes-'));
  const built = await buildExample({ exampleDir: new URL('../', import.meta.url), outDir: dir });
  plugin = await loadExample(built.path);
});
after(async () => { if (dir) await rm(dir, { recursive: true, force: true }); });

const todaySlot = 'today.section';
const manageSlot = 'nav.extension';
const assistantSlot = 'assistant.tool';
function run(host, event) {
  const view = plugin.invoke(event, host.host);
  validateManifest({ ...plugin.manifest, contributions: view.contributions });
  return view;
}
const load = (fixture, slot = todaySlot) => run(fixture, { kind: 'load', slot });
const action = (fixture, slot, actionId, args) => run(fixture, { kind: 'action', slot, actionId, ...args });
const assistant = (fixture, queryText) => run(fixture, { kind: 'assistant', slot: assistantSlot, queryText });
const widget = (view, kind) => view.contributions.find(item => item.kind === kind);
const checklist = view => widget(view, 'Checklist');
const notes = view => widget(view, 'NoteCards');
const reset = view => view.contributions.find(item => item.id === 'reset-settings');

test('checklist click-through uses host date and reopens correctly on another host', () => {
  const fixture = authorHost('2026-12-02');
  const otherDevice = authorHost(fixture.today, fixture.records);
  const todayEmpty = load(fixture, todaySlot);
  const emptyChecklist = checklist(todayEmpty);
  assert.equal(emptyChecklist.allowAdd, false);
  assert.equal(widget(todayEmpty, 'QuickCapture'), undefined);
  assert.equal(notes(todayEmpty), undefined);
  assert.deepEqual(emptyChecklist.items, []);

  const managed = checklist(load(fixture, manageSlot));
  assert.equal(managed.allowAdd, true);
  let view = checklist(action(fixture, manageSlot, managed.addEvent, { value: '  读一篇文章  ' }));
  const row = view.items[0];
  assert.equal(row.text, '读一篇文章');
  assert.equal(row.checked, false);
  const click = (host, checked) => action(host, todaySlot, view.toggleEvent, { itemId: row.id, value: String(checked) });
  assert.equal(checklist(click(fixture, true)).badge.text, '1/1 项已完成');
  click(fixture, false);
  assert.equal(checklist(load(otherDevice)).items[0].checked, false);
  click(fixture, true);

  const field = reset(load(fixture, manageSlot));
  assert.equal(field.items[0].checked, false);
  assert.equal(reset(action(fixture, manageSlot, field.toggleEvent, { itemId: field.items[0].id, value: 'true' })).items[0].checked, true);
  assert.equal(checklist(load(otherDevice)).items[0].checked, true, 'enabling does not clear same-day checks');
  otherDevice.today = '2026-12-03';
  const stored = otherDevice.records.get(row.id);
  view = checklist(load(otherDevice));
  assert.equal(view.badge.text, '0/1 项已完成');
  assert.equal(otherDevice.records.get(row.id), stored, 'rollover does not overwrite the checklist record');
  assert.equal(checklist(load(otherDevice)).items[0].checked, false);
  assert.equal(checklist(load(fixture)).items[0].checked, false, 'older date does not undo a synced reset');
  click(otherDevice, true);
  assert.equal(checklist(load(otherDevice)).items[0].checked, true);
  action(otherDevice, manageSlot, field.toggleEvent, { itemId: field.items[0].id, value: 'false' });
  otherDevice.today = '2026-12-04';
  assert.equal(checklist(load(otherDevice)).items[0].checked, true, 'disabled reset preserves checks');
  const fullChecklist = checklist(load(otherDevice, manageSlot));
  const draft = action(otherDevice, manageSlot, fullChecklist.itemActionEvent, { payload: fullChecklist.items[0].actionPayload });
  assert.deepEqual(draft.draftPlan, { title: '读一篇文章' });
  view = checklist(action(otherDevice, manageSlot, fullChecklist.deleteEvent, { itemId: row.id }));
  assert.equal(view.badge.text, '0/0 项已完成');
  assert.deepEqual(view.items, []);
});

test('notes, assistant commands and draft actions use the same independent records', () => {
  const fixture = authorHost('2026-12-02');
  const allSlots = run(fixture, { kind: 'load' });
  assert.equal(allSlots.contributions.filter(view => view.kind === 'AssistantTool').length, 2);
  const capture = widget(load(fixture, manageSlot), 'QuickCapture');
  const first = notes(action(fixture, manageSlot, capture.submitEvent, { value: '带上借书证' })).notes[0];
  for (const text of ['归还三本书', '下周讨论时间', '借阅清单']) {
    assert.match(assistant(fixture, `记便签 ${text}`).message, /已记下便签/);
  }
  assert.equal(notes(load(fixture)).notes.length, 3);
  let full = notes(load(fixture, manageSlot));
  assert.equal(full.notes.length, 4);
  action(fixture, manageSlot, full.pinEvent, { itemId: first.id, value: 'true' });
  assert.deepEqual(notes(load(fixture)).notes[0], { id: first.id, text: first.text, pinned: true });
  full = notes(load(fixture, manageSlot));
  const before = fixture.requests.length;
  const draft = action(fixture, manageSlot, full.itemActionEvent, { payload: first.actionPayload });
  assert.deepEqual(draft.draftPlan, { title: '带上借书证' });
  assert.ok(fixture.requests.slice(before).every(({ op }) => ['query.today', 'storage.get', 'storage.list'].includes(op)));
  action(fixture, manageSlot, full.deleteEvent, { itemId: first.id });
  assert.equal(fixture.records.has(first.id), false);
  assert.equal(notes(load(fixture, manageSlot)).notes.length, 3);
  assert.equal(assistant(fixture, '查看轻单').message, '每日轻单暂无条目。');
  action(fixture, manageSlot, checklist(load(fixture, manageSlot)).addEvent, { value: '今天阅读' });
  assert.match(assistant(fixture, '查看今天轻单').message, /0\/1 项已完成.+\n☐ 今天阅读/);
  assert.match(assistant(fixture, '记便签').message, /要保存的内容/);
  assert.ok(fixture.requests.every(({ op }) => op === 'query.today' || op.startsWith('storage.')));
});

test('offline date gaps, malformed records and refused storage fail gracefully', () => {
  const fixture = authorHost(null, new Map([['item.corrupt', '{']]));
  const view = load(fixture, manageSlot);
  assert.deepEqual(checklist(view).items, []);
  const field = reset(view);
  action(fixture, manageSlot, field.toggleEvent, { itemId: field.items[0].id, value: 'true' });
  const task = checklist(action(fixture, manageSlot, checklist(view).addEvent, { value: '离线轻单' }));
  action(fixture, todaySlot, task.toggleEvent, { itemId: task.items[0].id, value: 'true' });
  fixture.today = '2026-12-02';
  assert.equal(checklist(load(fixture)).items[0].checked, true, 'first authoritative date establishes the baseline');
  fixture.today = '2026-12-03';
  assert.equal(checklist(load(fixture)).items[0].checked, false);
  const unavailable = plugin.invoke({ kind: 'load', slot: manageSlot }, { postMessage: () => '{"ok":false,"error":"Denied"}' });
  assert.match(unavailable.message, /暂时无法/);
});
