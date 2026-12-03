import { authorHost, loadExample } from './author-host.mjs';
import { validateManifest } from './toolkit.mjs';
// Only the known author-owned example is executed; CLI validation never executes unknown packages.
const focus = await loadExample(new URL('../dist/plugin-focus-advice-0.1.0.unsigned.pljs', import.meta.url));
const snapshot = { today: '2026-10-08', arrangements: ['09:00 阅读一章'], plans: [
  { id: 7, name: '读一章', enabled: true, inWindow: true, remainingMinutes: 20 },
] };
const requests = [];
const host = { postMessage: raw => {
  const request = JSON.parse(raw); requests.push(request);
  return JSON.stringify(request.op === 'query.today' ? { ok: true, data: snapshot } : { ok: false, error: 'Feedback unavailable in UI action; message is shown by Snackbar' });
} };
console.log('SDK 作者预览：真实打包脚本 / 本地 AssistantSnapshot 夹具 / 字符串桥；不是设备 UI 与真实 QuickJS 验收。');
for (const [step, event] of [
  ['被动加载', { kind: 'load' }],
  ['详情页运行按钮', { kind: 'action', planId: 7, actionId: 'advice.run' }],
  ['关闭建议', { kind: 'action', planId: 7, actionId: 'advice.enabled.changed', fieldId: 'enabled', value: 'false' }],
  ['切换建议风格', { kind: 'action', planId: 7, actionId: 'advice.style.changed', fieldId: 'style', value: 'gentle' }],
  ['修改提示语', { kind: 'action', planId: 7, actionId: 'advice.note.changed', fieldId: 'note', value: '先读20分钟' }],
]) console.log(JSON.stringify({ step, result: focus.invoke(event, host) }, null, 2));
console.log(JSON.stringify({ requests, contributions: focus.manifest.contributions }, null, 2));

const quick = await loadExample(new URL('../dist/plugin-quick-notes-0.1.0.unsigned.pljs', import.meta.url));
const fixture = authorHost('2026-12-02');
const today = 'today.section';
const extension = 'nav.extension';
function show(step, event) {
  const result = quick.invoke(event, fixture.host);
  if (!result.contributions) throw new Error(result.message);
  validateManifest({ ...quick.manifest, contributions: result.contributions });
  console.log(JSON.stringify({ step, ...result }, null, 2));
  return result.contributions;
}
const action = (step, slot, actionId, values) => show(step, { kind: 'action', slot, actionId, ...values });
const tool = (step, queryText) => show(step, { kind: 'assistant', slot: 'assistant.tool', queryText });
show('今日空轻单仅展示无编辑框', { kind: 'load', slot: today });
const [checklist] = action('扩展页新增轻单', extension, 'tasks.add', { value: '整理阅读笔记' });
const taskId = checklist.items[0].id;
action('今日页直接勾选完成并查看完成数', today, 'tasks.toggle', { itemId: taskId, value: 'true' });
action('取消勾选', today, 'tasks.toggle', { itemId: taskId, value: 'false' });
action('再次勾选', today, 'tasks.toggle', { itemId: taskId, value: 'true' });
action('开启每日自动重置', extension, 'tasks.resetPreference', { itemId: 'daily-reset', value: 'true' });
fixture.today = '2026-12-03';
show('次日打开：清除勾选，保留条目', { kind: 'load', slot: today });
const notes = action('扩展页快速记便签', extension, 'notes.add', { value: '记下读书会问题' });
const noteId = notes.find(item => item.kind === 'NoteCards').notes[0].id;
action('扩展页将便签置顶', extension, 'notes.pin', { itemId: noteId });
action('便签转正式计划草稿', extension, 'draft.open', { payload: noteId });
action('轻单转正式计划草稿', extension, 'draft.open', { payload: taskId });
tool('助理记便签', '记便签 带上借书证');
tool('助理查看轻单', '查看今天轻单');
action('删除便签', extension, 'notes.delete', { itemId: noteId });
action('删除轻单', extension, 'tasks.delete', { itemId: taskId });
