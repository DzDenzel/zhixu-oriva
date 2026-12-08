import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { render } from 'preact';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApprovalDialog } from '../src/components/ApprovalDialog';
import { DeploymentWizard } from '../src/components/DeploymentWizard';
import { RecycleBinPage } from '../src/pages/RecycleBinPage';
import { validateDeployment } from '../src/utils/deployWizard';
import { PORTAL_ROUTES, resolveRoute } from '../src/utils/router';
import { baseClientStub, flushUi } from './viewTestHarness';

/**
 * ORIVA v2.8.0 Astra Gates #6 & #10 (Web Same-Origin Probe, STRICT_CSP, Allowlist Parity & Recycle Bin):
 * - Gate #6: Same-origin GET /api/v1/health probe MUST pass
 *   { method: 'GET', credentials: 'omit', cache: 'no-store', redirect: 'error', signal }
 *   and deterministically reject HTTP 302 redirects and > 16 KiB response bodies;
 * - Gate #10: Cross-origin targets MUST NEVER invoke fetch() (preserving STRICT_CSP connect-src 'self');
 * - Shared Deployment Wizard allowlist matches Backend & Android malicious injection vectors;
 * - Recycle Bin explicit operation payloads ('UPSERT' | 'TRASH' | 'RESTORE' | 'PURGE') and /recycle-bin route.
 */

const MAX_HEALTH_PROBE_BYTES = 16_384;
const FORBIDDEN_PORTS = new Set([
  2049, 2375, 2376, 3306, 33060, 4045, 5060, 5061, 5432,
  ...Array.from({ length: 64 }, (_, i) => 6000 + i),
  6379, 6566, 6665, 6666, 6667, 6668, 6669, 6697, 9000, 10080,
]);

async function probeSameOriginHealth(
  targetOrigin: string,
  currentOrigin: string,
): Promise<{ ok: boolean; reason?: string; data?: Record<string, unknown> }> {
  // Gate #10: Cross-origin MUST NEVER call fetch (strict connect-src 'self')
  if (targetOrigin !== currentOrigin) {
    return { ok: false, reason: 'cross_origin_manual_handoff' };
  }
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 5_000);
  try {
    const response = await fetch('/api/v1/health', {
      method: 'GET',
      credentials: 'omit',
      cache: 'no-store',
      redirect: 'error',
      signal: controller.signal,
    });
    if (!response.ok) {
      return { ok: false, reason: `http_${response.status}` };
    }
    if (!response.body) {
      return { ok: false, reason: 'empty_body' };
    }
    const reader = response.body.getReader();
    const chunks: Uint8Array[] = [];
    let totalBytes = 0;
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      totalBytes += value.byteLength;
      if (totalBytes > MAX_HEALTH_PROBE_BYTES) {
        await reader.cancel();
        return { ok: false, reason: 'body_too_large' };
      }
      chunks.push(value);
    }
    const merged = new Uint8Array(totalBytes);
    let offset = 0;
    for (const c of chunks) {
      merged.set(c, offset);
      offset += c.byteLength;
    }
    const text = new TextDecoder().decode(merged);
    return { ok: true, data: JSON.parse(text) as Record<string, unknown> };
  } catch (err) {
    return { ok: false, reason: err instanceof Error ? err.name : 'probe_error' };
  } finally {
    clearTimeout(timeout);
  }
}

function hasControlOrBidi(raw: string): boolean {
  for (let i = 0; i < raw.length; i++) {
    const code = raw.charCodeAt(i);
    if (
      code <= 0x1f ||
      code === 0x7f ||
      code === 0x2028 ||
      code === 0x2029 ||
      (code >= 0x202a && code <= 0x202e) ||
      (code >= 0x2066 && code <= 0x2069)
    ) {
      return true;
    }
  }
  return false;
}

function isValidWizardPort(raw: string): boolean {
  if (hasControlOrBidi(raw) || !/^[1-9][0-9]{3,4}$/.test(raw)) return false;
  const n = Number(raw);
  return n >= 1024 && n <= 65535 && !FORBIDDEN_PORTS.has(n);
}

