import { useState } from 'preact/hooks';
import type { ApiClient } from '../api/client';
import { copyToClipboard } from '../utils/clipboard';
import { phoneConnectionLink } from '../utils/connection';
import {
  probeDeploymentHealth, validateDeployment,
  type DeploymentDraft, type DeploymentHealth, type DeploymentRender, type RelocationProof, type Topology,
} from '../utils/deployWizard';
import { encodeQr, qrPath } from '../utils/qr';
import { Dialog } from './Dialog';

const initial: DeploymentDraft = {
  topology: 'LAN_HTTP', domain: '', lanHost: '', port: '8080', externalHttpsPort: '',
  projectName: 'oriva', timezone: 'UTC', mavenMirrorUrl: '',
};

function VectorQr({ value, label }: { value: string; label: string }) {
  const matrix = encodeQr(value);
  if (!matrix) return <p class="muted">内容过长，请复制下方文本。</p>;
  const size = matrix.length + 8;
  return <svg class="connection-qr" viewBox={`0 0 ${size} ${size}`} role="img" aria-label={label} shape-rendering="crispEdges">
    <rect width={size} height={size} fill="white" />
    <path d={qrPath(matrix)} fill="black" />
  </svg>;
}

export function DeploymentWizard({ api, owner, onClose }: {
  api: ApiClient;
  owner: boolean;
  onClose: () => void;
}) {
  const [draft, setDraft] = useState(initial);
  const [migration, setMigration] = useState(false);
  const [result, setResult] = useState<DeploymentRender | null>(null);
  const [health, setHealth] = useState<DeploymentHealth | null>(null);
  const [proof, setProof] = useState<RelocationProof | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [copyStatus, setCopyStatus] = useState('');

  function update<K extends keyof DeploymentDraft>(field: K, value: DeploymentDraft[K]) {
    setDraft((previous) => ({ ...previous, [field]: value }));
    setResult(null);
    setHealth(null);
    setProof(null);
    setError('');
    setCopyStatus('');
  }

  function field(name: Exclude<keyof DeploymentDraft, 'topology'>, label: string, numeric = false) {
    return <label class="field">
      <span class="field-label">{label}</span>
      <input class="input" value={draft[name]} inputMode={numeric ? 'numeric' : 'text'}
        autoComplete="off" spellcheck={false} onInput={(event) => update(name, event.currentTarget.value)} />
    </label>;
  }

  async function run(task: () => Promise<void>) {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      await task();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '请求失败，请重试');
    } finally {
      setBusy(false);
    }
  }

  const lan = draft.topology === 'LAN_HTTP';
  const external = draft.topology === 'EXTERNAL_REVERSE_PROXY';
  const origin = result?.canonicalOrigin;
  const connect = origin && health?.initialized
    ? phoneConnectionLink(origin, health.instanceLabel)
    : result?.connectUri;

  return <Dialog title="部署与域名迁移" titleId="deployment-wizard-title" onClose={onClose}>
    {owner && <div class="row-wrap">
      <button class="btn btn-tab" type="button" disabled={busy} aria-pressed={!migration} onClick={() => {
        setMigration(false);
        update('topology', 'LAN_HTTP');
      }}>全新部署</button>
      <button class="btn btn-tab" type="button" disabled={busy} aria-pressed={migration} onClick={() => {
        setMigration(true);
        update('topology', 'PUBLIC_CADDY_HTTPS');
      }}>迁移域名或升级 HTTPS</button>
    </div>}
    <form class="stack-md" onSubmit={(event) => {
      event.preventDefault();
      void run(async () => {
        const { input, targetOrigin } = validateDeployment({
          ...draft, domain: lan ? '' : draft.domain, lanHost: lan ? draft.lanHost : '',
          externalHttpsPort: external ? draft.externalHttpsPort : '',
        });
        if (migration && !owner) throw new Error('只有实例所有者可以签发迁移证明');
        const rendered = await api.renderDeployment(input);
        if (rendered.canonicalOrigin !== targetOrigin) throw new Error('服务端配置与目标地址不一致');
        setResult(rendered);
        setHealth(null);
        setProof(null);
      });
    }}>
      <fieldset class="stack-sm wizard-fields" disabled={busy}>
        <label class="field">
          <span class="field-label">部署拓扑</span>
          <select class="input" value={draft.topology} onChange={(event) => update('topology', event.currentTarget.value as Topology)}>
            {!migration && <option value="LAN_HTTP">局域网 HTTP</option>}
            <option value="PUBLIC_CADDY_HTTPS">公网 Caddy HTTPS</option>
            <option value="EXTERNAL_REVERSE_PROXY">外部 HTTPS 反向代理</option>
          </select>
        </label>
        {lan ? field('lanHost', '局域网主机') : field('domain', '公网域名')}
        <div class={external ? 'wizard-grid' : 'stack-sm'}>
          {field('port', '后端监听端口', true)}
          {external && field('externalHttpsPort', '外部 HTTPS 端口', true)}
        </div>
        <div class="wizard-grid">
          {field('projectName', 'Compose 项目名称')}
          {field('timezone', '时区')}
        </div>
        {field('mavenMirrorUrl', 'Maven HTTPS 镜像（可选）')}
        <button type="submit" class="btn btn-primary">生成部署配置</button>
      </fieldset>
    </form>
    {error && <p role="alert" class="notice notice-crimson">{error}</p>}
    {result && origin && <section class="stack-md" aria-label="部署配置">
      <p class="mono">{origin}</p>
      {lan ? <p>允许受信任局域网设备访问 TCP {draft.port || '8080'}。</p>
        : <p>在公网入口开放 TCP 443（外部代理使用所选端口）。Caddy 还需 TCP 80 申请证书，可开放 UDP 443 启用 HTTP/3。</p>}
      {([
        ['公开 .env 配置', result.envSnippet], ['POSIX 启动命令', result.posixCommand],
        ['PowerShell 启动命令', result.powershellCommand], ['Caddy 配置', result.caddyfileSnippet],
        ['Nginx SSE 配置', result.nginxSseSnippet],
      ] as const).map(([label, content]) => content && (
        <details key={label} class="stack-sm">
          <summary>{label}</summary>
          <pre class="command-snippet">{content}</pre>
          <button class="btn btn-sm" type="button" onClick={async () => {
            setCopyStatus(await copyToClipboard(content) ? `已复制${label}` : '请选中文本手动复制');
          }}>复制{label}</button>
        </details>
      ))}
      {origin === window.location.origin &&
        <button class="btn" type="button" disabled={busy} onClick={() => void run(async () => {
          setHealth(await probeDeploymentHealth(origin));
        })}>检查实例状态</button>}
      {health && <p role="status">{health.initialized ? '实例已初始化，可以扫码接入。' : '实例已就绪，请先初始化所有者账号。'}</p>}
      <div class="row-wrap">
        <a class="btn" href={`${origin}/setup`} target="_blank" rel="noopener noreferrer">打开实例初始化页</a>
        {(migration || health?.initialized) &&
          <a class="btn" href={`${origin}/login`} target="_blank" rel="noopener noreferrer">打开目标实例登录页</a>}
      </div>
      {!migration && connect && (origin !== window.location.origin || health?.initialized) &&
        <VectorQr value={connect} label="手机接入二维码" />}
      {migration && owner && <button class="btn btn-primary" type="button" disabled={busy} onClick={() => void run(async () => {
        const issued = await api.issueRelocationProof(origin);
        if (issued.payload.canonicalOrigin !== origin) throw new Error('迁移证明与目标地址不一致');
        setProof(issued);
      })}>签发迁移证明</button>}
      {proof && <div class="stack-sm">
        <p>在手机知序中扫码迁移。证明到期时间 {new Date(proof.payload.expiresAt).toLocaleString()}。</p>
        <VectorQr value={JSON.stringify(proof)} label="域名迁移证明二维码" />
        <details class="stack-sm">
          <summary>查看迁移证明原始数据</summary>
          <pre class="command-snippet">{JSON.stringify(proof, null, 2)}</pre>
        </details>
        <div class="row-wrap">
          <button class="btn btn-sm" type="button" onClick={async () => {
            setCopyStatus(await copyToClipboard(JSON.stringify(proof)) ? '已复制迁移证明' : '请选中证明手动复制');
          }}>复制迁移证明</button>
        </div>
      </div>}
    </section>}
    {copyStatus ? <p role="status">{copyStatus}</p> : null}
  </Dialog>;
}
