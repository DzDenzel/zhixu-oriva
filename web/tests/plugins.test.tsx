import { webcrypto } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { runInNewContext } from 'node:vm';
import { render } from 'preact';
import { act } from 'preact/test-utils';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ApiClient } from '../src/api/client';
import { PluginsPage } from '../src/pages/PluginsPage';
import { parseContributions } from '../src/plugins/contributions';
import { verifyPluginPackage } from '../src/plugins/package';
import { PluginContext, PluginSlot } from '../src/plugins/PluginSlot';
import { PluginSession, storageSnapshot, type StoreEntry } from '../src/plugins/session';
import { runPlugin } from '../src/plugins/sandbox';
import type { PluginRecord, UserPlugin } from '../src/types';

const testDir = dirname(fileURLToPath(import.meta.url));
const fixture = readFileSync(resolve(testDir, '../../backend/plugins/official/plugin-focus-advice-0.1.0.pljs'));
const officialEntry: StoreEntry = {
  id: 'focus-advice', version: '0.1.0', sourceId: 'official', channel: 'official', name: '专注建议',
  description: '查看今日安排以生成专注建议。', entryPoint: 'entryPoint', contractVersion: 2,
  requiredCapabilities: ['QUERY_TODAY', 'FEEDBACK'], downloadUrl: '/api/v1/plugins/artifacts/official/plugin-focus-advice-0.1.0.pljs',
};
const dom = document.createElement('div');
document.body.append(dom);

vi.mock('../src/plugins/sandbox', () => ({ runPlugin: vi.fn() }));

async function signedEntry() {
  vi.stubGlobal('crypto', webcrypto);
  const bytes = fixture.slice().buffer;
  const sha256 = Array.from(new Uint8Array(await webcrypto.subtle.digest('SHA-256', bytes)),
    value => value.toString(16).padStart(2, '0')).join('');
  return { bytes, entry: { ...officialEntry, sha256 } };
}