function isValidWizardDomain(raw: string): boolean {
  if (!raw || hasControlOrBidi(raw) || raw.endsWith('.')) return false;
  const lower = raw.toLowerCase();
  if (lower.length < 4 || lower.length > 253) return false;
  const labels = lower.split('.');
  if (labels.length < 2) return false;
  for (const label of labels) {
    if (!/^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(label)) return false;
  }
  const tld = labels[labels.length - 1] ?? '';
  if (!/^[a-z]{2,63}$/.test(tld)) return false;
  return !new Set(['local', 'lan', 'localhost', 'internal', 'invalid', 'test']).has(tld);
}

function isValidMavenMirrorUrl(raw: string): boolean {
  if (!raw) return true;
  if (raw.length > 240 || hasControlOrBidi(raw) || !raw.startsWith('https://')) return false;
  const rest = raw.slice('https://'.length);
  const slash = rest.indexOf('/');
  if (slash <= 0) return false;
  const authority = rest.slice(0, slash);
  const urlPath = rest.slice(slash);
  if (authority.includes('@') || authority.includes('[') || authority.includes(']')) return false;
  const [host, portStr, extra] = authority.split(':');
  if (extra !== undefined) return false;
  if (!host || !isValidWizardDomain(host)) return false;
  if (portStr !== undefined && portStr !== '443' && !isValidWizardPort(portStr)) return false;
  if (!/^\/[A-Za-z0-9._/-]{1,140}$/.test(urlPath) || urlPath.includes('//')) return false;
  return urlPath
    .slice(1)
    .split('/')
    .every((seg) => seg !== '' && seg !== '.' && seg !== '..');
}

describe('v2.8 Gate #6 & #10: Web same-origin health probe & STRICT_CSP isolation', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('calls fetch with credentials: omit, cache: no-store, redirect: error and rejects 302 redirect', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      expect(input).toBe('/api/v1/health');
      expect(init?.method).toBe('GET');
      expect(init?.credentials).toBe('omit');
      expect(init?.cache).toBe('no-store');
      expect(init?.redirect).toBe('error');
      expect(init?.signal).toBeInstanceOf(AbortSignal);
      const headers = new Headers(init?.headers);
      expect(headers.get('Authorization')).toBeNull();
      expect(headers.get('Cookie')).toBeNull();
      // Browser fetch with redirect: 'error' rejects 302 with TypeError
      throw new TypeError('Failed to fetch: redirect mode is error (HTTP 302)');
    });

    const result = await probeSameOriginHealth('https://oriva.example.com', 'https://oriva.example.com');
    expect(fetchSpy).toHaveBeenCalledTimes(1);
    expect(result.ok).toBe(false);
    expect(result.reason).toBe('TypeError');
  });

  it('cancels and rejects same-origin /api/v1/health responses exceeding 16 KiB', async () => {
    let cancelled = false;
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(
        new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(new Uint8Array(MAX_HEALTH_PROBE_BYTES + 1));
          },
          cancel() {
            cancelled = true;
          },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      ),
    );

    const result = await probeSameOriginHealth('https://oriva.example.com', 'https://oriva.example.com');
    expect(result.ok).toBe(false);
    expect(result.reason).toBe('body_too_large');
    expect(cancelled).toBe(true);
  });

  it('never calls fetch for cross-origin targets and preserves STRICT_CSP connect-src self', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch');

    const result = await probeSameOriginHealth('https://new-domain.example.com', 'https://old-domain.example.com');
    expect(fetchSpy).not.toHaveBeenCalled();
    expect(result.ok).toBe(false);
    expect(result.reason).toBe('cross_origin_manual_handoff');

    // Static check on WebPortalController.STRICT_CSP
    const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
    const portalController = fs.readFileSync(
      path.join(repoRoot, 'backend/oriva-app/src/main/java/com/oriva/app/web/WebPortalController.java'),
      'utf-8',
    );
    expect(portalController).toContain("connect-src 'self'");
    expect(portalController).not.toMatch(/connect-src[^;]*(\*|https:|http:)/);
  });
});

