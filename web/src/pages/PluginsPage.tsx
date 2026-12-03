import { useState } from 'preact/hooks';
import { StaleSessionError } from '../api/client';
import { Dialog } from '../components/Dialog';
import type { PluginSession, StoreEntry } from '../plugins/session';
import {
  countPendingPluginUpdates,
  isInstalledSameSource,
  pickLatestCatalogEntry,
  resolveInstalledPluginUpdate,
} from '../plugins/updates';

const PERMISSIONS: Record<string, string> = {
  QUERY_TODAY: '读取今日安排',
  QUERY_PLAN: '读取计划',
  QUERY_REPORT: '读取节奏报告',
  STORAGE: '保存并同步自己的数据',
  FEEDBACK: '显示操作反馈',
};

const RESERVED_SOURCE_IDS = new Set(['official', 'third-party']);

const TRUSTED_FINGERPRINTS = new Map([
  ['oriva-community-examples', '2A40623D8776CAF65183948DCA16E42F9A4989F48309CF870E79D6C53FDE1730'],
]);

interface PluginsPageProps {
  session: PluginSession | null;
  state: PluginSession['state'] | null;
  onNotify: (text: string, tone?: 'ok' | 'warn' | 'error') => void;
}

type ConfirmAction = {
  entry: StoreEntry;
  mode: 'install' | 'digest-refresh' | 'version';
  addedCapabilities: string[];
  currentVersion?: string;
};

