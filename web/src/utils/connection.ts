import { safeHttpUrl } from './security';

export function isLoopback(host: string): boolean {
  const normalized = host.replace(/\.$/, '').toLowerCase();
  return normalized === 'localhost' || /^127(?:\.\d+){3}$/.test(normalized) || normalized === '[::1]';
}

function isPrivateHost(host: string): boolean {
  const [first, second] = host.split('.').map(Number);
  return /^\d+(?:\.\d+){3}$/.test(host)
    ? first === 10 || (first === 172 && second >= 16 && second <= 31) ||
      (first === 192 && second === 168) || (first === 169 && second === 254)
    : /^\[(?:f[cd][0-9a-f]{2}|fe[89ab][0-9a-f]):/i.test(host) ||
      /\.(?:local|lan)\.?$/i.test(host) || /^[a-z0-9][a-z0-9-]*$/i.test(host);
}

export function phoneConnectionOrigin(value: string, defaultProtocol = 'http:'): string | null {
  const trimmed = value.trim();
  if (!trimmed || /[?#]/.test(trimmed)) return null;
  const input = trimmed.includes('://') ? trimmed : `${defaultProtocol}//${trimmed}`;
  const safe = safeHttpUrl(input);
  if (!safe) return null;
  const url = new URL(safe);
  if (url.pathname !== '/' || isLoopback(url.hostname)) return null;
  if (url.protocol === 'http:' && !isPrivateHost(url.hostname)) return null;
  return url.origin;
}

export function phoneConnectionLink(origin: string, name: string | null | undefined): string {
  return `oriva://connect?${new URLSearchParams({ url: origin, name: name || '我的知序' })}`;
}
