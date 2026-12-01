import { useEffect, useRef, useState } from 'preact/hooks';
import type { ApiClient } from '../api/client';
import { ApiError, StaleSessionError } from '../api/client';
import type { PluginCatalogDocument, PluginCatalogEntry } from '../types';
import {
  MAX_CATALOG_BYTES,
  SAMPLE_FORM_B_CATALOG,
  validateFormBCatalog,
  type CatalogValidationResult,
} from '../utils/catalog';
import { Dialog } from '../components/Dialog';
import { NavIcon } from '../components/Icons';
import { copyToClipboard } from '../utils/clipboard';
import { safeHttpUrl, utf8ByteLength } from '../utils/security';

const SOURCES = ['official', 'third-party'] as const;
type Source = typeof SOURCES[number];
type SourceTab = 'all' | Source;
const SOURCE_LABELS = { all: '全部', official: '本空间官方', 'third-party': '社区精选' };
const CATEGORIES = {
  all: { label: '全部用途', icon: 'plugins' },
  focus: { label: '专注辅助', icon: 'today' },
  rhythm: { label: '日程与节律', icon: 'rhythm' },
  tools: { label: '扩展工具', icon: 'plans' },
} as const;
type Category = keyof typeof CATEGORIES;
const CAPABILITIES = new Map([
  ['QUERY_TODAY', '读取今日安排'],
  ['FEEDBACK', '显示提示反馈'],
  ['OVERLAY', '在其他应用上方显示内容'],
  ['ACCESSIBILITY', '使用系统无障碍功能'],
  ['HOME', '返回手机主屏幕'],
  ['HAPTIC', '触发振动反馈'],
]);
const IMPORT_GUIDE = '手机知序「设置 › 插件 › 自定义第三方来源 › 添加来源」。填写目录地址和来源标识，并通过独立可信渠道核对证书指纹。';

function capabilityLabel(capability: string) {
  return CAPABILITIES.get(capability) ?? '其他权限，请在手机上查看';
}

function pluginCategory(plugin: PluginCatalogEntry): Exclude<Category, 'all'> {
  if (plugin.requiredCapabilities.some((capability) =>
    ['FEEDBACK', 'OVERLAY', 'ACCESSIBILITY', 'HOME'].includes(capability))) return 'focus';
  if (plugin.requiredCapabilities.includes('QUERY_TODAY')) return 'rhythm';
  return 'tools';
}

export interface PluginsPageProps {
  api: ApiClient;
  onNotify: (text: string, tone?: 'ok' | 'warn' | 'error') => void;
}

