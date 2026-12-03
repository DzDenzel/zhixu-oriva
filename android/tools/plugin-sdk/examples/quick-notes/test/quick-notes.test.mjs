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
const reset = view => view.contributions.find(item => item.id === 'reset-settings');

test('checklist click-through uses host date and omits duplicate note cards', () => {
  const fixture = authorHost('2026-12-02');
  const otherDevice = authorHost(fixture.today, fixture.records);
  const todayEmpty = load(fixture, todaySlot);
  const emptyChecklist = checklist(todayEmpty);
  assert.equal(emptyChecklist.allowAdd, false);
  assert.equal(widget(todayEmpty, 'QuickCapture'), undefined);
  assert.equal(widget(todayEmpty, 'NoteCards'), undefined);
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

test('unchecked tasks stay ahead of checked tasks and assistant commands support adding and listing', () => {
  const fixture = authorHost('2026-12-02');
  const allSlots = run(fixture, { kind: 'load' });
  assert.equal(allSlots.contributions.filter(view => view.kind === 'AssistantTool').length, 1);
  assert.equal(allSlots.contributions.filter(view => view.kind === 'QuickCapture' || view.kind === 'NoteCards').length, 0);
  const addId = checklist(load(fixture, manageSlot)).addEvent;
  action(fixture, manageSlot, addId, { value: '带上借书证' });
  const added = checklist(action(fixture, manageSlot, addId, { value: '今天阅读' }));
  const firstId = added.items.find(item => item.text === '带上借书证').id;
  action(fixture, todaySlot, added.toggleEvent, { itemId: firstId, value: 'true' });
  const reordered = checklist(load(fixture, todaySlot));
  assert.equal(reordered.items[0].text, '今天阅读');
  assert.equal(reordered.items[1].text, '带上借书证');
  assert.equal(reordered.items[1].checked, true);
  assert.match(assistant(fixture, '添加轻单 归还三本书').message, /已添加到每日轻单/);
  assert.match(assistant(fixture, '添加轻单').message, /要加入的内容/);
  assert.match(assistant(fixture, '查看今天轻单').message, /1\/3 项已完成/);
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
