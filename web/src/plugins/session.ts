import { ApiError, StaleSessionError, type ApiClient } from '../api/client';
import type { PluginCatalogEntry, PluginRecord, PluginSyncPush, SyncPlanTypeView, UserPlugin } from '../types';
import { evaluateTodayPlans, mergePlanTypes, resolvePlanTypeMeta, todayIsoDate } from '../utils/format';
import { verifyPluginPackage, type PluginPackage } from './package';
import { runPlugin, type PluginEvent, type PluginSnapshot } from './sandbox';

export interface StoreEntry extends PluginCatalogEntry {
  sourceId: string;
  channel: 'official' | 'third-party';
}

export interface ActivePlugin extends PluginPackage {
  install: UserPlugin;
}

interface PluginState {
  catalog: StoreEntry[];
  installs: UserPlugin[];
  active: ActivePlugin[];
  unavailable: string[];
  loading: boolean;
  revision: number;
  error?: string;
}

export function jsonValue(text: string | null) {
  try { return text === null ? null : JSON.parse(text); } catch { return null; }
}

export function configFor(install: UserPlugin, planId?: number): Record<string, string> {
  const config = jsonValue(install.configJson);
  const fields = config?.plans?.[String(planId)] ?? config;
  return Object.fromEntries(Object.entries(fields ?? {}).filter((entry): entry is [string, string] => typeof entry[1] === 'string'));
}

export function storageSnapshot(records: PluginRecord[], pluginId: string): Record<string, unknown> {
  return Object.fromEntries(records
    .filter(record => record.pluginId === pluginId && !record.deleted)
    .map(record => [record.recordKey, record.payloadJson]));
}

function writeInstall(item: UserPlugin): NonNullable<PluginSyncPush['userPlugins']>[number] {
  const { pluginId, pluginVersion, sourceId, enabled, configJson, syncVersion, deleted } = item;
  return { pluginId, pluginVersion, sourceId, enabled, configJson, deleted, baseVersion: syncVersion || null };
}

export class PluginSession {
  state: PluginState = { catalog: [], installs: [], active: [], unavailable: [], loading: true, revision: 0 };
  private readonly generation: number;
  private readonly abort = new AbortController();
  private queue: Promise<unknown> = Promise.resolve();
  private records: PluginRecord[] = [];
  private installed: UserPlugin[] = [];
  private planTypes: SyncPlanTypeView[] = [];
  private bundles = new Map<string, { digest: string; bundle: PluginPackage }>();
  private extraOffers: StoreEntry[] = [];

  constructor(private readonly api: ApiClient, private readonly publish: (state: PluginState) => void) {
    this.generation = api.getSessionGeneration();
  }

  stop() {
    this.abort.abort();
  }

  private assertCurrent() {
    if (this.abort.signal.aborted || !this.api.isGenerationCurrent(this.generation)) throw new StaleSessionError();
  }

  private transact<T>(work: () => Promise<T>): Promise<T> {
    const result = this.queue.then(() => {
      this.assertCurrent();
      return work();
    });
    this.queue = result.catch(() => {});
    return result;
  }

  private update(fields: Partial<PluginState>) {
    this.assertCurrent();
    this.state = { ...this.state, ...fields };
    this.publish(this.state);
  }

  private async pull() {
    const data = await this.api.pullSyncMetadata();
    this.assertCurrent();
    this.installed = data.userPlugins ?? [];
    this.records = data.pluginRecords ?? [];
    this.planTypes = data.planTypes ?? [];
    this.update({ installs: this.installed.filter(item => !item.deleted) });
  }

  private async lookupCatalog() {
    const sources = ['official', 'third-party'] as const;
    const catalogs = await Promise.allSettled(sources.map(source => this.api.getPluginCatalog(source)));
    const published = catalogs.flatMap((item, index) => item.status === 'fulfilled'
      ? item.value.plugins.filter(entry => entry.downloadUrl?.endsWith('.pljs') && [2, 3].includes(entry.contractVersion))
        .map(entry => ({ ...entry, sourceId: item.value.sourceId, channel: sources[index] }))
      : this.state.catalog.filter(entry => entry.channel === sources[index]));
    this.update({ catalog: [...published, ...this.extraOffers.filter(entry => !published.some(other =>
      entry.id === other.id && entry.sourceId === other.sourceId && entry.version === other.version))] });
    return catalogs.some(item => item.status === 'rejected');
  }

