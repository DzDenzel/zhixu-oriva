import { webcrypto } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { runInNewContext } from 'node:vm';
import { render } from 'preact';
import { act } from 'preact/test-utils';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, type ApiClient } from '../src/api/client';
import { Shell } from '../src/components/Shell';
import { ExtensionPage } from '../src/pages/ExtensionPage';
import { PluginsPage } from '../src/pages/PluginsPage';
import { parseContributions } from '../src/plugins/contributions';
import { verifyPluginPackage } from '../src/plugins/package';
import { PluginContext, PluginSlot } from '../src/plugins/PluginSlot';
import { PluginSession, storageSnapshot, type StoreEntry } from '../src/plugins/session';
import { runPlugin } from '../src/plugins/sandbox';
import {
  comparePluginVersions,
  countPendingPluginUpdates,
  resolveInstalledPluginUpdate,
} from '../src/plugins/updates';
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
  return { bytes, entry: { ...officialEntry, contractVersion: 2 as const, sha256 } };
}

async function packStoredPljs(manifest: Record<string, unknown>, script: string) {
  vi.stubGlobal('crypto', webcrypto);
  const enc = new TextEncoder();
  const entries = [
    { name: enc.encode('plugin.json'), data: enc.encode(JSON.stringify(manifest)) },
    { name: enc.encode('index.js'), data: enc.encode(script) },
  ];
  const locals: Uint8Array[] = [];
  const centrals: Uint8Array[] = [];
  let offset = 0;
  for (const item of entries) {
    const local = new Uint8Array(30 + item.name.length + item.data.length);
    const lv = new DataView(local.buffer);
    lv.setUint32(0, 0x04034b50, true);
    lv.setUint16(26, item.name.length, true);
    lv.setUint32(18, item.data.length, true);
    lv.setUint32(22, item.data.length, true);
    local.set(item.name, 30);
    local.set(item.data, 30 + item.name.length);
    locals.push(local);
    const central = new Uint8Array(46 + item.name.length);
    const cv = new DataView(central.buffer);
    cv.setUint32(0, 0x02014b50, true);
    cv.setUint32(20, item.data.length, true);
    cv.setUint32(24, item.data.length, true);
    cv.setUint16(28, item.name.length, true);
    cv.setUint32(42, offset, true);
    central.set(item.name, 46);
    centrals.push(central);
    offset += local.length;
  }
  const cdSize = centrals.reduce((sum, item) => sum + item.length, 0);
  const eocd = new Uint8Array(22);
  const ev = new DataView(eocd.buffer);
  ev.setUint32(0, 0x06054b50, true);
  ev.setUint16(8, entries.length, true);
  ev.setUint16(10, entries.length, true);
  ev.setUint32(12, cdSize, true);
  ev.setUint32(16, offset, true);
  const out = new Uint8Array(offset + cdSize + 22);
  let pos = 0;
  for (const part of [...locals, ...centrals, eocd]) { out.set(part, pos); pos += part.length; }
  const bytes = out.buffer;
  const sha256 = Array.from(new Uint8Array(await webcrypto.subtle.digest('SHA-256', bytes)),
    value => value.toString(16).padStart(2, '0')).join('');
  return { bytes, sha256 };
}

