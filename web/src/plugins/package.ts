export const MAX_PLUGIN_BYTES = 25 * 1024 * 1024;
const LIMITS = { 'plugin.json': 128 * 1024, 'index.js': 2 * 1024 * 1024 };
const utf8 = new TextDecoder('utf-8', { fatal: true });

export interface PluginManifest {
  id: string;
  name: string;
  version: string;
  sourceId: string;
  contractVersion: 2 | 3;
  entryPoint: string;
  requiredCapabilities: string[];
  contributions?: unknown[];
  description?: string;
  author?: string;
}

export interface PluginPackage {
  manifest: PluginManifest;
  script: string;
}

async function memberBytes(data: Uint8Array<ArrayBuffer>, method: number, size: number) {
  if (method === 0 && data.byteLength === size) return data;
  if (method !== 8) throw new Error('插件压缩格式不受支持');
  const reader = new Blob([data]).stream().pipeThrough(new DecompressionStream('deflate-raw')).getReader();
  const output = new Uint8Array(size);
  let offset = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      if (offset + value.length > size) throw new Error('插件解压超出限制');
      output.set(value, offset);
      offset += value.length;
    }
  } finally {
    await reader.cancel().catch(() => {});
  }
  if (offset !== size) throw new Error('插件压缩包长度不一致');
  return output;
}

async function readMembers(bytes: ArrayBuffer) {
  const zip = new DataView(bytes);
  const u16 = (offset: number) => zip.getUint16(offset, true);
  const u32 = (offset: number) => zip.getUint32(offset, true);
  const invalid = () => new Error('插件压缩包格式无效');
  let end = bytes.byteLength - 22;
  const first = Math.max(0, end - 65535);
  for (; end >= first; end--) {
    if (u32(end) === 0x06054b50 && end + 22 + u16(end + 20) === bytes.byteLength) break;
  }
  if (end < first || u16(end + 4) || u16(end + 6)) throw invalid();
  const count = u16(end + 10);
  const start = u32(end + 16);
  if (count !== u16(end + 8) || count > 1024 || start + u32(end + 12) !== end) throw invalid();
  let cursor = start;
  const members = new Map<string, string>();
  for (let index = 0; index < count; index++) {
    if (cursor + 46 > end || u32(cursor) !== 0x02014b50) throw invalid();
    const nameLength = u16(cursor + 28);
    const next = cursor + 46 + nameLength + u16(cursor + 30) + u16(cursor + 32);
    if (next > end) throw invalid();
    const name = utf8.decode(new Uint8Array(bytes, cursor + 46, nameLength));
    if (name === 'plugin.json' || name === 'index.js') {
      const flags = u16(cursor + 8);
      const method = u16(cursor + 10);
      const packed = u32(cursor + 20);
      const size = u32(cursor + 24);
      const local = u32(cursor + 42);
      if (members.has(name) || size > LIMITS[name] || u16(cursor + 34) || flags & 0x2041 ||
          local + 30 > start || u32(local) !== 0x04034b50 || u16(local + 6) !== flags ||
          u16(local + 8) !== method || u16(local + 26) !== nameLength) throw invalid();
      const dataStart = local + 30 + nameLength + u16(local + 28);
      if (dataStart + packed > start || utf8.decode(new Uint8Array(bytes, local + 30, nameLength)) !== name) throw invalid();
      members.set(name, utf8.decode(await memberBytes(new Uint8Array(bytes, dataStart, packed), method, size)));
    }
    cursor = next;
  }
  if (cursor !== end || !members.get('plugin.json') || !members.get('index.js')) throw invalid();
  return members;
}

export interface PackagePolicy {
  id: string;
  version: string;
  sourceId: string;
  sha256: string;
  contractVersion: 2 | 3;
  entryPoint: string;
  requiredCapabilities: string[];
}

export function validPackagePolicy(value: unknown): value is PackagePolicy {
  if (!value || typeof value !== 'object') return false;
  const entry = value as PackagePolicy;
  return [entry.id, entry.version, entry.sourceId].every(field => typeof field === 'string' && /^[\w.+-]{1,128}$/.test(field)) &&
    typeof entry.sha256 === 'string' && /^[a-f\d]{64}$/i.test(entry.sha256) &&
    (entry.contractVersion === 2 || entry.contractVersion === 3) &&
    typeof entry.entryPoint === 'string' && /^[A-Za-z_$][\w$]*$/.test(entry.entryPoint) &&
    Array.isArray(entry.requiredCapabilities) && entry.requiredCapabilities.length <= 32 &&
    Array.from(entry.requiredCapabilities).every(cap => typeof cap === 'string' && cap.trim() === cap && cap.length > 0);
}

export function assertPackagePolicy(manifest: PluginManifest, entry: PackagePolicy) {
  if (!validPackagePolicy(entry) || !manifest || manifest.id !== entry.id || manifest.version !== entry.version ||
      manifest.sourceId !== entry.sourceId || manifest.contractVersion !== entry.contractVersion ||
      manifest.entryPoint !== entry.entryPoint || typeof manifest.name !== 'string' ||
      !Array.isArray(manifest.requiredCapabilities) || manifest.requiredCapabilities.length > 32 ||
      manifest.requiredCapabilities.some(cap => typeof cap !== 'string' || !entry.requiredCapabilities.includes(cap)) ||
      (manifest.contributions !== undefined && !Array.isArray(manifest.contributions))) {
    throw new Error('插件内容或权限与授权目录不一致');
  }
}

export async function verifyPluginPackage(bytes: ArrayBuffer, entry: PackagePolicy): Promise<PluginPackage> {
  if (bytes.byteLength > MAX_PLUGIN_BYTES) throw new Error('插件包体积超出限制');
  if (!validPackagePolicy(entry)) {
    throw new Error('缺少有效的插件校验信息');
  }
  if (!crypto.subtle) throw new Error('请通过安全连接打开知序后安装插件');
  const digest = await crypto.subtle.digest('SHA-256', bytes);
  const actual = Array.from(new Uint8Array(digest), value => value.toString(16).padStart(2, '0')).join('');
  if (actual !== entry.sha256.toLowerCase()) throw new Error('插件包校验失败，请更新目录后重试');
  let members: Map<string, string>;
  let manifest: PluginManifest & { type: string; sourceType: string };
  try {
    members = await readMembers(bytes);
    manifest = JSON.parse(members.get('plugin.json')!);
  } catch {
    throw new Error('无法读取插件包，请更新目录后重试');
  }
  if (manifest?.type !== 'js' || manifest.sourceType !== (entry.sourceId === 'official' ? 'OFFICIAL' : 'THIRD_PARTY')) {
    throw new Error('插件内容与目录不一致');
  }
  assertPackagePolicy(manifest, entry);
  return { manifest, script: members.get('index.js')! };
}