  private async bundle(entry: StoreEntry) {
    const key = JSON.stringify([entry.sourceId, entry.id, entry.version]);
    const previous = this.bundles.get(key);
    if (previous && previous.digest.toLowerCase() === entry.sha256?.toLowerCase()) return previous.bundle;
    const data = await this.api.getPluginArtifact(entry.downloadUrl!);
    const bundle = await verifyPluginPackage(data, entry, entry.sourceId);
    this.assertCurrent();
    this.bundles.set(key, { digest: entry.sha256!, bundle });
    return bundle;
  }

  private async resolveCached(request: Parameters<ApiClient['cachePlugin']>[0], expectedVersion?: string) {
    const cached = await this.api.cachePlugin(request);
    if (!cached.cached || cached.pluginId !== request.pluginId || cached.sourceId !== request.sourceId ||
        (expectedVersion !== undefined && cached.version !== expectedVersion)) {
      throw new Error('插件包暂时不可用。');
    }
    const channel = cached.sourceId === 'official' ? 'official' : 'third-party';
    if (!cached.downloadUrl.startsWith('/api/v1/plugins/artifacts/' + channel + '/')) {
      throw new Error('插件下载地址无效。');
    }
    const bundle = await verifyPluginPackage(await this.api.getPluginArtifact(cached.downloadUrl),
      { id: cached.pluginId, version: cached.version, sha256: cached.sha256 }, cached.sourceId);
    this.assertCurrent();
    const key = JSON.stringify([cached.sourceId, cached.pluginId, cached.version]);
    this.bundles.set(key, { digest: cached.sha256, bundle });
    const entry: StoreEntry = {
      ...bundle.manifest, channel, downloadUrl: cached.downloadUrl, sha256: cached.sha256,
      name: bundle.manifest.name.slice(0, 200),
      description: typeof bundle.manifest.description === 'string' ? bundle.manifest.description.slice(0, 1000) : '',
      author: typeof bundle.manifest.author === 'string' ? bundle.manifest.author.slice(0, 200) : undefined,
    };
    this.extraOffers = [...this.extraOffers.filter(offer => offer.id !== entry.id || offer.sourceId !== entry.sourceId), entry];
    if (!this.state.catalog.some(offer => offer.id === entry.id && offer.sourceId === entry.sourceId && offer.version === entry.version)) {
      this.update({ catalog: [...this.state.catalog, entry] });
    }
    return { entry, bundle };
  }

  private async hydrate() {
    const enabled = this.installed.filter(item => item.enabled && !item.deleted);
    // Hide removed or replaced contributions before fetching packages.
    this.update({ active: this.state.active.filter(plugin => enabled.some(item =>
      item.pluginId === plugin.install.pluginId && item.pluginVersion === plugin.install.pluginVersion &&
      item.sourceId === plugin.install.sourceId)) });
    const results = await Promise.allSettled(enabled.map(async install => {
      const entry = this.state.catalog.find(item => item.id === install.pluginId &&
        item.version === install.pluginVersion && item.sourceId === install.sourceId);
      const bundle = entry ? await this.bundle(entry)
        : (await this.resolveCached({ sourceId: install.sourceId, pluginId: install.pluginId }, install.pluginVersion)).bundle;
      return { ...bundle, install };
    }));
    this.update({
      active: results.flatMap(result => result.status === 'fulfilled' ? [result.value] : []),
      unavailable: enabled.filter((_, index) => results[index].status === 'rejected').map(item => item.pluginId),
    });
  }

  refresh(loadCatalog = false) {
    return this.transact(async () => {
      try {
        let catalogFailed = false;
        if (loadCatalog || this.state.catalog.length === 0) catalogFailed = await this.lookupCatalog();
        const previousRecords = JSON.stringify(this.records.map(({ pluginId, recordKey, version }) => [pluginId, recordKey, version]));
        await this.pull();
        // A phone may have just installed a package absent from the previous directory.
        if (!loadCatalog && this.state.installs.some(install => install.enabled && !this.state.catalog.some(
          entry => entry.id === install.pluginId && entry.version === install.pluginVersion && entry.sourceId === install.sourceId,
        ))) catalogFailed = await this.lookupCatalog();
        await this.hydrate();
        const currentRecords = JSON.stringify(this.records.map(({ pluginId, recordKey, version }) => [pluginId, recordKey, version]));
        this.update({
          error: catalogFailed ? '部分插件目录暂时无法加载。' : undefined,
          revision: this.state.revision + Number(previousRecords !== currentRecords),
        });
      } catch (error) {
        if (!(error instanceof StaleSessionError)) this.update({ error: '暂时无法同步插件，请稍后重试。' });
      } finally {
        if (!this.abort.signal.aborted && this.api.isGenerationCurrent(this.generation)) this.update({ loading: false });
      }
    });
  }

