export type Topology = 'LAN_HTTP' | 'PUBLIC_CADDY_HTTPS' | 'EXTERNAL_REVERSE_PROXY';
export interface DeploymentInput {
  topology: Topology;
  domain: string;
  lanHost: string;
  port: number;
  externalHttpsPort?: number;
  projectName: string;
  timezone: string;
  mavenMirrorUrl: string;
}

export type DeploymentDraft = Omit<DeploymentInput, 'port' | 'externalHttpsPort'> & {
  port: string;
  externalHttpsPort: string;
};

export interface DeploymentRender {
  canonicalOrigin: string;
  connectUri: string;
  envSnippet: string;
  caddyfileSnippet: string | null;
  nginxSseSnippet: string | null;
  posixCommand: string;
  powershellCommand: string;
}

export interface RelocationProof {
  proof: string;
  payload: {
    protocolVersion: number;
    instanceId: string;
    canonicalOrigin: string;
    nonce: string;
    issuedAt: string;
    expiresAt: string;
  };
}

const forbidden = /[\p{Cc}\p{Cf}\u2028\u2029]/u;
const label = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/;
const blockedSuffix = new Set(['local', 'lan', 'localhost', 'internal', 'invalid', 'test']);
const blockedHost = new Set(['localhost', 'ip6-localhost', 'broadcasthost', 'backend', 'mysql', 'redis', 'caddy']);
const blockedPort = new Set([2049, 2375, 2376, 3306, 33060, 4045, 5060, 5061, 5432,
  6379, 6566, 6697, 9000, 10080]);

export class DeploymentValidationError extends Error {
  readonly code = 1002;
}

function invalid(field: string): never {
  throw new DeploymentValidationError(`${field}不符合部署要求`);
}

function publicDomain(raw: string): string {
  // Java's STD3 IDNA uses nameprep before the ASCII label checks.
  if (!/^[\p{L}\p{M}\p{N}0-9.\u3002\uff0e\uff61-]+$/u.test(raw)) invalid('公网域名');
  let domain: string;
  try {
    const mapped = raw.normalize('NFKC').toLowerCase().replace(/ß/g, 'ss').replace(/ς/g, 'σ');
    domain = new URL(`https://${mapped}`).hostname;
  } catch {
    return invalid('公网域名');
  }
  const labels = domain.split('.');
  const suffix = labels.at(-1) ?? '';
  if (domain.length < 4 || domain.length > 253 || labels.length < 2 ||
      labels.some((part) => !label.test(part)) || !/^[a-z]{2,63}$/.test(suffix) ||
      blockedSuffix.has(suffix)) invalid('公网域名');
  return domain;
}