export function PluginsPage({ session, state, onNotify }: PluginsPageProps) {
  const [confirm, setConfirm] = useState<ConfirmAction | null>(null);
  const [remove, setRemove] = useState<{ id: string; name: string } | null>(null);
  const [busy, setBusy] = useState(false);
  const [filter, setFilter] = useState<'all' | 'official' | 'third-party'>('all');
  const installs = state?.installs ?? [];
  const catalog = state?.catalog ?? [];
  const active = state?.active ?? [];
  const unavailableIds = state?.unavailable ?? [];
  const latestBySourcePlugin = new Map<string, StoreEntry[]>();
  for (const entry of catalog) {
    if (filter !== 'all' && entry.channel !== filter) continue;
    if (isInstalledSameSource(entry, installs)) continue;
    const key = `${entry.sourceId}\0${entry.id}`;
    const list = latestBySourcePlugin.get(key) ?? [];
    list.push(entry);
    latestBySourcePlugin.set(key, list);
  }
  const offers = [...latestBySourcePlugin.values()]
    .map(pickLatestCatalogEntry)
    .filter((entry): entry is StoreEntry => entry !== null);
  const pendingUpdateCount = countPendingPluginUpdates(installs, catalog, unavailableIds);
  const permissions = confirm?.entry.requiredCapabilities.flatMap(cap => PERMISSIONS[cap] ? [PERMISSIONS[cap]] : []) ?? [];
  const addedPermissionLabels = confirm?.addedCapabilities.flatMap(cap => PERMISSIONS[cap] ? [PERMISSIONS[cap]] : []) ?? [];

  async function perform(work: () => Promise<unknown>, success?: string) {
    if (busy) return;
    setBusy(true);
    try {
      await work();
      if (success) onNotify(success);
    } catch (error) {
      if (!(error instanceof StaleSessionError)) {
        onNotify(error instanceof Error ? error.message : '暂时无法完成，请稍后重试。', 'error');
      }
    } finally {
      setBusy(false);
    }
  }

  function addSource(event: SubmitEvent) {
    event.preventDefault();
    if (!session || !(event.currentTarget instanceof HTMLFormElement)) return;
    const form = new FormData(event.currentTarget);
    const sourceId = String(form.get('sourceId') ?? '').trim();
    const pluginId = String(form.get('pluginId') ?? '').trim();
    const catalogUrl = String(form.get('catalogUrl') ?? '').trim();
    const fingerprint = String(form.get('fingerprint') ?? '').trim().replace(/:/g, '').toUpperCase();
    if (RESERVED_SOURCE_IDS.has(sourceId)) {
      onNotify('官方或默认社区来源已内置，请使用自定义来源标识。', 'error');
      return;
    }
    if (!fingerprint || TRUSTED_FINGERPRINTS.get(sourceId) !== fingerprint) {
      onNotify('来源和签名指纹与当前信任配置不符。', 'error');
      return;
    }
    let url: URL;
    try { url = new URL(catalogUrl); } catch { onNotify('请输入有效的 HTTPS 目录地址。', 'error'); return; }
    if (url.protocol !== 'https:' || url.username || url.password || url.hash) {
      onNotify('请输入有效的 HTTPS 目录地址。', 'error');
      return;
    }
    void perform(() => session.cache({ sourceId, pluginId, catalogUrl: url.href }), '已载入插件来源。');
  }

  return <div class="stack-lg">
    <header class="page-header">
      <h1 class="page-title">插件商店</h1>
      <button type="button" class="btn btn-sm" disabled={!session || busy}
        onClick={() => session && void perform(() => session.refresh(true))}>刷新</button>
    </header>

    {state?.error && <p class="notice notice-brass" role="status">{state.error}</p>}
    {pendingUpdateCount > 0 && (
      <p class="notice notice-brass" role="status">
        发现 {pendingUpdateCount} 个扩展有新版本，确认更新后即可使用最新功能与修复。
      </p>
    )}
    <div class="plugin-store">
      <section class="stack-md" aria-labelledby="installed-plugins">
        <h2 class="section-title" id="installed-plugins">已安装</h2>
        {!installs.length && <p class="paper-card muted">{state?.loading ? '正在同步安装记录…' : '还没有安装插件。'}</p>}
        {installs.map(install => {
          const activePlugin = active.find(plugin => plugin.manifest.id === install.pluginId);
          const update = resolveInstalledPluginUpdate(
            install,
            catalog,
            unavailableIds,
            activePlugin?.manifest.requiredCapabilities,
          );
          const exactOffer = catalog.find(entry => entry.id === install.pluginId && entry.sourceId === install.sourceId &&
            entry.version === install.pluginVersion);
          const offer = update?.entry ?? exactOffer ?? catalog.find(entry => entry.id === install.pluginId && entry.sourceId === install.sourceId);
          const name = activePlugin?.manifest.name ?? offer?.name ?? install.pluginId;
          const badgeClass = update?.kind === 'version' || update?.kind === 'digest-refresh'
            ? 'tag-brass'
            : update?.kind === 'unavailable' || !install.enabled
              ? 'tag-stone'
              : 'tag-jade';
          const badgeText = update?.kind === 'version'
            ? `可升级 v${update.entry!.version}`
            : update?.kind === 'digest-refresh'
              ? '待更新'
              : update?.kind === 'unavailable'
                ? '暂不可用'
                : install.enabled
                  ? '已启用'
                  : '已停用';
          const description = activePlugin?.manifest.description ?? offer?.description;
          return <article class="paper-card stack-sm" key={install.pluginId}>
            <div class="row-between"><h3 class="section-title">{name}</h3>
              <span class={`tag ${badgeClass}`}>
                {badgeText}
              </span></div>
            {description && <p class="muted">{description}</p>}
            {update?.kind === 'digest-refresh' && (
              <p class="muted">检测到扩展包已更新，确认更新后即可恢复启用（已有数据会保留）。</p>
            )}
            {update?.kind === 'version' && update.entry && (
              <p class="muted">当前 v{install.pluginVersion} · 商店已发布 v{update.entry.version}，确认前可继续使用旧版。</p>
            )}
            {update?.kind === 'unavailable' && (
              <p class="muted">扩展包校验暂未就绪，请点击右上角「刷新」同步最新目录。</p>
            )}
            <div class="row-wrap">
              {(update?.kind === 'version' || update?.kind === 'digest-refresh') && update.entry && (
                <button type="button" class="btn btn-primary btn-sm" disabled={!session || busy}
                  onClick={() => setConfirm({
                    entry: update.entry!,
                    mode: update.kind === 'version' ? 'version' : 'digest-refresh',
                    addedCapabilities: update.addedCapabilities,
                    currentVersion: install.pluginVersion,
                  })}>
                  {update.kind === 'version' ? `升级到 v${update.entry.version}` : '立即更新'}
                </button>
              )}
              <button type="button" class="btn btn-sm" disabled={!session || busy}
                onClick={() => session && void perform(() => session.setEnabled(install.pluginId, !install.enabled),
                  install.enabled ? '插件已停用。' : '插件已启用。')}>{install.enabled ? '停用' : '启用'}</button>
              <button type="button" class="btn btn-sm btn-ghost" disabled={busy}
                onClick={() => setRemove({ id: install.pluginId, name })}>卸载</button>
            </div>
          </article>;
        })}
      </section>

      <section class="stack-md" aria-labelledby="discover-plugins">
        <div class="row-between"><h2 class="section-title" id="discover-plugins">发现插件</h2>
          <select class="input plugin-filter" aria-label="插件来源" value={filter}
            onChange={event => setFilter(event.currentTarget.value as typeof filter)}>
            <option value="all">全部</option>
            <option value="official">精选</option>
            <option value="third-party">社区</option>
          </select></div>
        {offers.length === 0 && <p class="paper-card muted">{state?.loading ? '正在加载插件…' : '暂无可安装的插件。'}</p>}
        {offers.map(entry => <article key={JSON.stringify([entry.sourceId, entry.id, entry.version])} class="paper-card stack-sm">
          <div class="row-between"><h3 class="section-title">{entry.name}</h3>
            <button type="button" class="btn btn-primary btn-sm" disabled={!session || busy}
              onClick={() => setConfirm({ entry, mode: 'install', addedCapabilities: [] })}>安装</button></div>
          {entry.description && <p class="muted">{entry.description}</p>}
          {entry.author && <small class="muted">作者 {entry.author}</small>}
        </article>)}
      </section>
    </div>

    <details class="paper-card plugin-developer-options">
      <summary>开发者选项</summary>
      <form class="stack-md" onSubmit={addSource}>
        <div class="grid-2">
          <label class="field"><span class="field-label">来源标识</span><input class="input" name="sourceId" required maxLength={128} /></label>
          <label class="field"><span class="field-label">插件标识</span><input class="input" name="pluginId" required maxLength={128} /></label>
          <label class="field"><span class="field-label">目录地址</span><input class="input" name="catalogUrl" type="url" required maxLength={2048} /></label>
          <label class="field"><span class="field-label">签名指纹</span><input class="input" name="fingerprint" required maxLength={95} /></label>
        </div>
        <div><button type="submit" class="btn btn-sm" disabled={!session || busy}>载入来源</button></div>
      </form>
    </details>

    {confirm && <Dialog
      title={confirm.mode === 'install'
        ? `安装「${confirm.entry.name}」？`
        : confirm.mode === 'version'
          ? `升级「${confirm.entry.name}」至 v${confirm.entry.version}？`
          : `更新「${confirm.entry.name}」？`}
      titleId="install-plugin-title"
      onClose={() => setConfirm(null)}
    >
      <p>
        {confirm.mode === 'install'
          ? (permissions.length
            ? `此插件可以${permissions.join('、')}，确认安装并同步到你的设备？`
            : '此插件将在你的设备上启用并同步安装状态，确认安装？')
          : addedPermissionLabels.length
            ? `新版扩展新增授权：${addedPermissionLabels.join('、')}（共需${permissions.join('、')}），确认更新并同步到你的设备？`
            : permissions.length
              ? `此扩展已发布新版（v${confirm.entry.version}），将保留已有数据并授权${permissions.join('、')}，确认更新？`
              : `此扩展已发布新版（v${confirm.entry.version}），确认更新并同步到你的设备？`}
      </p>
      <div class="row-wrap">
        <button type="button" class="btn" autoFocus onClick={() => setConfirm(null)}>取消</button>
        <button type="button" class="btn btn-primary" disabled={busy || !session} onClick={() => {
          const { entry, mode } = confirm;
          setConfirm(null);
          if (session) {
            void perform(
              () => session.install(entry),
              mode === 'install' ? '插件已安装并启用。' : '扩展已更新并启用。',
            );
          }
        }}>{confirm.mode === 'install' ? '确认安装' : '确认更新'}</button>
      </div>
    </Dialog>}

    {remove && <Dialog title={`卸载「${remove.name}」？`} titleId="remove-plugin-title" onClose={() => setRemove(null)}>
      <p>卸载将同步到其他设备。</p>
      <div class="row-wrap">
        <button type="button" class="btn" autoFocus onClick={() => setRemove(null)}>取消</button>
        <button type="button" class="btn btn-danger" disabled={busy || !session} onClick={() => {
          setRemove(null);
          if (session) void perform(() => session.setEnabled(remove.id, false, true), '插件已卸载。');
        }}>确认卸载</button>
      </div>
    </Dialog>}
  </div>;
}