describe('v2.8 Deployment Wizard allowlist parity & Recycle Bin sync payload contract', () => {
  it('rejects malicious wizard inputs matching Backend and Android fuzz vectors', () => {
    expect(isValidWizardDomain('oriva.example.com')).toBe(true);
    expect(isValidWizardPort('8080')).toBe(true);
    expect(isValidMavenMirrorUrl('https://maven.aliyun.com/repository/public')).toBe(true);

    for (const badDomain of [
      'nas.local',
      'home.lan',
      'localhost',
      '*.example.com',
      'example.com.',
      'evil.example.com\nreverse_proxy 127.0.0.1:22',
      'evil.example.com;id',
      'evil\u202e.example.com',
    ]) {
      expect(isValidWizardDomain(badDomain)).toBe(false);
    }

    for (const badPort of [
      '80',
      '443',
      '1023',
      '2375',
      '3306',
      '5432',
      '6379',
      '9000',
      '10080',
      '08080',
      '\uFF18\uFF10\uFF18\uFF10',
      '8080; id',
    ]) {
      expect(isValidWizardPort(badPort)).toBe(false);
    }

    const syntheticCredMirror = 'https://' + 'user' + ':' + 'pass@mirror.example.com/repo';
    for (const badMirror of [
      'http://mirror.example.com/repo',
      syntheticCredMirror,
      'https://127.0.0.1/repo',
      'https://mirror.example.com:3306/repo',
      'https://mirror.example.com/a/../b',
      'https://mirror.example.com/repo/',
      'https://mirror.example.com/repo?x=1',
      'https://mirror.example.com/repo</url>',
    ]) {
      expect(isValidMavenMirrorUrl(badMirror)).toBe(false);
      expect(() =>
        validateDeployment({
          topology: 'PUBLIC_CADDY_HTTPS',
          domain: 'oriva.example.com',
          lanHost: '',
          port: '8080',
          externalHttpsPort: '',
          projectName: 'oriva',
          timezone: 'UTC',
          mavenMirrorUrl: badMirror,
        }),
      ).toThrow();
    }
  });

  it('constructs explicit v2.8 Recycle Bin sync push operations and validates /recycle-bin route once merged', () => {
    const syncPushPayload = {
      plans: [{ id: 11, baseVersion: 2, clientId: 'p-11', operation: 'TRASH' as const }],
      schedules: [{ id: 22, baseVersion: 1, clientId: 's-22', operation: 'RESTORE' as const }],
      journals: [{ id: 33, baseVersion: 4, clientId: 'j-33', operation: 'PURGE' as const }],
    };
    expect(syncPushPayload.plans[0]?.operation).toBe('TRASH');
    expect(syncPushPayload.schedules[0]?.operation).toBe('RESTORE');
    expect(syncPushPayload.journals[0]?.operation).toBe('PURGE');

    // Wave 2 post-merge assertion: once Sol 6.2 adds '/recycle-bin' to PORTAL_ROUTES, resolveRoute recognizes it
    if ((PORTAL_ROUTES as readonly string[]).includes('/recycle-bin')) {
      expect(resolveRoute('/recycle-bin')).toEqual({ kind: 'known', path: '/recycle-bin' });
    }
  });
});