function internalHost(raw: string): string {
  if (raw.includes(':')) {
    const address = raw.startsWith('[') && raw.endsWith(']') ? raw.slice(1, -1) : raw;
    if (!/^[0-9a-f:]{4,39}$/.test(address)) invalid('局域网 IPv6');
    let host: string;
    try {
      host = new URL(`http://[${address}]`).hostname;
    } catch {
      return invalid('局域网 IPv6');
    }
    if (!/^\[f[cd][0-9a-f]{2}:/.test(host)) invalid('局域网 IPv6');
    return host;
  }
  if (/^[\d.]+$/.test(raw)) {
    const parts = raw.split('.');
    if (parts.length !== 4 || parts.some((part) => !/^(?:0|[1-9][0-9]{0,2})$/.test(part))) invalid('局域网 IPv4');
    const [a, b, c, d] = parts.map(Number);
    const isPrivate = a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
    if (!isPrivate || b > 255 || c > 255 || d < 1 || d > 254) invalid('局域网 IPv4');
    return raw;
  }
  const name = raw.replace(/\.(local|lan)$/, '');
  if (raw.length < 2 || raw.length > 63 || !label.test(name) || blockedHost.has(raw) ||
      /^0x[0-9a-f]+$/.test(raw)) invalid('局域网主机名');
  return raw;
}

function safePort(raw: string, https = false): number {
  if (https && raw === '443') return 443;
  if (!/^[1-9][0-9]{3,4}$/.test(raw)) invalid('端口');
  const value = Number(raw);
  if (value < 1024 || value > 65535 || blockedPort.has(value) ||
      (value >= 6000 && value <= 6063) || (value >= 6665 && value <= 6669)) invalid('端口');
  return value;
}

function validateMirror(raw: string) {
  if (!raw) return;
  const uri = /^https:\/\/([a-z0-9.-]{4,120})(?::([0-9]+))?(\/[A-Za-z0-9._/-]{1,140})$/.exec(raw);
  if (raw.length > 240 || !uri || publicDomain(uri[1]) !== uri[1] ||
      uri[3].slice(1).split('/').some((part) => part === '' || part === '.' || part === '..')) invalid('Maven 镜像');
  if (uri[2]) safePort(uri[2], true);
}

function validTimezone(timezone: string) {
  if (['UTC', 'GMT', 'Etc/UTC'].includes(timezone)) return true;
  if (!/^[A-Z][A-Za-z0-9_+-]{1,31}\/[A-Z][A-Za-z0-9_+-]{1,31}(?:\/[A-Z][A-Za-z0-9_+-]{1,31})?$/.test(timezone)) {
    return false;
  }
  const registry = Intl as typeof Intl & { supportedValuesOf?: (key: 'timeZone') => string[] };
  return registry.supportedValuesOf?.('timeZone').includes(timezone) ?? false;
}

export function validateDeployment(draft: DeploymentDraft): { input: DeploymentInput; targetOrigin: string } {
  if (Object.values(draft).some((value) => typeof value !== 'string' || forbidden.test(value))) invalid('输入');
  const { topology, mavenMirrorUrl } = draft;
  if (topology !== 'LAN_HTTP' && topology !== 'PUBLIC_CADDY_HTTPS' && topology !== 'EXTERNAL_REVERSE_PROXY') invalid('拓扑');
  const lan = topology === 'LAN_HTTP';
  if ((lan && draft.domain !== '') || (!lan && draft.lanHost !== '')) invalid('主机');
  const domain = lan ? '' : publicDomain(draft.domain);
  const lanHost = lan ? internalHost(draft.lanHost) : '';
  const port = safePort(draft.port || '8080');
  const external = topology === 'EXTERNAL_REVERSE_PROXY';
  if (!external && draft.externalHttpsPort !== '') invalid('外部 HTTPS 端口');
  const externalHttpsPort = external ? safePort(draft.externalHttpsPort || '443', true) : undefined;
  const projectName = draft.projectName || 'oriva';
  const timezone = draft.timezone || 'UTC';
  if (!/^[a-z0-9][a-z0-9_-]{0,39}$/.test(projectName)) invalid('项目名称');
  if (!validTimezone(timezone)) invalid('时区');
  validateMirror(mavenMirrorUrl);
  const targetOrigin = lan ? `http://${lanHost}:${port}`
    : `https://${domain}${externalHttpsPort && externalHttpsPort !== 443 ? `:${externalHttpsPort}` : ''}`;
  return { input: { topology, domain, lanHost, port, externalHttpsPort, projectName, timezone, mavenMirrorUrl }, targetOrigin };
}

export interface DeploymentHealth {
  status: 'UP';
  initialized: boolean;
  instanceLabel?: string | null;
}

export async function probeDeploymentHealth(targetOrigin: string): Promise<DeploymentHealth | null> {
  if (targetOrigin !== window.location.origin) return null;
  const response = await fetch('/api/v1/health', {
    method: 'GET', credentials: 'omit', cache: 'no-store', redirect: 'error', signal: AbortSignal.timeout(5000),
  });
  if (!response.ok || !response.body) {
    void response.body?.cancel().catch(() => {});
    throw new Error('实例健康检查未通过');
  }
  const reader = response.body.getReader();
  const bytes = new Uint8Array(16_384);
  let used = 0;
  try {
    while (true) {
      const chunk = await reader.read();
      if (chunk.done) break;
      if (chunk.value.length > bytes.length - used) throw new Error('健康检查响应超出 16 KiB');
      bytes.set(chunk.value, used);
      used += chunk.value.length;
    }
  } finally {
    void reader.cancel().catch(() => {});
    reader.releaseLock();
  }
  const health = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes.subarray(0, used))) as DeploymentHealth;
  if (health?.status !== 'UP' || typeof health.initialized !== 'boolean') throw new Error('实例健康检查未通过');
  return health;
}