afterEach(() => {
  render(null, dom);
  try { window.sessionStorage?.clear(); } catch { /* ignore */ }
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('Web plugin runtime and sync', () => {
  it('rejects a digest mismatch before ZIP extraction and reads the existing compressed v2 package', async () => {
    const { bytes, entry } = await signedEntry();
    await expect(verifyPluginPackage(bytes, { ...entry, sha256: 'a'.repeat(64) })).rejects.toThrow('插件包校验失败');
    // The Node Blob provides the Web Streams API used by DecompressionStream.
    const nodeBlob = (await import('node:buffer')).Blob;
    vi.stubGlobal('Blob', nodeBlob);
    const verified = await verifyPluginPackage(bytes, entry);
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
      location: { href: 'https://oriva.test/plugin-sandbox.html' },
      URL: Object.assign(class extends URL {}, { createObjectURL: () => 'blob:null/test', revokeObjectURL: vi.fn() }),
      Blob,
      Worker: class { constructor() { return worker; } },
      MessageChannel: class { port1 = { close() {} }; port2 = {}; },
      setTimeout: (finish: () => void, delay: number) => { expect(delay).toBe(2000); trigger = finish; return 1; },
      clearTimeout: vi.fn(),
    });
    onMessage({ source: parent, origin: 'https://oriva.test', ports: [{ postMessage, close() {} }],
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

  it('falls back to the verified same-origin catalog artifact when offline cache sync returns 1002, and rejects tampering', async () => {
    const { entry, bytes } = await signedEntry();
    vi.stubGlobal('Blob', (await import('node:buffer')).Blob);
    const metadata = vi.fn().mockResolvedValueOnce({ userPlugins: [] })
      .mockResolvedValueOnce({ userPlugins: [{ pluginId: entry.id, pluginVersion: entry.version,
        sourceId: entry.sourceId, enabled: true, syncVersion: 1, configJson: null, deleted: false }], pluginRecords: [] });
    const push = vi.fn().mockResolvedValueOnce({ results: [{ key: 'userPlugin:' + entry.id, ok: true, code: 0, version: 1 }] });
    const cachePlugin = vi.fn()
      .mockRejectedValueOnce(new ApiError(1002, '插件缓存失败，请检查目录、包大小和签名'))
      .mockResolvedValueOnce({ sourceId: 'official', pluginId: entry.id, version: entry.version,
        cached: true, downloadUrl: entry.downloadUrl, sha256: 'b'.repeat(64) });
    const api = {
      getSessionGeneration: () => 1, isGenerationCurrent: () => true, pullSyncMetadata: metadata, pushPlugins: push,
      getPluginCatalog: (source: string) => Promise.resolve({ sourceId: source, plugins: source === 'official' ? [entry] : [] }),
      cachePlugin,
      getPluginArtifact: vi.fn().mockResolvedValue(bytes),
    } as unknown as ApiClient;
    const session = new PluginSession(api, vi.fn());
    await session.refresh();
    await session.install(entry);
    expect(cachePlugin).toHaveBeenCalledTimes(1);
    expect(api.getPluginArtifact).toHaveBeenCalledWith(entry.downloadUrl);
    expect(session.state.active).toHaveLength(1);

    await expect(session.install(entry)).rejects.toThrow('缺少有效的插件校验信息');
  });

  it('binds record deltas to the current plugin and uses the latest server record after a 1409', async () => {
    const manifest = {
      id: 'quick-notes', name: '便签', version: '0.1.0', sourceId: 'official', sourceType: 'OFFICIAL',
      type: 'js' as const, contractVersion: 3 as const, entryPoint: 'main', requiredCapabilities: ['STORAGE'],
    };
    const { bytes, sha256 } = await packStoredPljs(manifest, 'function main() { return {}; }');
    const entry: StoreEntry = {
      ...manifest, channel: 'official', description: '便签', sha256,
      downloadUrl: '/api/v1/plugins/artifacts/official/plugin-quick-notes-0.1.0.pljs',
    };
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
    vi.mocked(runPlugin).mockResolvedValueOnce({ result: '{}', changes: [{ key: 'same', json: '{"done":true}' }] })
      .mockResolvedValueOnce({ result: '{}', changes: [] });
    const event = { kind: 'action', slot: 'today.section', actionId: 'toggle' } as const;
    await expect(session.execute(entry.id, event)).rejects.toThrow('其他设备已更新');
    expect(push).toHaveBeenCalledWith({ pluginRecords: [{
      pluginId: entry.id, recordKey: 'same', payloadJson: '{"done":true}', baseVersion: 0,
      clientId: expect.any(String), deleted: false,
    }] });
    await session.execute(entry.id, { kind: 'load', slot: 'today.section' });
    expect(runPlugin).toHaveBeenLastCalledWith(expect.any(String), 'main', expect.any(Object),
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

  it('blocks activation across hydrate, re-enable, and cache hits when policy or digest drifts', async () => {
    const { entry, bytes } = await signedEntry();
    vi.stubGlobal('Blob', (await import('node:buffer')).Blob);
    const install: UserPlugin = { pluginId: entry.id, pluginVersion: entry.version, sourceId: entry.sourceId,
      enabled: true, deleted: false, syncVersion: 1, configJson: null };

    // Missing capability policy on cache fallback prevents activation.
    const noCapSession = new PluginSession({
      getSessionGeneration: () => 1, isGenerationCurrent: () => true,
      pullSyncMetadata: vi.fn().mockResolvedValue({ userPlugins: [install], pluginRecords: [] }),
      getPluginCatalog: vi.fn().mockResolvedValue({ sourceId: 'official', plugins: [] }),
      cachePlugin: vi.fn().mockResolvedValue({ sourceId: 'official', pluginId: entry.id, version: entry.version,
        cached: true, downloadUrl: entry.downloadUrl, sha256: entry.sha256 }),
      getPluginArtifact: vi.fn().mockResolvedValue(bytes),
    } as unknown as ApiClient, vi.fn());
    await noCapSession.refresh();
    expect(noCapSession.state.active).toHaveLength(0);
    expect(noCapSession.state.unavailable).toEqual([entry.id]);

    // Missing capabilities in catalog also prevents activation.
    const incompleteCatalogEntry = { ...entry, requiredCapabilities: undefined as unknown as string[] };
    let offered: StoreEntry[] = [incompleteCatalogEntry];
    const getArtifact = vi.fn().mockResolvedValue(bytes);
    const session = new PluginSession({
      getSessionGeneration: () => 1, isGenerationCurrent: () => true,
      pullSyncMetadata: vi.fn().mockResolvedValue({ userPlugins: [install], pluginRecords: [] }),
      pushPlugins: vi.fn().mockResolvedValue({ results: [{ key: 'userPlugin:' + entry.id, ok: true, code: 0, version: 2 }] }),
      getPluginCatalog: (source: string) => Promise.resolve({ sourceId: source, plugins: source === 'official' ? offered : [] }),
      getPluginArtifact: getArtifact,
    } as unknown as ApiClient, vi.fn());
    await session.refresh(true);
    expect(session.state.active).toHaveLength(0);

    // Valid policy activates and populates memory bundle cache.
    offered = [entry];
    await session.refresh(true);
    expect(session.state.active).toHaveLength(1);
    expect(getArtifact).toHaveBeenCalledTimes(1);

    // Cache hit rejects catalog capability downgrade (same digest & version, fewer capabilities).
    offered = [{ ...entry, requiredCapabilities: ['FEEDBACK'] }];
    await session.refresh(true);
    expect(session.state.active).toHaveLength(0);
    expect(session.state.unavailable).toEqual([entry.id]);

    // Same-version digest swap is blocked on refresh and re-enable.
    offered = [{ ...entry, sha256: 'b'.repeat(64) }];
    await session.refresh(true);
    expect(session.state.active).toHaveLength(0);
    await session.setEnabled(entry.id, false);
    await expect(session.setEnabled(entry.id, true)).rejects.toThrow('已批准版本不一致');
  });

  it('rejects reserved sourceIds in custom source form and enforces read-side storage quota', async () => {
    const cache = vi.fn().mockResolvedValue(undefined);
    const notify = vi.fn();
    render(<PluginsPage session={{ cache } as unknown as PluginSession}
      state={{ catalog: [], installs: [], active: [], unavailable: [], loading: false, revision: 0 }} onNotify={notify} />, dom);
    const form = dom.querySelector('details form') as HTMLFormElement;
    const setField = (name: string, value: string) => {
      (form.elements.namedItem(name) as HTMLInputElement).value = value;
    };
    const submit = async (sourceId: string, fingerprint: string, catalogUrl = 'https://example.org/catalog.json') => {
      setField('sourceId', sourceId);
      setField('pluginId', 'demo');
      setField('catalogUrl', catalogUrl);
      setField('fingerprint', fingerprint);
      await act(() => { form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true })); });
    };

    await submit('official', 'C5:9E:81:65:8F:31:08:29:B4:23:BE:24:2D:C3:28:B3:76:CB:CE:1B:C6:1C:1F:F2:31:31:61:12:41:2B:8C:44');
    await submit('third-party', '71:DC:CF:31:C4:2D:EE:68:04:AA:18:20:0C:5B:E1:E3:7B:07:7C:59:9E:54:92:5F:DE:C9:21:F1:6E:4B:EF:67');
    expect(cache).not.toHaveBeenCalled();

    await submit('oriva-community-examples', '2A:40:62:3D:87:76:CA:F6:51:83:94:8D:CA:16:E4:2F:9A:49:89:F4:83:09:CF:87:0E:79:D6:C5:3F:DE:17:30',
      'https://dzdenzel.github.io/zhixu-oriva/catalog.json');
    expect(cache).toHaveBeenCalledOnce();

    // Read-side quota enforces 16 KiB and 200 active keys per plugin while keeping isolation.
    const oversized = '"' + 'a'.repeat(16383) + '"';
    expect(() => storageSnapshot([
      { pluginId: 'other', recordKey: 'big', payloadJson: oversized, deleted: false, version: 1 },
      { pluginId: 'mine', recordKey: 'ok', payloadJson: '"v"', deleted: false, version: 1 },
    ], 'mine')).not.toThrow();
    expect(() => storageSnapshot([
      { pluginId: 'mine', recordKey: 'big', payloadJson: oversized, deleted: false, version: 1 },
    ], 'mine')).toThrow('插件数据超出允许范围');
    const many: PluginRecord[] = Array.from({ length: 201 }, (_, i) => ({
      pluginId: 'mine', recordKey: 'k' + i, payloadJson: '1', deleted: false, version: 1,
    }));
    expect(() => storageSnapshot(many, 'mine')).toThrow('插件存储已满');
  });

  it('offers explicit 立即更新 action for unavailable same-version digest changes in PluginsPage', async () => {
    const { entry } = await signedEntry();
    const installFn = vi.fn().mockResolvedValue(undefined);
    const session = { install: installFn } as unknown as PluginSession;
    const notify = vi.fn();
    render(
      <PluginsPage
        session={session}
        state={{
          catalog: [entry],
          active: [],
          installs: [{ pluginId: entry.id, pluginVersion: entry.version, sourceId: entry.sourceId, enabled: true, deleted: false, syncVersion: 2, configJson: null }],
          unavailable: [entry.id],
          loading: false,
          revision: 1,
        }}
        onNotify={notify}
      />,
      dom,
    );
    const tag = [...dom.querySelectorAll('.tag')].find((el) => el.textContent === '待更新');
    expect(tag).toBeTruthy();
    const btn = [...dom.querySelectorAll('button')].find((b) => b.textContent === '立即更新');
    expect(btn).toBeTruthy();
    await act(() => btn!.click());
    expect(dom.querySelector('#install-plugin-title')?.textContent).toBe(`更新「${entry.name}」？`);
    const confirm = [...dom.querySelectorAll('button')].find((b) => b.textContent === '确认更新');
    expect(confirm).toBeTruthy();
    await act(() => confirm!.click());
    expect(installFn).toHaveBeenCalledOnce();
  });

  it('compares semver plugin versions, resolves updates, and counts pending updates', () => {
    expect(comparePluginVersions('0.1.0', '0.2.0')).toBeLessThan(0);
    expect(comparePluginVersions('0.2.0', '0.10.0')).toBeLessThan(0);
    expect(comparePluginVersions('0.10.0', '0.2.0')).toBeGreaterThan(0);
    expect(comparePluginVersions('1.0.0-rc.1', '1.0.0')).toBeLessThan(0);
    expect(comparePluginVersions('1.0.0', '1.0.0-rc.1')).toBeGreaterThan(0);
    expect(comparePluginVersions('1.0.0', '1.0.0')).toBe(0);

    const v010: StoreEntry = { ...officialEntry, version: '0.1.0', requiredCapabilities: ['QUERY_TODAY', 'FEEDBACK'] };
    const v020: StoreEntry = { ...officialEntry, version: '0.2.0', requiredCapabilities: ['QUERY_TODAY', 'FEEDBACK', 'STORAGE'] };
    const v0100: StoreEntry = { ...officialEntry, version: '0.10.0', requiredCapabilities: ['QUERY_TODAY', 'FEEDBACK', 'STORAGE'] };
    const digestEntry: StoreEntry = { ...officialEntry, id: 'daily-quote', version: '1.0.0' };
    const otherSourceEntry: StoreEntry = { ...officialEntry, id: 'other-plugin', sourceId: 'community', channel: 'third-party', version: '2.0.0' };

    const versionInstall: UserPlugin = {
      pluginId: 'focus-advice',
      pluginVersion: '0.1.0',
      sourceId: 'official',
      enabled: true,
      deleted: false,
      syncVersion: 1,
      configJson: null,
    };
    const digestInstall: UserPlugin = {
      pluginId: 'daily-quote',
      pluginVersion: '1.0.0',
      sourceId: 'official',
      enabled: true,
      deleted: false,
      syncVersion: 1,
      configJson: null,
    };
    const unavailableInstall: UserPlugin = {
      pluginId: 'missing-pkg',
      pluginVersion: '1.0.0',
      sourceId: 'official',
      enabled: true,
      deleted: false,
      syncVersion: 1,
      configJson: null,
    };
    const deletedInstall: UserPlugin = { ...versionInstall, deleted: true };
    const differentSourceInstall: UserPlugin = {
      pluginId: 'other-plugin',
      pluginVersion: '1.0.0',
      sourceId: 'official',
      enabled: true,
      deleted: false,
      syncVersion: 1,
      configJson: null,
    };

    const catalog = [v010, v020, v0100, digestEntry, otherSourceEntry];

    expect(resolveInstalledPluginUpdate(versionInstall, catalog, [])).toEqual({
      kind: 'version',
      entry: v0100,
      addedCapabilities: ['STORAGE'],
    });
    expect(resolveInstalledPluginUpdate(digestInstall, catalog, ['daily-quote'])).toEqual({
      kind: 'digest-refresh',
      entry: digestEntry,
      addedCapabilities: [],
    });
    expect(resolveInstalledPluginUpdate(unavailableInstall, catalog, ['missing-pkg'])).toEqual({
      kind: 'unavailable',
      entry: null,
      addedCapabilities: [],
    });
    expect(resolveInstalledPluginUpdate(digestInstall, catalog, [])).toBeNull();
    expect(resolveInstalledPluginUpdate(differentSourceInstall, catalog, [])).toBeNull();

    expect(
      countPendingPluginUpdates(
        [versionInstall, digestInstall, unavailableInstall, deletedInstall, differentSourceInstall],
        catalog,
        ['daily-quote', 'missing-pkg'],
      ),
    ).toBe(2);
  });

  it('offers smooth version upgrade in PluginsPage without duplicating 0.2.0 in 发现插件', async () => {
    const { entry } = await signedEntry();
    const v020Entry: StoreEntry = {
      ...entry,
      version: '0.2.0',
      downloadUrl: '/api/v1/plugins/artifacts/official/plugin-focus-advice-0.2.0.pljs',
    };
    const installFn = vi.fn().mockResolvedValue(undefined);
    const session = { install: installFn } as unknown as PluginSession;
    const notify = vi.fn();

    render(
      <PluginsPage
        session={session}
        state={{
          catalog: [v020Entry],
          active: [],
          installs: [{
            pluginId: entry.id,
            pluginVersion: '0.1.0',
            sourceId: entry.sourceId,
            enabled: true,
            deleted: false,
            syncVersion: 1,
            configJson: null,
          }],
          unavailable: [],
          loading: false,
          revision: 1,
        }}
        onNotify={notify}
      />,
      dom,
    );

    const installedSection = dom.querySelector('section[aria-labelledby="installed-plugins"]');
    expect(installedSection?.querySelector('.tag')?.textContent).toBe('可升级 v0.2.0');
    expect(installedSection?.textContent).toContain('确认前可继续使用旧版');
    const upgradeBtn = [...(installedSection?.querySelectorAll('button') ?? [])].find((b) => b.textContent === '升级到 v0.2.0');
    expect(upgradeBtn).toBeTruthy();

    const discoverSection = dom.querySelector('section[aria-labelledby="discover-plugins"]');
    expect(discoverSection?.querySelectorAll('article')).toHaveLength(0);
    expect(discoverSection?.textContent).toContain('暂无可安装的插件');

    await act(() => upgradeBtn!.click());
    expect(dom.querySelector('#install-plugin-title')?.textContent).toBe(`升级「${v020Entry.name}」至 v0.2.0？`);
    const confirm = [...dom.querySelectorAll('button')].find((b) => b.textContent === '确认更新');
    expect(confirm).toBeTruthy();
    await act(() => confirm!.click());
    expect(installFn).toHaveBeenCalledOnce();
    expect(installFn).toHaveBeenCalledWith(v020Entry);
  });

  it('renders nav-badge on /plugins in Shell when pluginUpdateCount > 0 and omits it when 0', () => {
    render(
      <Shell
        currentPath="/today"
        me={null}
        theme="light"
        toast={null}
        pluginUpdateCount={2}
        onDismissToast={vi.fn()}
        onToggleTheme={vi.fn()}
        onLogout={vi.fn()}
      >
        <div>内容</div>
      </Shell>,
      dom,
    );

    const badge = dom.querySelector('a[href="/plugins"] .nav-badge');
    expect(badge?.textContent).toBe('2');
    expect(badge?.getAttribute('aria-label')).toBe('2 个扩展有新版本');
    expect(dom.querySelectorAll('.nav-badge')).toHaveLength(1);

    render(
      <Shell
        currentPath="/today"
        me={null}
        theme="light"
        toast={null}
        pluginUpdateCount={0}
        onDismissToast={vi.fn()}
        onToggleTheme={vi.fn()}
        onLogout={vi.fn()}
      >
        <div>内容</div>
      </Shell>,
      dom,
    );

    expect(dom.querySelector('a[href="/plugins"] .nav-badge')).toBeNull();
    expect(dom.querySelectorAll('.nav-badge')).toHaveLength(0);
  });

  it('renders a calm empty state in ExtensionPage when no plugin declares nav.extension or assistant.tool', async () => {
    const { entry } = await signedEntry();
    const session = {} as unknown as PluginSession;
    render(
      <PluginContext.Provider value={{
        session,
        active: [{
          manifest: { ...entry, contractVersion: 2, contributions: [] },
          script: '',
          install: { pluginId: entry.id, pluginVersion: entry.version, sourceId: entry.sourceId, enabled: true, deleted: false, syncVersion: 1, configJson: null },
        }],
        revision: 1,
        draftPlan: vi.fn(),
        notify: vi.fn(),
      }}>
        <ExtensionPage />
      </PluginContext.Provider>,
      dom,
    );
    expect(dom.querySelector('.extension-empty-state')?.textContent).toContain('暂无已启用的扩展界面');
    const buttons = [...dom.querySelectorAll('.extension-empty-actions button')].map((b) => b.textContent);
    expect(buttons).toEqual(['前往插件商店', '返回今日']);
  });
});