afterEach(() => {
  render(null, dom);
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('Web plugin runtime and sync', () => {
  it('rejects a digest mismatch before ZIP extraction and reads the existing compressed v2 package', async () => {
    const { bytes, entry } = await signedEntry();
    await expect(verifyPluginPackage(bytes, { ...entry, sha256: 'a'.repeat(64) }, 'official')).rejects.toThrow('插件包校验失败');
    // The Node Blob provides the Web Streams API used by DecompressionStream.
    const nodeBlob = (await import('node:buffer')).Blob;
    vi.stubGlobal('Blob', nodeBlob);
    const verified = await verifyPluginPackage(bytes, entry, 'official');
    expect(verified.manifest).toMatchObject({ id: entry.id, contractVersion: 2 });
    expect(verified.script).toContain('function entryPoint(');
  });

  it('terminates a Worker that never replies at the 2000 ms watchdog boundary', () => {
    const file = resolve(testDir, '../public/web-assets/plugin-sandbox.js');
    const parent = {};
    const worker = { postMessage: vi.fn(), terminate: vi.fn(), addEventListener: vi.fn() };
    const postMessage = vi.fn();
    let onMessage!: (event: Record<string, unknown>) => void;
    let trigger!: () => void;
    runInNewContext(readFileSync(file, 'utf-8'), {
      parent,
      document,
      window: { addEventListener: (_: string, handler: typeof onMessage) => { onMessage = handler; } },
      location: { href: 'https://planlock.test/plugin-sandbox.html' },
      URL: Object.assign(class extends URL {}, { createObjectURL: () => 'blob:null/test', revokeObjectURL: vi.fn() }),
      Blob,
      Worker: class { constructor() { return worker; } },
      MessageChannel: class { port1 = { close() {} }; port2 = {}; },
      setTimeout: (finish: () => void, delay: number) => { expect(delay).toBe(2000); trigger = finish; return 1; },
      clearTimeout: vi.fn(),
    });
    onMessage({ source: parent, origin: 'https://planlock.test', ports: [{ postMessage, close() {} }],
      data: { type: 'run-plugin', script: 'function entryPoint() { while (true) {} }', snapshot: {} } });
    expect(worker.postMessage).toHaveBeenCalledOnce();
    expect(worker.terminate).not.toHaveBeenCalled();
    trigger();
    expect(worker.terminate).toHaveBeenCalledOnce();
    expect(postMessage).toHaveBeenCalledWith({ error: '插件运行超时（2 秒）' });
  });

  it('prehydrates raw JSON records only for the active plugin and excludes tombstones', () => {
    const record = (pluginId: string, recordKey: string, payloadJson: string, deleted = false): PluginRecord =>
      ({ pluginId, recordKey, payloadJson, deleted, version: 2 });
    const snapshot = storageSnapshot([
      record('one', 'item', '{"text":"mine"}'), record('two', 'item', '{"text":"theirs"}'),
      record('one', 'removed', '{}', true), record('two', 'secret', '{}'),
    ], 'one');
    expect(snapshot).toEqual({ item: '{"text":"mine"}' });
  });

  it('renders empty slots without a wrapper and rejects unsupported declarations', async () => {
    const session = { execute: vi.fn().mockResolvedValue({ contributions: [] }) } as unknown as PluginSession;
    const { entry } = await signedEntry();
    const active = [{
      install: { pluginId: entry.id, pluginVersion: entry.version, sourceId: entry.sourceId,
        enabled: true, deleted: false, syncVersion: 1, configJson: null },
      manifest: { ...entry, contractVersion: 2 as const, contributions: [{ slot: 'today.section', id: 'invalid', kind: 'HTML' }] },
      script: '',
    }];
    await act(() => render(<PluginContext.Provider value={{ session, active, revision: 0, draftPlan: vi.fn(), notify: vi.fn() }}>
      <PluginSlot slot="today.section" />
    </PluginContext.Provider>, dom));
    expect(dom.childNodes).toHaveLength(0);
    expect(parseContributions([{ slot: 'today.section', kind: 'Badge', id: 'b', text: '<img>', tone: 'warn' }],
      'today.section')).toEqual([{ id: 'b', kind: 'Badge', text: '<img>', tone: 'warn' }]);
  });

  it('keeps action feedback when a pending contribution load finishes afterward', async () => {
    let finishLoad!: (value: { contributions: unknown[] }) => void;
    const execute = vi.fn()
      .mockImplementationOnce(() => new Promise(resolve => { finishLoad = resolve; }))
      .mockResolvedValueOnce({ message: '已保存' });
    const notify = vi.fn();
    const active = [{
      install: { pluginId: 'one', pluginVersion: '1', sourceId: 'official', enabled: true,
        deleted: false, syncVersion: 1, configJson: null },
      manifest: { id: 'one', name: 'One', sourceId: 'official', version: '1', contractVersion: 2 as const,
        requiredCapabilities: [], entryPoint: 'main', contributions: [
          { id: 'a', kind: 'ActionRow', slot: 'plan.detail.protection', actionId: 'act', label: '操作' },
        ] },
      script: '',
    }];
    await act(() => render(<PluginContext.Provider value={{ session: { execute } as unknown as PluginSession,
      active, revision: 0, draftPlan: vi.fn(), notify }}>
      <PluginSlot slot="plan.detail.protection" planId={1} />
    </PluginContext.Provider>, dom));
    await act(() => dom.querySelector('button')!.click());
    await act(() => finishLoad({ contributions: [] }));
    expect(notify).toHaveBeenCalledWith('已保存');
    expect(dom.querySelector('button')?.textContent).toBe('操作');
  });

  it('sends locked install fields and reloads Android enablement after a 1409', async () => {
    const { entry, bytes } = await signedEntry();
    vi.stubGlobal('Blob', (await import('node:buffer')).Blob);
    // Keep the install disabled until installation succeeds, then emulate a phone-side update.
    const install = (syncVersion: number, enabled = true): UserPlugin => ({
      pluginId: entry.id, pluginVersion: entry.version, sourceId: entry.sourceId, enabled,
      syncVersion, configJson: null, deleted: false,
    });
    const metadata = vi.fn().mockResolvedValueOnce({ userPlugins: [] })
      .mockResolvedValueOnce({ userPlugins: [install(1)], pluginRecords: [{ pluginId: 'other', recordKey: 'shared',
        payloadJson: '{"text":"phone"}', version: 0, deleted: false }] })
      .mockResolvedValueOnce({ userPlugins: [install(2, false)], pluginRecords: [] });
    const push = vi.fn().mockResolvedValueOnce({ results: [{ key: 'userPlugin:' + entry.id, ok: true, code: 0, version: 1 }] })
      .mockResolvedValueOnce({ results: [{ key: 'userPlugin:' + entry.id, ok: false, code: 1409 }] });
    const api = {
      getSessionGeneration: () => 1, isGenerationCurrent: () => true, pullSyncMetadata: metadata, pushPlugins: push,
      getPluginCatalog: (source: string) => Promise.resolve({ sourceId: source, plugins: source === 'official' ? [entry] : [] }),
      cachePlugin: vi.fn().mockResolvedValue({ sourceId: 'official', pluginId: entry.id, version: entry.version,
        cached: true, downloadUrl: entry.downloadUrl, sha256: entry.sha256 }),
      getPluginArtifact: vi.fn().mockResolvedValue(bytes),
    } as unknown as ApiClient;
    const session = new PluginSession(api, vi.fn());
    await session.refresh();
    await session.install(entry);
    expect(api.cachePlugin).toHaveBeenCalledWith({ sourceId: entry.sourceId, pluginId: entry.id });
    expect(push).toHaveBeenNthCalledWith(1, { userPlugins: [{
      pluginId: entry.id, pluginVersion: entry.version, sourceId: entry.sourceId, enabled: true,
      deleted: false, configJson: null, baseVersion: null,
    }] });
    expect(session.state.active).toHaveLength(1);
    await expect(session.setEnabled(entry.id, false)).rejects.toThrow('其他设备已更新');
    expect(push).toHaveBeenNthCalledWith(2, { userPlugins: [expect.objectContaining({ baseVersion: 1, enabled: false })] });
    expect(session.state.active).toHaveLength(0);
    expect(session.state.installs).toEqual([install(2, false)]);
  });

  it('binds record deltas to the current plugin and uses the latest server record after a 1409', async () => {
    const { entry, bytes } = await signedEntry();
    vi.stubGlobal('Blob', (await import('node:buffer')).Blob);
    const install: UserPlugin = { pluginId: entry.id, pluginVersion: entry.version, sourceId: entry.sourceId,
      enabled: true, deleted: false, syncVersion: 1, configJson: null };
    const own: PluginRecord = { pluginId: entry.id, recordKey: 'same', version: 0, deleted: false, payloadJson: '{"done":false}' };
    const other: PluginRecord = { ...own, pluginId: 'other', version: 77 };
    const metadata = vi.fn().mockResolvedValueOnce({ userPlugins: [install], pluginRecords: [own, other] })
      .mockResolvedValue({ userPlugins: [install], pluginRecords: [{ ...own, version: 1, payloadJson: '{"phone":true}' }, other] });
    const push = vi.fn().mockResolvedValue({ results: [{ key: 'pluginRecord:' + entry.id + ':same', ok: false, code: 1409 }] });
    const session = new PluginSession({
      getSessionGeneration: () => 1, isGenerationCurrent: () => true, pullSyncMetadata: metadata, pushPlugins: push,
      getPluginCatalog: (source: string) => Promise.resolve({ sourceId: source, plugins: source === 'official' ? [entry] : [] }),
      getPluginArtifact: vi.fn().mockResolvedValue(bytes), listPlans: async () => [], listSchedules: async () => [],
      getToday: async () => null,
    } as unknown as ApiClient, vi.fn());
    await session.refresh();
    session.state.active[0].manifest.requiredCapabilities.push('STORAGE');
    vi.mocked(runPlugin).mockResolvedValueOnce({ result: '{}', changes: [{ key: 'same', json: '{"done":true}' }] })
      .mockResolvedValueOnce({ result: '{}', changes: [] });
    const event = { kind: 'action', slot: 'today.section', actionId: 'toggle' } as const;
    await expect(session.execute(entry.id, event)).rejects.toThrow('其他设备已更新');
    expect(push).toHaveBeenCalledWith({ pluginRecords: [{
      pluginId: entry.id, recordKey: 'same', payloadJson: '{"done":true}', baseVersion: 0,
      clientId: expect.any(String), deleted: false,
    }] });
    await session.execute(entry.id, { kind: 'load', slot: 'today.section' });
    expect(runPlugin).toHaveBeenLastCalledWith(expect.any(String), 'entryPoint', expect.any(Object),
      expect.objectContaining({ records: { same: '{"phone":true}' } }), expect.any(AbortSignal));
  });

  it('shows one permission sentence before installation and hides ordinary hash or engineering details', async () => {
    const { entry } = await signedEntry();
    const install = vi.fn().mockResolvedValue(undefined);
    const session = { install } as unknown as PluginSession;
    const notify = vi.fn();
    render(<PluginsPage session={session} state={{ catalog: [{ ...entry, description: '<script>unsafe</script>' }],
      active: [], installs: [], unavailable: [], loading: false, revision: 0 }} onNotify={notify} />, dom);
    expect(dom.textContent).toContain('已安装');
    expect(dom.textContent).toContain('发现插件');
    expect(dom.querySelector('script')).toBeNull();
    expect(dom.textContent).not.toMatch(/[a-f0-9]{64}|产物摘要|信任锚|协议版本/);
    expect(dom.querySelector('details')?.open).toBe(false);
    const button = (label: string) => [...dom.querySelectorAll('button')].find(candidate => candidate.textContent === label)!;
    await act(() => button('安装').click());
    expect(install).not.toHaveBeenCalled();
    expect(dom.querySelectorAll('dialog[open] p')).toHaveLength(1);
    expect(dom.querySelector('dialog')?.textContent).toContain('读取今日安排、显示操作反馈');
    await act(() => button('确认安装').click());
    expect(install).toHaveBeenCalledOnce();
    expect(notify).toHaveBeenCalledWith('插件已安装并启用。');
  });
});