  private async push(changes: PluginSyncPush, keys: string[]) {
    let results;
    try {
      ({ results } = await this.api.pushPlugins(changes));
    } catch (error) {
      if (error instanceof ApiError && error.isConflict) {
        await this.pull();
        await this.hydrate();
        throw new Error('其他设备已更新内容，请查看最新内容后重试。');
      }
      throw error;
    }
    this.assertCurrent();
    const byKey = new Map(results.map(result => [result.key, result]));
    const rejected = keys.filter(key => !byKey.get(key)?.ok);
    await this.pull();
    await this.hydrate();
    if (rejected.some(key => byKey.get(key)?.code === 1409)) {
      throw new Error('其他设备已更新内容，请查看最新内容后重试。');
    }
    if (rejected.length) throw new Error('部分插件更新未保存，请稍后重试。');
  }

  install(entry: StoreEntry) {
    return this.transact(async () => {
      const previous = this.installed.find(item => item.pluginId === entry.id);
      if (previous && previous.sourceId !== entry.sourceId) {
        throw new Error('当前账号已从其他来源使用过同名插件。');
      }
      const { entry: verified } = await this.resolveCached({ sourceId: entry.sourceId, pluginId: entry.id }, entry.version);
      if (verified.sha256?.toLowerCase() !== entry.sha256?.toLowerCase() ||
          verified.requiredCapabilities.some(capability => !entry.requiredCapabilities.includes(capability))) {
        throw new Error('插件已更新，请刷新商店后确认安装。');
      }
      const item = writeInstall({
        pluginId: entry.id, pluginVersion: entry.version, sourceId: entry.sourceId, enabled: true,
        deleted: false, configJson: previous?.sourceId === entry.sourceId ? previous.configJson : null,
        syncVersion: previous?.syncVersion ?? 0,
      });
      await this.push({ userPlugins: [item] }, ['userPlugin:' + item.pluginId]);
    });
  }

  setEnabled(pluginId: string, enabled: boolean, deleted = false) {
    return this.transact(async () => {
      const item = this.installed.find(value => value.pluginId === pluginId && !value.deleted);
      if (!item) return;
      if (enabled) {
        const entry = this.state.catalog.find(value => value.id === pluginId &&
          value.version === item.pluginVersion && value.sourceId === item.sourceId);
        if (entry) await this.bundle(entry);
        else await this.resolveCached({ sourceId: item.sourceId, pluginId: item.pluginId }, item.pluginVersion);
      }
      await this.push({ userPlugins: [writeInstall({ ...item, enabled, deleted })] }, ['userPlugin:' + pluginId]);
      if (deleted) this.bundles.delete(JSON.stringify([item.sourceId, pluginId, item.pluginVersion]));
    });
  }

  cache(request: Parameters<ApiClient['cachePlugin']>[0]) {
    return this.transact(async () => {
      await this.resolveCached(request);
      await this.pull();
      await this.hydrate();
    });
  }

  private async snapshot(plugin: ActivePlugin): Promise<PluginSnapshot> {
    const capabilities = plugin.manifest.requiredCapabilities;
    const snapshot: PluginSnapshot = {
      capabilities,
      records: capabilities.includes('STORAGE') ? storageSnapshot(this.records, plugin.manifest.id) : {},
    };
    const queryToday = capabilities.includes('QUERY_TODAY');
    const queryPlan = capabilities.includes('QUERY_PLAN');
    const periods = ['day', 'week', 'month'] as const;
    const [plans, today, schedules, reports] = await Promise.all([
      queryToday || queryPlan ? this.api.listPlans().catch(() => []) : [],
      queryToday ? this.api.getToday().catch(() => null) : null,
      queryToday ? this.api.listSchedules().catch(() => []) : [],
      capabilities.includes('QUERY_REPORT') ? Promise.all(periods.map(async period =>
        [period, await this.api.getPluginReport(period).catch(() => null)] as const)) : [],
    ]);
    this.assertCurrent();
    const now = new Date();
    const date = todayIsoDate(now);
    const evaluated = evaluateTodayPlans(plans, new Set(today?.executions.filter(item => item.status === 1).map(item => item.planId)), now, date);
    if (queryToday) snapshot.today = {
      today: date,
      arrangements: schedules.filter(item => item.status !== 0 && item.startDate <= date && item.endDate >= date)
        .map(item => item.title),
      plans: evaluated.map(({ plan, status, endMin, isCrossMidnight, isOvernightCarryover }) => ({
        id: plan.id, name: plan.name, enabled: plan.status === 1, inWindow: status === 'active',
        remainingMinutes: status === 'active' ? Math.max(0, endMin + (isCrossMidnight && !isOvernightCarryover ? 1440 : 0) -
          now.getHours() * 60 - now.getMinutes()) : 0,
      })),
      continuousDays: null,
      todayUnlocks: today?.unlockCount ?? null,
    };
    if (queryPlan) {
      const types = mergePlanTypes(this.planTypes);
      snapshot.plans = Object.fromEntries(plans.map(({ id, name, type, startTime, endTime, status, repeatRule, color, version }) =>
        [id, { id, name, type, startTime, endTime, status, version, typeName: resolvePlanTypeMeta(type, types).label,
          typeColor: color ?? this.planTypes.find(item => item.typeKey === type)?.color ?? null,
          repeatRule: repeatRule == null ? null : JSON.stringify(repeatRule) }]));
    }
    if (reports.length) snapshot.reports = Object.fromEntries(reports);
    return snapshot;
  }