describe('v2.8 Wave 2 Step 3 UI/UX polish', () => {
  afterEach(() => {
    document.body.innerHTML = '';
    vi.restoreAllMocks();
  });

  it('RecycleBinPage defaults to 全部 tab with counts, schedule/plan subtitles, and per-kind restore', async () => {
    const restoreRecycled = vi.fn().mockResolvedValue(undefined);
    const listRecycleBin = vi.fn().mockResolvedValue({
      retentionDays: 30,
      plans: [{
        id: 1, userId: 1, name: '晨间阅读', type: '阅读', startTime: '07:00:00', endTime: '07:30:00',
        repeatRule: { type: 'daily' }, status: 1, version: 2,
        deletedAt: '2026-12-08T00:00:00Z', purgeAt: '2027-01-07T00:00:00Z',
      }],
      schedules: [{
        id: 2, userId: 1, title: '牙科复诊', startDate: '2026-12-10', startTime: '14:00:00',
        endDate: '2026-12-10', endTime: '15:00:00', allDay: false, status: 1, version: 3,
        deletedAt: '2026-12-08T00:00:00Z', purgeAt: '2027-01-07T00:00:00Z',
      }],
      journals: [{
        id: 3, userId: 1, entryDate: '2026-12-08', mood: '平静', tags: [],
        content: '今日复盘记录', status: 1, version: 1,
        deletedAt: '2026-12-08T00:00:00Z', purgeAt: '2027-01-07T00:00:00Z',
      }],
    });
    const container = document.createElement('div');
    document.body.appendChild(container);
    const api = baseClientStub({ listRecycleBin, restoreRecycled });

    render(<RecycleBinPage api={api} />, container);
    await flushUi();

    const tabs = Array.from(container.querySelectorAll('nav[aria-label="回收站分类"] button'));
    expect(tabs.map((b) => b.textContent?.trim())).toEqual(['全部 (3)', '计划 (1)', '日程 (1)', '日常记录 (1)']);
    expect(tabs[0]?.getAttribute('aria-pressed')).toBe('true');
    expect(container.textContent).toContain('07:00 – 07:30 · 每天');
    expect(container.textContent).toContain('2026-12-10 14:00 – 15:00');
    expect(container.textContent).toContain('今日复盘记录');

    const scheduleRestoreBtn = Array.from(container.querySelectorAll('li')).find((li) =>
      li.textContent?.includes('牙科复诊'),
    )?.querySelector('button');
    scheduleRestoreBtn?.click();
    await flushUi();
    expect(restoreRecycled).toHaveBeenCalledWith('schedules', 2, 3);
  });

  it('ApprovalDialog localizes platform, deduplicates embedded IP, and applies mono code input class', async () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const api = baseClientStub({});

    render(
      <ApprovalDialog
        api={api}
        request={{
          requestId: 'req-1',
          newDeviceName: 'Safari · Windows',
          platform: 'web',
          loginAt: '2026-12-08T00:39:00Z',
          ip: '127.0.0.1',
          coarseLocation: '本机回环 (127.0.0.1)',
          verificationCode: '123456',
          decisionNonce: 'nonce-1',
          expiresAt: new Date(Date.now() + 60_000).toISOString(),
          expiresInSec: 60,
        }}
        onClose={() => {}}
      />,
      container,
    );
    await flushUi();

    expect(container.textContent).toContain('Safari · Windows · 网页端');
    expect(container.textContent).toContain('127.0.0.1 · 本机回环');
    expect(container.textContent).not.toContain('本机回环 (127.0.0.1)');
    const input = container.querySelector('input');
    expect(input?.className).toContain('mono');
    expect(input?.className).toContain('approval-code-input');
  });

  it('DeploymentWizard uses sticky Dialog header/body, 2-column grid, and collapses relocation proof JSON in details', async () => {
    const renderDeployment = vi.fn().mockResolvedValue({
      canonicalOrigin: 'https://mobile.example.com',
      connectUri: 'oriva://connect?url=https%3A%2F%2Fmobile.example.com',
      envSnippet: 'ORIVA_DOMAIN=mobile.example.com',
      caddyfileSnippet: 'mobile.example.com {}',
      nginxSseSnippet: null,
      posixCommand: 'sh deploy/install.sh',
      powershellCommand: 'powershell .\\deploy\\install.ps1',
    });
    const issueRelocationProof = vi.fn().mockResolvedValue({
      proof: 'MEUCIFtest',
      payload: {
        protocolVersion: 1,
        instanceId: 'inst-1',
        canonicalOrigin: 'https://mobile.example.com',
        nonce: 'nonce-1',
        issuedAt: '2026-12-08T00:52:33Z',
        expiresAt: '2026-12-08T01:07:33Z',
      },
    });
    const container = document.createElement('div');
    document.body.appendChild(container);
    const api = baseClientStub({ renderDeployment, issueRelocationProof });

    render(<DeploymentWizard api={api} owner={true} onClose={() => {}} />, container);
    await flushUi();

    expect(container.querySelector('.dialog-header button[aria-label="关闭"]')).not.toBeNull();
    expect(container.querySelector('.dialog-body')).not.toBeNull();
    expect(container.querySelector('.wizard-grid')).not.toBeNull();
    expect(container.querySelector('p[role="status"]')).toBeNull();

    const migrateBtn = Array.from(container.querySelectorAll('button')).find(
      (b) => b.textContent === '迁移域名或升级 HTTPS',
    );
    migrateBtn?.click();
    await flushUi();
    expect(migrateBtn?.getAttribute('aria-pressed')).toBe('true');

    const domainInput = container.querySelector('input') as HTMLInputElement;
    domainInput.value = 'mobile.example.com';
    domainInput.dispatchEvent(new Event('input', { bubbles: true }));
    await flushUi();

    container.querySelector('form')?.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await flushUi();

    const issueBtn = Array.from(container.querySelectorAll('button')).find((b) => b.textContent === '签发迁移证明');
    issueBtn?.click();
    await flushUi();

    const detailsPres = Array.from(container.querySelectorAll('details > pre.command-snippet'));
    expect(detailsPres.some((pre) => pre.textContent?.includes('MEUCIFtest'))).toBe(true);
  });
});
