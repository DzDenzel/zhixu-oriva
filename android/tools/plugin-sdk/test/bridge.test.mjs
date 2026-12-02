import test from 'node:test';
import assert from 'node:assert/strict';
import { createHost, HostError } from '../index.js';

test('all seven operations cross the real string boundary with exact arguments', () => {
  const sent = [];
  const host = createHost({ postMessage: raw => { assert.equal(typeof raw, 'string'); sent.push(JSON.parse(raw)); return '{"ok":true,"data":null}'; } });
  host.query.today('2026-10-08'); host.query.plan(19); host.query.report('week');
  host.overlay('专注中', 1000); host.home(); host.haptic(); host.feedback('saved');
  assert.deepEqual(sent, [
    { op: 'query.today', args: { date: '2026-10-08' } }, { op: 'query.plan', args: { id: 19 } },
    { op: 'query.report', args: { period: 'week' } }, { op: 'overlay', args: { text: '专注中', displayMillis: 1000 } },
    { op: 'home', args: {} }, { op: 'haptic', args: {} }, { op: 'feedback', args: { code: 'saved' } },
  ]);
});
test('capability denial string from native host is preserved', () => {
  const client = createHost({ postMessage: () => '{"ok":false,"error":"Undeclared QUERY_PLAN","code":"UNDECLARED"}' });
  assert.throws(() => client.query.plan(1), error => error instanceof HostError && error.message === 'Undeclared QUERY_PLAN');
});
test('storage uses the v3 string bridge and never forwards a requested plugin namespace', () => {
  const requests = [];
  const entry = { key: 'notes.1', value: '{"text":"便签"}' };
  const client = createHost({ postMessage(raw) {
    const request = JSON.parse(raw);
    requests.push(request);
    const data = { 'storage.get': { value: null }, 'storage.set': { ok: true },
      'storage.remove': { ok: true }, 'storage.list': { items: [entry] } }[request.op];
    return JSON.stringify({ ok: true, data });
  } });
  assert.deepEqual(client.storage.get(entry.key), { value: null });
  assert.deepEqual(client.storage.set(entry.key, entry.value), { ok: true });
  assert.deepEqual(client.storage.remove(entry.key), { ok: true });
  assert.deepEqual(client.storage.list(), { items: [entry] });
  client.storage.list('notes.');
  client.request({ op: 'storage.get', args: { key: entry.key, pluginId: 'another-plugin' } });
  assert.deepEqual(requests, [
    { op: 'storage.get', args: { key: entry.key } },
    { op: 'storage.set', args: entry },
    { op: 'storage.remove', args: { key: entry.key } },
    { op: 'storage.list', args: {} },
    { op: 'storage.list', args: { prefix: 'notes.' } },
    { op: 'storage.get', args: { key: entry.key } },
  ]);
});
test('storage rejects invalid arguments and malformed responses and surfaces host denial', () => {
  const client = createHost({ postMessage(raw) {
    assert.equal(JSON.parse(raw).args.key, 'notes.1');
    return '{"ok":true,"data":{"items":[{"key":"notes.1","value":{}}]}}';
  } });
  for (const invalid of [() => client.storage.get(' '), () => client.storage.remove('\u0000'),
    () => client.storage.set('notes.1', {}), () => client.storage.list(null)]) {
    assert.throws(invalid, HostError);
  }
  assert.throws(() => client.storage.get('notes.1'), /string or null/);
  assert.throws(() => client.storage.remove('notes.1'), /acknowledge/);
  const malformedList = createHost({ postMessage: () => '{"ok":true,"data":{"items":[{"key":"notes.1","value":{}}]}}' });
  assert.throws(() => malformedList.storage.list(), /key\/value items/);
  const denied = createHost({ postMessage: () => '{"ok":false,"error":"Undeclared STORAGE"}' });
  assert.throws(() => denied.storage.list(), /Undeclared STORAGE/);
});
test('invalid or imprecise native-bound arguments never invoke JNI', () => {
  let invoked = 0; const client = createHost({ postMessage: () => { invoked++; return '{"ok":true,"data":null}'; } });
  for (const call of [() => client.query.plan(1.5), () => client.query.plan(Number.MAX_SAFE_INTEGER + 1),
    () => client.query.plan(0), () => client.query.report('year'), () => client.query.today('08/10/26'),
    () => client.overlay('text', 0), () => client.feedback(''), () => client.request({ op: 'fetch', args: {} })]) assert.throws(call, HostError);
  assert.equal(invoked, 0);
});
test('malformed or object-valued JNI responses fail explicitly', () => {
  for (const raw of [{ ok: true, data: null }, 'bad json', '{}', '{"ok":"true","data":null}', '{"ok":false,"error":{}}', '{"ok":true}']) {
    const client = createHost({ postMessage: () => raw }); assert.throws(() => client.query.today(), HostError);
  }
});
test('today defaults to host current date and no hidden network/filesystem helpers exist', () => {
  const sent = []; const client = createHost({ postMessage: raw => { sent.push(JSON.parse(raw)); return '{"ok":true,"data":null}'; } });
  assert.equal(client.query.today(), null); assert.deepEqual(sent, [{ op: 'query.today', args: {} }]);
  assert.equal(client.fetch, undefined); assert.equal(client.fs, undefined); assert.equal(client.context, undefined);
});