export function PluginsPage({ api, onNotify }: PluginsPageProps) {
  const [sourceTab, setSourceTab] = useState<SourceTab>('all');
  const [catalogs, setCatalogs] = useState<Partial<Record<Source, PluginCatalogDocument>>>({});
  const [errors, setErrors] = useState<Partial<Record<Source, string>>>({});
  const [pending, setPending] = useState<Source[]>([...SOURCES]);
  const [query, setQuery] = useState('');
  const [category, setCategory] = useState<Category>('all');
  const [detail, setDetail] = useState<{ plugin: PluginCatalogEntry; catalog: PluginCatalogDocument; local: boolean } | null>(null);
  const [detailCopyStatus, setDetailCopyStatus] = useState('');
  const [formBInput, setFormBInput] = useState('');
  const [formBSizeWarning, setFormBSizeWarning] = useState<string | null>(null);
  const [formBResult, setFormBResult] = useState<CatalogValidationResult | null>(null);
  const [localCopyStatus, setLocalCopyStatus] = useState('');
  const localReadSeqRef = useRef(0);
  const detailCopySeqRef = useRef(0);

  // R2: drop responses synchronously when the view changes or the session ends.
  const catalogReqSeq = useRef(0);
  const activeSourceRef = useRef<SourceTab>('all');

  function loadTab(tab: SourceTab) {
    const reqId = ++catalogReqSeq.current;
    const generation = api.getSessionGeneration();
    const sources = tab === 'all' ? [...SOURCES] : [tab];
    const isCurrent = () => api.isGenerationCurrent(generation) &&
      reqId === catalogReqSeq.current && activeSourceRef.current === tab;
    setCatalogs({});
    setErrors({});
    setPending(sources);
    for (const source of sources) {
      void (async () => {
        try {
          const catalog = await api.getPluginCatalog(source);
          if (isCurrent()) setCatalogs((current) => ({ ...current, [source]: catalog }));
        } catch (err) {
          if (!(err instanceof StaleSessionError) && isCurrent()) {
            setErrors((current) => ({
              ...current, [source]: err instanceof ApiError ? err.message : '请稍后重试',
            }));
          }
        } finally {
          if (isCurrent()) setPending((current) => current.filter((item) => item !== source));
        }
      })();
    }
  }

  function switchSourceTab(tab: SourceTab) {
    if (tab === activeSourceRef.current) return;
    activeSourceRef.current = tab;
    setSourceTab(tab);
    loadTab(tab);
  }

  useEffect(() => {
    loadTab('all');
    return () => {
      catalogReqSeq.current += 1;
      localReadSeqRef.current += 1;
      detailCopySeqRef.current += 1;
    };
  }, []);

  async function copyLocalFingerprint(value: string) {
    const seq = localReadSeqRef.current;
    const copied = await copyToClipboard(value);
    if (seq !== localReadSeqRef.current) return;
    setLocalCopyStatus(copied
      ? '已复制目录声明的指纹，请通过独立渠道核对' : '复制失败，请选中文字手动复制');
  }

  async function copyDetail(value: string, label: string) {
    const seq = ++detailCopySeqRef.current;
    const copied = await copyToClipboard(value);
    if (seq !== detailCopySeqRef.current) return;
    setDetailCopyStatus(copied ? '已复制' + label : '复制失败，请选中文字手动复制');
  }

  function closeDetail() {
    detailCopySeqRef.current += 1;
    setDetailCopyStatus('');
    setDetail(null);
  }

  function invalidateLocalPreview() {
    const seq = ++localReadSeqRef.current;
    setFormBResult(null);
    setLocalCopyStatus('');
    if (detail?.local) closeDetail();
    return seq;
  }

  function handleDraftChange(raw: string) {
    invalidateLocalPreview();
    const bytes = utf8ByteLength(raw);
    if (bytes > MAX_CATALOG_BYTES) {
      setFormBSizeWarning(
        `输入文本超过 ${MAX_CATALOG_BYTES / (1024 * 1024)} MiB 安全上限，已阻止自动解析，请精简后再校验。`,
      );
      setFormBInput(raw.slice(0, 65536));
      return;
    }
    setFormBSizeWarning(null);
    setFormBInput(raw);
  }

  function runFormBValidation(rawOverride?: string) {
    invalidateLocalPreview();
    const text = rawOverride ?? formBInput;
    if (rawOverride !== undefined) {
      setFormBInput(rawOverride);
      setFormBSizeWarning(null);
    }
    if (text.trim()) setFormBResult(validateFormBCatalog(text));
  }

  function handleLocalFileChange(evt: Event) {
    const input = evt.currentTarget as HTMLInputElement;
    const file = input.files?.[0];
    if (!file) return;
    const seq = invalidateLocalPreview();
    setFormBInput('');
    setFormBSizeWarning(null);
    if (file.size > MAX_CATALOG_BYTES) {
      onNotify('catalog.json 文件超过 2 MiB 上限，已拒绝解析', 'error');
      return;
    }
    const reader = new FileReader();
    reader.onload = () => {
      if (seq !== localReadSeqRef.current) return;
      const text = typeof reader.result === 'string' ? reader.result : '';
      runFormBValidation(text);
    };
    reader.onerror = () => {
      if (seq !== localReadSeqRef.current) return;
      onNotify('读取本地 catalog.json 失败', 'error');
    };
    reader.readAsText(file, 'utf-8');
  }

  function renderPluginCard(plugin: PluginCatalogEntry, catalog: PluginCatalogDocument, sourceLabel: string, local = false) {
    const category = CATEGORIES[pluginCategory(plugin)];
    const capabilities = [...new Set(plugin.requiredCapabilities.map(capabilityLabel))];
    return (
      <article key={catalog.sourceId + ':' + plugin.id} class="paper-card store-card stack-md">
        <div class="store-card-head">
          <span class={'store-icon store-icon-' + category.icon} aria-hidden="true">
            <NavIcon name={category.icon} />
          </span>
          <div class="store-card-name">
            <h3 class="ledger-title">{plugin.name}</h3>
            <p class="muted">{sourceLabel} · {plugin.version}{plugin.author ? ' · ' + plugin.author : ''}</p>
          </div>
        </div>
        <p class="store-description">{plugin.description || '暂无简介'}</p>
        <div class="row-wrap" aria-label="所需权限">
          {capabilities.length
            ? capabilities.map((cap) => <span key={cap} class="tag tag-jade">{cap}</span>)
            : <span class="tag">无需额外权限</span>}
        </div>
        <div class="store-actions">
          <button type="button" class="btn btn-sm btn-primary" onClick={() => {
            detailCopySeqRef.current += 1;
            setDetailCopyStatus('');
            setDetail({ plugin, catalog, local });
          }}>
            查看安全校验与详情
          </button>
        </div>
      </article>
    );
  }

  const needle = query.trim().toLowerCase();
  const visibleSources = sourceTab === 'all' ? SOURCES : [sourceTab];
  const cards = visibleSources.flatMap((source) => {
    const catalog = catalogs[source];
    if (!catalog) return [];
    return catalog.plugins.filter((plugin) =>
      (category === 'all' || pluginCategory(plugin) === category) &&
      [plugin.name, plugin.description, plugin.author, ...plugin.requiredCapabilities.map(capabilityLabel)]
        .some((value) => value?.toLowerCase().includes(needle)),
    ).map((plugin) => renderPluginCard(plugin, catalog, SOURCE_LABELS[source]));
  });

  return (
    <div class="stack-lg">
      <header class="page-header">
        <div>
          <h1 class="page-title">插件商店</h1>
          <p class="page-subtitle">发现适合你的扩展。在手机知序「设置 › 插件」中安装。</p>
        </div>
      </header>

      <section class="stack-md" aria-label="浏览插件">
        <div class="store-toolbar">
          <div class="segmented" role="group" aria-label="插件来源">
            {(['all', ...SOURCES] as const).map((tab) => (
              <button key={tab} type="button" aria-pressed={sourceTab === tab}
                class={'segmented-btn' + (sourceTab === tab ? ' is-active' : '')}
                onClick={() => switchSourceTab(tab)}>
                {SOURCE_LABELS[tab]}
              </button>
            ))}
          </div>
          <input class="input store-search" type="search" aria-label="搜索插件"
            placeholder="搜索名称、作者或权限" value={query} onInput={(event) => setQuery(event.currentTarget.value)} />
        </div>
        <div class="row-wrap" role="group" aria-label="按用途筛选">
          {Object.entries(CATEGORIES).map(([id, meta]) => (
            <button key={id} type="button" class={'btn btn-sm store-category' + (category === id ? ' is-active' : '')}
              aria-pressed={category === id} onClick={() => setCategory(id as Category)}>
              <NavIcon name={meta.icon} />{meta.label}
            </button>
          ))}
        </div>

        {visibleSources.map((source) => errors[source] && (
          <div key={source} class="notice notice-crimson" role="alert">
            <span>{SOURCE_LABELS[source]}加载失败。{errors[source]}</span>
            <button type="button" class="btn btn-sm" onClick={() => loadTab(sourceTab)}>重试</button>
          </div>
        ))}
        {cards.length > 0 && <div class="store-grid">{cards}</div>}
        {pending.length > 0 ? <p class="muted" role="status">正在加载插件…</p>
          : cards.length === 0 && !visibleSources.every((source) => errors[source]) && (
            <p class="paper-card empty-state">{query.trim() || category !== 'all'
              ? '没有匹配的插件。试试其他关键词或分类。' : '这里暂时没有收录插件。'}</p>
          )}
      </section>

      <details class="paper-card store-advanced">
        <summary>高级：手工导入/预检扩展目录</summary>
        <div class="stack-md">
          <p class="muted">
            粘贴或选择本地插件目录（catalog.json，最多 2 MiB / 256 项）。预检只检查格式，不会下载安装或验证签名。
          </p>
          <div class="row-wrap">
            <button type="button" class="btn btn-sm"
              onClick={() => runFormBValidation(SAMPLE_FORM_B_CATALOG)}>载入示例</button>
            <label class="field">
              <span class="field-label">选择本地目录</span>
              <input class="input" type="file" accept=".json,application/json" onChange={handleLocalFileChange} />
            </label>
            <button type="button" class="btn btn-sm btn-primary"
              disabled={!formBInput.trim() || Boolean(formBSizeWarning)}
              onClick={() => runFormBValidation()}>校验并预览</button>
          </div>
          <textarea
            class="textarea mono"
            aria-label="开源插件清单 catalog.json 输入"
            placeholder='粘贴开源插件清单 catalog.json 原文后点击「校验并预览」…'
            value={formBInput}
            onInput={(evt) => handleDraftChange((evt.currentTarget as HTMLTextAreaElement).value)}
          />

          {formBSizeWarning && (
            <div class="notice notice-crimson" role="alert">
              <span>{formBSizeWarning}</span>
            </div>
          )}

          {formBResult && (
            <div class="stack-md">
              <div
                class={`notice ${
                  formBResult.trustState === 'invalid' ? 'notice-crimson' : 'notice-brass'
                }`}
              >
                <div class="stack-sm">
                  <strong>
                    {formBResult.trustState === 'invalid'
                      ? `格式预检未通过：发现 ${formBResult.errors.length + formBResult.omittedErrorCount} 项问题`
                      : formBResult.trustState === 'unanchored'
                        ? '格式预检完成（缺少信任锚指纹）：不可作为可信源背书'
                        : '本地格式预检通过（仅校验 JSON 结构与边界，未验签插件包字节）'}
                  </strong>
                  {formBResult.trustState !== 'invalid' && (
                    <span class="muted">
                      浏览器未下载插件包也未验证 JAR/包体签名；下方展示的指纹来自所粘贴的目录文本自身，导入 Android 端前请务必通过独立可信渠道核对。
                    </span>
                  )}
                  {formBResult.errors.length > 0 && (
                    <ul>
                      {formBResult.errors.map((err) => (
                        <li key={err}>{err}</li>
                      ))}
                      {formBResult.omittedErrorCount > 0 && (
                        <li>……其余 {formBResult.omittedErrorCount} 项错误已省略</li>
                      )}
                    </ul>
                  )}
                  {formBResult.warnings.length > 0 && (
                    <ul>
                      {formBResult.warnings.map((w) => (
                        <li key={w}>{w}</li>
                      ))}
                    </ul>
                  )}
                </div>
              </div>

              {formBResult.valid && formBResult.catalog && (
                <div class="stack-md">
                  <div class="paper-card-sunk stack-sm">
                    <div class="row-between">
                      <strong>
                        {formBResult.catalog.sourceName || formBResult.catalog.sourceId}
                      </strong>
                      <span class="tag tag-brass">{formBResult.catalog.sourceType}</span>
                    </div>
                    {formBResult.catalog.sourceDescription && (
                      <p class="muted">{formBResult.catalog.sourceDescription}</p>
                    )}
                    <p class="muted">{IMPORT_GUIDE}</p>
                    {(formBResult.catalog.trustedFingerprints ?? []).length > 0 ? (
                      <div class="stack-sm">
                        {(formBResult.catalog.trustedFingerprints ?? []).map((fp) => (
                          <div key={fp} class="row-between code-box">
                            <span>{fp}</span>
                            <button
                              type="button"
                              class="btn btn-sm"
                              onClick={() => void copyLocalFingerprint(fp)}
                            >
                              复制指纹（须独立渠道核对）
                            </button>
                          </div>
                        ))}
                        <p class="muted" role="status">{localCopyStatus}</p>
                      </div>
                    ) : (
                      <p class="muted">
                        当前目录未声明 trustedFingerprints，无法提供证书指纹复制。
                      </p>
                    )}
                  </div>

                  {formBResult.catalog.plugins.length > 0 && (
                    <div class="store-grid">
                      {formBResult.catalog.plugins.map((plugin) => renderPluginCard(plugin, formBResult.catalog!, '本地预览', true))}
                    </div>
                  )}
                </div>
              )}
            </div>
          )}
        </div>
      </details>
      {detail && (
        <Dialog title={detail.plugin.name + ' · 安全校验与详情'} titleId="plugin-detail-title" onClose={closeDetail}>
          <p>{detail.plugin.description}</p>
          <p class="notice notice-brass">网页仅预览目录，未下载也未对插件包字节验签。请在手机知序「设置 › 插件」中安装并校验签名。</p>
          {detail.catalog.sourceType.toUpperCase() !== 'OFFICIAL' && <p class="muted">{IMPORT_GUIDE}</p>}
          <dl class="detail-list">
            <dt>入口</dt><dd>{detail.plugin.entryPoint}</dd>
            {(detail.plugin.downloadUrl || detail.plugin.artifact) && <>
              <dt>产物路径</dt><dd>{detail.plugin.downloadUrl || detail.plugin.artifact}</dd>
            </>}
            {detail.plugin.license && <><dt>许可证</dt><dd>{detail.plugin.license}</dd></>}
            {detail.plugin.sha256 && <>
              <dt>SHA-256 摘要</dt>
              <dd class="stack-sm">
                <code class="mono">{detail.plugin.sha256}</code>
                <button type="button" class="btn btn-sm" onClick={() =>
                  void copyDetail(detail.plugin.sha256!, '产物摘要，请通过独立渠道核对')
                }>复制摘要</button>
              </dd>
            </>}
            {(detail.catalog.trustedFingerprints ?? []).map((fingerprint) => (
              <div key={fingerprint}>
                <dt>目录声明的证书指纹（须独立核对）</dt>
                <dd class="stack-sm">
                  <code class="mono">{fingerprint}</code>
                  <button type="button" class="btn btn-sm" onClick={() =>
                    void copyDetail(fingerprint, '目录声明的指纹，请通过独立渠道核对')
                  }>复制指纹</button>
                </dd>
              </div>
            ))}
          </dl>
          <p class="muted">项目未背书外部来源。请先核对指纹再在手机端安装，插件与知序在同一进程运行。</p>
          <div class="row-wrap">
            {([
              ['项目主页', safeHttpUrl(detail.plugin.homepage)],
              ['源码仓库', safeHttpUrl(detail.plugin.repository)],
            ] as const).map(([label, href]) => href && (
              <a key={label} href={href} target="_blank" rel="noopener noreferrer" class="btn btn-sm">{label}</a>
            ))}
            <button type="button" class="btn btn-sm" onClick={closeDetail}>关闭</button>
          </div>
          <p class="dialog-status" role="status">{detailCopyStatus}</p>
        </Dialog>
      )}
    </div>
  );
}