  execute(pluginId: string, event: PluginEvent, formField = false) {
    return this.transact(async () => {
      const plugin = this.state.active.find(item => item.manifest.id === pluginId);
      if (!plugin) throw new Error('插件已停用。');
      const configuration = configFor(plugin.install, event.planId);
      if (formField && event.fieldId && event.value !== undefined) configuration[event.fieldId] = event.value;
      const result = await runPlugin(plugin.script, plugin.manifest.entryPoint, { ...event, configuration },
        await this.snapshot(plugin), this.abort.signal);
      this.assertCurrent();
      const response = jsonValue(result.result);
      if (!response || typeof response !== 'object' || Array.isArray(response)) throw new Error('插件返回了无效内容。');
      const changes: PluginSyncPush = {};
      const keys: string[] = [];
      if (result.changes.length && plugin.manifest.requiredCapabilities.includes('STORAGE')) {
        const records = this.records.filter(item => item.pluginId === pluginId);
        const byKey = new Map(records.map(record => [record.recordKey, record]));
        const live = new Set(records.filter(item => !item.deleted).map(item => item.recordKey));
        const mutations = new Map<string, NonNullable<PluginSyncPush['pluginRecords']>[number]>();
        if (result.changes.length > 400) throw new Error('插件更新过多。');
        for (const delta of result.changes) {
          const { key, deleted, json } = delta;
          if (typeof key !== 'string' || !key.trim() || key.length > 128 || /[\x00-\x1f\x7f-\x9f]/.test(key) ||
              (deleted !== true && (typeof json !== 'string' || new TextEncoder().encode(json).length > 16384))) {
            throw new Error('插件数据超出允许范围。');
          }
          if (!deleted) {
            JSON.parse(json!);
            live.add(key);
          } else live.delete(key);
          if (deleted && !byKey.has(key)) continue;
          mutations.set(key, { pluginId, recordKey: key, deleted: deleted === true,
            payloadJson: deleted ? '{}' : json!, baseVersion: byKey.get(key)?.version ?? null, clientId: crypto.randomUUID() });
        }
        if (live.size > 200) throw new Error('插件存储已满。');
        changes.pluginRecords = [...mutations.values()].sort((a, b) => Number(b.deleted) - Number(a.deleted));
        keys.push(...changes.pluginRecords.map(item => 'pluginRecord:' + pluginId + ':' + item.recordKey));
      }
      if (formField && event.fieldId && event.value !== undefined) {
        const config = jsonValue(plugin.install.configJson) ?? {};
        const configJson = JSON.stringify(event.planId === undefined ? { ...config, ...configuration }
          : { ...config, plans: { ...config.plans, [String(event.planId)]: configuration } });
        if (new TextEncoder().encode(configJson).length > 16384) throw new Error('插件配置已满。');
        changes.userPlugins = [writeInstall({ ...plugin.install, configJson })];
        keys.push('userPlugin:' + pluginId);
      }
      if (keys.length) {
        await this.push(changes, keys);
        if (event.kind !== 'load' && changes.pluginRecords?.length) this.update({ revision: this.state.revision + 1 });
      }
      const draft = event.kind !== 'load' ? result.draftPlan ?? response.draftPlan : undefined;
      return {
        contributions: response.contributions,
        feedback: typeof result.feedback === 'string' && plugin.manifest.requiredCapabilities.includes('FEEDBACK')
          ? result.feedback.slice(0, 128) : undefined,
        message: typeof response.message === 'string' ? response.message.slice(0, event.kind === 'assistant' ? 2000 : 500) : undefined,
        draftTitle: typeof draft?.title === 'string' ? draft.title.trim().slice(0, 100) : undefined,
      };
    });
  }
}
