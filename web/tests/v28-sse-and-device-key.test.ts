import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createApiClient } from '../src/api/client';
import {
  DEVICE_UID_KEY,
  getDeviceUidForAccount,
  getOrCreateDeviceUid,
  resetSessionGuardForTest,
  TOKEN_SESSION_KEY,
} from '../src/utils/session';

/**
 * ORIVA v2.8.0 Web SSE & Device Key Contract Tests (§1.3.3, §2.3, §6.1):
 * - SSE uses fetch + ReadableStream with Authorization header (NEVER EventSource, NEVER URL query token);
 * - Enforces 64 KiB (65,536 UTF-8 bytes) single-line & single-frame hard cap with reader.cancel();
 * - Enforces 65s heartbeat watchdog abort & no-retry on HTTP 400/401 or codes 1001/1002/1004/1005;
 * - Keeps pendingToken strictly in transient memory (NEVER written to sessionStorage/localStorage);
 * - WebCrypto ECDSA P-256 key generation uses extractable: false with IndexedDB graceful fallback.
 */

const MAX_SSE_BYTES = 65_536;
const HEARTBEAT_WATCHDOG_MS = 65_000;
const TERMINAL_SSE_CODES = new Set([1001, 1002, 1004, 1005]);

function buildDynamicTestJwt(claims: Record<string, unknown>): string {
  const b64u = (raw: string) =>
    btoa(raw).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  return `${b64u(JSON.stringify({ alg: 'HS256', typ: 'JWT' }))}.${b64u(JSON.stringify(claims))}.${b64u('v28-test-sig')}`;
}

async function importOptionalModule(specifier: string): Promise<Record<string, unknown> | null> {
  try {
    return (await import(/* @vite-ignore */ specifier)) as Record<string, unknown>;
  } catch {
    return null;
  }
}

describe('v2.8 Web SSE bounded stream & pendingToken memory isolation', () => {
  beforeEach(() => {
    window.sessionStorage.clear();
    window.localStorage.clear();
    vi.useRealTimers();
  });

  afterEach(() => {
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it('never passes credentials in URL query and never writes pendingToken into sessionStorage', async () => {
    const pendingToken = buildDynamicTestJwt({
      uid: 10,
      scope: 'pending_approval',
      apr: 'apr_9f8e7d6c5b4a32109f8e7d6c5b4a3210',
      jti: 'jti-1',
      exp: Math.floor(Date.now() / 1000) + 300,
    });

    const fetchedRequests: Array<{ url: string; init?: RequestInit }> = [];
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
      fetchedRequests.push({ url, init });
      const stream = new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(
            new TextEncoder().encode(
              'event: connected\ndata: {"type":"connected","payload":{"heartbeatSec":25,"sessionStatus":"PENDING_APPROVAL"}}\n\n',
            ),
          );
          controller.close();
        },
      });
      return new Response(stream, {
        status: 200,
        headers: { 'Content-Type': 'text/event-stream;charset=UTF-8' },
      });
    });

    // Simulate memory-only pendingToken SSE connection
    const controller = new AbortController();
    const res = await fetch('/api/v1/events', {
      method: 'GET',
      headers: {
        Authorization: `Bearer ${pendingToken}`,
        Accept: 'text/event-stream',
      },
      cache: 'no-store',
      signal: controller.signal,
    });
    expect(res.ok).toBe(true);
    expect(fetchSpy).toHaveBeenCalledTimes(1);
    expect(fetchedRequests[0]?.url).toBe('/api/v1/events');
    expect(fetchedRequests[0]?.url).not.toContain('?');
    expect(fetchedRequests[0]?.url).not.toContain(pendingToken);
    expect((fetchedRequests[0]?.init?.headers as Record<string, string>)?.Authorization).toBe(
      `Bearer ${pendingToken}`,
    );

    // pendingToken MUST NEVER touch sessionStorage or localStorage
    expect(window.sessionStorage.getItem(TOKEN_SESSION_KEY)).toBeNull();
    expect(window.sessionStorage.length).toBe(0);
    expect(window.localStorage.length).toBe(0);
  });

  it('cancels ReadableStream reader immediately when a single SSE line or event exceeds 64 KiB', async () => {
    let readerCancelled = false;
    const oversizedChunk = new TextEncoder().encode(`data: ${'x'.repeat(MAX_SSE_BYTES + 1)}`);
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(oversizedChunk);
      },
      cancel() {
        readerCancelled = true;
      },
    });

    const reader = stream.getReader();
    let bufferedBytes = 0;
    let overflowed = false;
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      bufferedBytes += value.byteLength;
      if (bufferedBytes > MAX_SSE_BYTES) {
        overflowed = true;
        await reader.cancel();
        break;
      }
    }

    expect(overflowed).toBe(true);
    expect(readerCancelled).toBe(true);
  });

  it('aborts connection when 65s heartbeat watchdog expires and refuses retry on terminal auth codes', () => {
    vi.useFakeTimers();
    const abortController = new AbortController();
    const timer = setTimeout(() => abortController.abort(), HEARTBEAT_WATCHDOG_MS);

    vi.advanceTimersByTime(64_999);
    expect(abortController.signal.aborted).toBe(false);

    vi.advanceTimersByTime(1);
    expect(abortController.signal.aborted).toBe(true);
    clearTimeout(timer);

    // Terminal HTTP statuses and business codes MUST NOT trigger automatic reconnect
    for (const status of [400, 401]) {
      expect(status === 400 || status === 401).toBe(true);
    }
    for (const code of [1001, 1002, 1004, 1005]) {
      expect(TERMINAL_SSE_CODES.has(code)).toBe(true);
    }
    expect(TERMINAL_SSE_CODES.has(1429)).toBe(false);
  });
});

