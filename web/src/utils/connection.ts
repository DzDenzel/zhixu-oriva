import { safeHttpUrl } from './security';

export const MAX_PHONE_ADDRESS_LENGTH = 2048;
const MAX_INSTANCE_LABEL_LENGTH = 80;
const DOTTED_IPV4 = /^\d+(?:\.\d+){3}$/;

// URL canonicalizes IPv6 and legacy IPv4 spellings. Classify a mapped IPv6
// literal by its embedded IPv4 address, as the phone's address parser does.
function classifyHost(host: string): string {
  const mapped = /^\[::ffff:([\da-f]{1,4}):([\da-f]{1,4})\]$/.exec(host);
  if (!mapped) return host;
  const high = parseInt(mapped[1], 16);
  const low = parseInt(mapped[2], 16);
  return [high >>> 8, high & 255, low >>> 8, low & 255].join('.');
}

export function isLoopback(host: string): boolean {
  if (!host || /[\s/?#@\\]/.test(host)) return false;
  const literal = host.includes(':') && !host.startsWith('[') ? `[${host}]` : host;
  try {
    const url = new URL(`http://${literal}`);
    const normalized = classifyHost(url.hostname.replace(/\.$/, ''));
    return normalized === 'localhost' || /^127(?:\.\d+){3}$/.test(normalized) || normalized === '[::1]';
  } catch {
    return false;
  }
}

function isPrivateHost(host: string): boolean {
  host = classifyHost(host);
  const [first, second] = host.split('.').map(Number);
  return DOTTED_IPV4.test(host)
    ? first === 10 || (first === 172 && second >= 16 && second <= 31) ||
      (first === 192 && second === 168) || (first === 169 && second === 254)
    : /^\[(?:f[cd][0-9a-f]{2}|fe[89ab][0-9a-f]):/i.test(host) ||
      /\.(?:local|lan)$/.test(host) ||
      /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(host);
}

export function phoneConnectionOrigin(value: string, defaultProtocol = 'http:'): string | null {
  if (value.length > MAX_PHONE_ADDRESS_LENGTH) return null;
  const trimmed = value.trim();
  if (!trimmed || /[?#]/.test(trimmed)) return null;
  const input = trimmed.includes('://') ? trimmed : `${defaultProtocol}//${trimmed}`;
  const safe = safeHttpUrl(input);
  if (!safe) return null;
  // Check the original path before URL normalizes dot segments.
  const authorityAndPath = input.slice(input.indexOf('://') + 3);
  const pathStart = authorityAndPath.indexOf('/');
  if (pathStart === 0 || (pathStart > 0 && !['/', '/api/v1', '/api/v1/'].includes(authorityAndPath.slice(pathStart)))) {
    return null;
  }
  const url = new URL(safe);
  if (url.port === '0' || isLoopback(url.hostname)) return null;
  // For a numeric host, require the decoded spelling to match URL's canonical
  // ASCII IPv4. This also catches spellings changed by IDNA or IPv4 parsing.
  if (/^[\d.]+$/.test(url.hostname)) {
    const authority = pathStart === -1 ? authorityAndPath : authorityAndPath.slice(0, pathStart);
    const originalHost = decodeURIComponent(authority.split(':', 1)[0]);
    if (!DOTTED_IPV4.test(url.hostname) || originalHost !== url.hostname) return null;
  }
  if (/\.(?:local|lan)\.$/.test(url.hostname)) return null;
  if (url.protocol === 'http:' && !isPrivateHost(url.hostname)) return null;
  return url.origin;
}

export function phoneInstanceLabel(name: string | null | undefined): string | null {
  if (name == null || name === '') return '我的知序';
  if (typeof name !== 'string' || name.length > MAX_INSTANCE_LABEL_LENGTH) return null;
  // Unicode mode treats a valid surrogate pair as one code point.
  if (/[\x00-\x1f\x7f-\x9f\uD800-\uDFFF]/u.test(name)) return null;
  return name.trim() || null;
}

export function phoneConnectionLink(origin: string, name: string | null | undefined): string | null {
  const label = phoneInstanceLabel(name);
  if (!label || origin.length > MAX_PHONE_ADDRESS_LENGTH) return null;
  return `oriva://connect?${new URLSearchParams({ url: origin, name: label })}`;
}