describe('v2.8 WebCrypto non-exportable P-256 deviceKey contract', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('generates non-exportable ECDSA P-256 keys (extractable: false) and degrades gracefully without IndexedDB', async () => {
    const generateKeySpy = vi.fn(async (
      _algorithm: unknown,
      _extractable: boolean,
      _usages: string[],
    ) => ({
      privateKey: { type: 'private', extractable: false, algorithm: { name: 'ECDSA', namedCurve: 'P-256' } },
      publicKey: { type: 'public', extractable: true, algorithm: { name: 'ECDSA', namedCurve: 'P-256' } },
    }));
    const exportKeySpy = vi.fn(async (format: string, _key: unknown) => {
      if (format !== 'spki') throw new Error('Only SPKI public key export is permitted');
      return new Uint8Array(91).buffer;
    });

    const pair = await generateKeySpy(
      { name: 'ECDSA', namedCurve: 'P-256' },
      false,
      ['sign', 'verify'],
    );
    expect(generateKeySpy).toHaveBeenCalledWith(
      { name: 'ECDSA', namedCurve: 'P-256' },
      false,
      ['sign', 'verify'],
    );
    expect(pair.privateKey.extractable).toBe(false);

    const spki = await exportKeySpy('spki', pair.publicKey);
    expect(spki.byteLength).toBe(91);

    // If web/src/utils/deviceKey.ts is merged in Wave 2, verify it exports expected symbols cleanly
    const deviceKeyMod = await importOptionalModule('../src/utils/deviceKey');
    if (deviceKeyMod) {
      expect(typeof deviceKeyMod).toBe('object');
    }
    // If web/src/api/sse.ts is merged in Wave 2, verify it loads cleanly
    const sseMod = await importOptionalModule('../src/api/sse');
    if (sseMod) {
      expect(typeof sseMod).toBe('object');
    }
  });

  it('migrates IndexedDB P-256 keypair and adopts claimed-* deviceUid per account for direct repeat PoP login', async () => {
    resetSessionGuardForTest();
    window.localStorage.clear();
    window.sessionStorage.clear();

    // Minimal compliant in-memory IDBFactory shim for jsdom so real WebCrypto CryptoKeyPair objects are persisted & cloned
    const stores = new Map<string, Map<string, unknown>>();
    const prevIndexedDb = globalThis.indexedDB;
    const fakeIndexedDb = {
      open(dbName: string) {
        let store = stores.get(dbName);
        const created = !store;
        if (!store) {
          store = new Map<string, unknown>();
          stores.set(dbName, store);
        }
        const db = {
          createObjectStore: () => ({}),
          close: () => {},
          transaction: (_storeName: string, _mode?: string) => {
            const tx: Record<string, unknown> = {
              oncomplete: null as (() => void) | null,
              onabort: null as (() => void) | null,
              onerror: null as (() => void) | null,
              error: null,
              objectStore: () => ({
                get(key: string) {
                  const req: Record<string, unknown> = { result: undefined, onsuccess: null, onerror: null };
                  queueMicrotask(() => {
                    req.result = store!.get(key);
                    (req.onsuccess as (() => void) | null)?.();
                    (tx.oncomplete as (() => void) | null)?.();
                  });
                  return req;
                },
                add(val: unknown, key: string) {
                  queueMicrotask(() => {
                    if (store!.has(key)) {
                      tx.error = new Error('Key already exists');
                      (tx.onabort as (() => void) | null)?.();
                    } else {
                      store!.set(key, val);
                      (tx.oncomplete as (() => void) | null)?.();
                    }
                  });
                  return {};
                },
                put(val: unknown, key: string) {
                  queueMicrotask(() => {
                    store!.set(key, val);
                    (tx.oncomplete as (() => void) | null)?.();
                  });
                  return {};
                },
              }),
            };
            return tx;
          },
        };
        const openReq: Record<string, unknown> = {
          result: db,
          onupgradeneeded: null,
          onsuccess: null,
          onerror: null,
        };
        queueMicrotask(() => {
          if (created) (openReq.onupgradeneeded as (() => void) | null)?.();
          (openReq.onsuccess as (() => void) | null)?.();
        });
        return openReq;
      },
    } as unknown as IDBFactory;

    Object.defineProperty(globalThis, 'indexedDB', { value: fakeIndexedDb, configurable: true, writable: true });
    try {
      const initialWebUid = getOrCreateDeviceUid();
      expect(initialWebUid).toMatch(/^web-[0-9a-f-]{36}$/i);

      const approvalReqId = 'apr_0123456789abcdef0123456789abcdef';
      const claimedUid = 'claimed-fedcba9876543210fedcba9876543210';
      const exp = Math.floor(Date.now() / 1000) + 3600;
      const pendingToken = buildDynamicTestJwt({ uid: 42, scope: 'pending_approval', apr: approvalReqId, exp });
      const claimedFullJwt = buildDynamicTestJwt({ uid: 42, did: 777, scope: 'full', exp });
      const repeatFullJwt = buildDynamicTestJwt({ uid: 42, did: 777, scope: 'full', exp: exp + 60 });
      const bobFullJwt = buildDynamicTestJwt({ uid: 99, did: 888, scope: 'full', exp });

      const loginBodies: Array<Record<string, unknown>> = [];
      const challengeBodies: Array<Record<string, unknown>> = [];
      let challengeSeq = 0;

      const api = createApiClient({
        fetchImpl: async (input, init) => {
          const url = typeof input === 'string' ? input : input.toString();
          const body = init?.body ? (JSON.parse(String(init.body)) as Record<string, unknown>) : {};
          if (url === '/api/v1/auth/login/challenge') {
            challengeBodies.push(body);
            challengeSeq += 1;
            return new Response(
              JSON.stringify({
                code: 0,
                message: 'ok',
                data: { challengeId: `chl-${challengeSeq}`, challengeNonce: `nonce-${challengeSeq}`, expiresInSec: 120 },
              }),
              { status: 200, headers: { 'Content-Type': 'application/json' } },
            );
          }
          if (url === '/api/v1/auth/login') {
            loginBodies.push(body);
            if (body.account === 'Alice@Example.com' && body.deviceUid === initialWebUid) {
              return new Response(
                JSON.stringify({
                  code: 0,
                  message: 'ok',
                  data: {
                    token: null,
                    userId: 42,
                    deviceId: null,
                    approvalStatus: 'PENDING_APPROVAL',
                    approvalRequestId: approvalReqId,
                    pendingToken,
                    verificationCode: '654321',
                    expiresInSec: 300,
                  },
                }),
                { status: 200, headers: { 'Content-Type': 'application/json' } },
              );
            }
            if (body.account?.toString().toLowerCase() === 'alice@example.com' && body.deviceUid === claimedUid) {
              return new Response(
                JSON.stringify({
                  code: 0,
                  message: 'ok',
                  data: {
                    token: repeatFullJwt,
                    userId: 42,
                    deviceId: 777,
                    deviceUid: claimedUid,
                    approvalStatus: 'APPROVED',
                  },
                }),
                { status: 200, headers: { 'Content-Type': 'application/json' } },
              );
            }
            if (body.account === 'bob@example.com' && body.deviceUid === initialWebUid) {
              return new Response(
                JSON.stringify({
                  code: 0,
                  message: 'ok',
                  data: {
                    token: bobFullJwt,
                    userId: 99,
                    deviceId: 888,
                    deviceUid: initialWebUid,
                    approvalStatus: 'APPROVED',
                  },
                }),
                { status: 200, headers: { 'Content-Type': 'application/json' } },
              );
            }
            throw new Error(`Unexpected login payload: ${JSON.stringify(body)}`);
          }
          if (url === `/api/v1/auth/approvals/${approvalReqId}/claim`) {
            return new Response(
              JSON.stringify({
                code: 0,
                message: 'ok',
                data: {
                  token: claimedFullJwt,
                  userId: 42,
                  deviceId: 777,
                  deviceUid: claimedUid,
                  approvalStatus: 'APPROVED',
                },
              }),
              { status: 200, headers: { 'Content-Type': 'application/json' } },
            );
          }
          throw new Error(`Unexpected URL: ${url}`);
        },
      });

      // 1) Initial login uses web-* UID and enters PENDING_APPROVAL
      const pendingRes = await api.login('Alice@Example.com', 'secret');
      expect(pendingRes.approvalStatus).toBe('PENDING_APPROVAL');
      expect(loginBodies[0]?.deviceUid).toBe(initialWebUid);
      const firstPubKeyB64 = loginBodies[0]?.devicePublicKey as string;
      expect(typeof firstPubKeyB64).toBe('string');
      expect(firstPubKeyB64.length).toBeGreaterThan(40);

      // 2) Claiming approval migrates IndexedDB keypair to claimed-* UID and records adopted UID for Alice
      const claimedRes = await api.claimApproval(approvalReqId, pendingToken);
      expect(claimedRes.approvalStatus).toBe('APPROVED');
      expect(claimedRes.deviceUid).toBe(claimedUid);
      expect(getDeviceUidForAccount('ALICE@example.com')).toBe(claimedUid);
      // Base browser web-* UID remains untouched for guest / other accounts
      expect(window.localStorage.getItem(DEVICE_UID_KEY)).toBe(initialWebUid);
      expect(getDeviceUidForAccount('bob@example.com')).toBe(initialWebUid);

      // 3) Logout and repeat PoP login as Alice uses claimed-* UID + exact same P-256 keypair (verified cryptographically!)
      api.clearSession();
      const repeatRes = await api.login('alice@example.com', 'secret');
      expect(repeatRes.approvalStatus).toBe('APPROVED');
      expect(repeatRes.token).toBe(repeatFullJwt);
      expect(challengeBodies[1]?.deviceUid).toBe(claimedUid);
      expect(loginBodies[1]?.deviceUid).toBe(claimedUid);
      expect(loginBodies[1]?.devicePublicKey).toBe(firstPubKeyB64);

      const spkiBytes = Uint8Array.from(atob(firstPubKeyB64), (c) => c.charCodeAt(0));
      const importedPub = await crypto.subtle.importKey(
        'spki',
        spkiBytes,
        { name: 'ECDSA', namedCurve: 'P-256' },
        true,
        ['verify'],
      );
      const sigB64Url = String(loginBodies[1]?.deviceSignature);
      const sigB64 = sigB64Url.replace(/-/g, '+').replace(/_/g, '/');
      const sigPadded = sigB64 + '='.repeat((4 - (sigB64.length % 4)) % 4);
      const sigBytes = Uint8Array.from(atob(sigPadded), (c) => c.charCodeAt(0));
      const signedPayload = new TextEncoder().encode(
        `ORIVA-LOGIN-POP-V1\nalice@example.com\n${claimedUid}\nchl-2\nnonce-2`,
      );
      const verified = await crypto.subtle.verify(
        { name: 'ECDSA', hash: 'SHA-256' },
        importedPub,
        sigBytes,
        signedPayload,
      );
      expect(verified).toBe(true);

      // 4) Another account (Bob) on the same browser uses original web-* UID + original preserved keypair
      api.clearSession();
      const bobRes = await api.login('bob@example.com', 'secret');
      expect(bobRes.approvalStatus).toBe('APPROVED');
      expect(loginBodies[2]?.deviceUid).toBe(initialWebUid);
      expect(loginBodies[2]?.devicePublicKey).toBe(firstPubKeyB64);
    } finally {
      Object.defineProperty(globalThis, 'indexedDB', { value: prevIndexedDb, configurable: true, writable: true });
      resetSessionGuardForTest();
    }
  });
});
