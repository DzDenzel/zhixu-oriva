import type {
  ApiResponse,
  AuthResponse,
  ApprovalPoll,
  ApprovalRequest,
  ClientRelease,
  RecycleBin,
  RecycleKind,
  SyncEntityPush,
  CachedPlugin,
  DeviceItem,
  JournalItem,
  JournalUpsertPayload,
  MeResponse,
  PlanItem,
  PlanUpsertPayload,
  PluginCatalogDocument,
  PluginSyncPush,
  SyncPushResult,
  RhythmSummary,
  ScheduleItem,
  ScheduleUpsertPayload,
  StrategyItem,
  StrategyUpsertPayload,
  SyncPullResponse,
  TodaySummary,
} from '../types';
import { MAX_CATALOG_BYTES, validateSameOriginCatalog } from '../utils/catalog';
import { MAX_PLUGIN_BYTES } from '../plugins/package';
import { createDeviceProof, migrateDeviceKey, type LoginChallenge } from '../utils/deviceKey';
import type { DeploymentInput, DeploymentRender, RelocationProof } from '../utils/deployWizard';
import { getBrowserTimeZone } from '../utils/format';
import {
  buildWebDeviceName,
  clearAdoptedDeviceUid,
  clearPendingDeviceUidMigration,
  clearSessionToken,
  DEVICE_UID_PATTERN,
  getDeviceUidForAccount,
  getOrCreateDeviceUid,
  isPendingDeviceUidMigrationTarget,
  parseStrictJwtMetadata,
  readPendingDeviceUidMigration,
  readSessionAccount,
  readSessionDeviceUid,
  readSessionToken,
  saveAdoptedDeviceUid,
  savePendingDeviceUidMigration,
  writeSessionAccount,
  writeSessionDeviceUid,
  writeSessionTokenDetailed,
  type ClearSessionResult,
} from '../utils/session';

export const ERROR_UNAUTHORIZED = 1001;
export const ERROR_INVALID_PARAM = 1002;
export const ERROR_NOT_FOUND = 1003;
export const ERROR_VERSION_CONFLICT = 1409;

export class ApiError extends Error {
  readonly code: number;
  readonly httpStatus: number;

  constructor(code: number, message: string, httpStatus = 200) {
    super(message);
    this.name = 'ApiError';
    this.code = code;
    this.httpStatus = httpStatus;
  }

  get isUnauthorized(): boolean {
    return this.code === ERROR_UNAUTHORIZED || this.httpStatus === 401;
  }

  get isConflict(): boolean {
    return this.code === ERROR_VERSION_CONFLICT;
  }

  get isNotFound(): boolean {
    return this.code === ERROR_NOT_FOUND || this.httpStatus === 404;
  }
}

/**
 * 会话已登出或切换后，旧代际在途请求返回时抛出的静默中止异常（Astra B3）：
 * 调用方应静默丢弃响应，绝不触发导出下载、覆盖新会话状态或误报错误。
 */
export class StaleSessionError extends Error {
  constructor() {
    super('会话已切换或已退出，已丢弃过期的在途响应');
    this.name = 'StaleSessionError';
  }
}

export type SyncStatus = 'idle' | 'loading' | 'ready' | 'failed';

export interface ApiClientOptions {
  onSyncStatus?: (status: SyncStatus) => void;
  fetchImpl?: typeof fetch;
  onUnauthorized?: (reason: string) => void;
}

export function createApiClient(options: ApiClientOptions = {}) {
  const fetchFn = options.fetchImpl ?? ((...args: Parameters<typeof fetch>) => window.fetch(...args));
  let memoryToken: string | null = readSessionToken();
  let activeAccount = memoryToken ? readSessionAccount() : undefined;
  let activeDeviceUid = memoryToken ? readSessionDeviceUid() : undefined;
  let syncSequence = 0;
  let sessionGeneration = 0;
  const sessionListeners = new Set<() => void>();
  let enrollment: Promise<boolean> | undefined;
  const pendingDeviceClaims = new Map<string, { account?: string; deviceUid: string }>();
  let lastPendingClaim: { account?: string; deviceUid: string } | undefined;

  async function adoptDeviceUidIfNeeded(
    usedDeviceUid: string | undefined,
    returnedDeviceUid: string | null | undefined,
    account?: string,
  ): Promise<void> {
    if (!returnedDeviceUid || !DEVICE_UID_PATTERN.test(returnedDeviceUid)) return;
    const pending = readPendingDeviceUidMigration(account);
    if (pending && returnedDeviceUid === usedDeviceUid && usedDeviceUid === pending.fromDeviceUid) return;
    if (usedDeviceUid && usedDeviceUid !== returnedDeviceUid) {
      const generation = getSessionGeneration();
      const status = await migrateDeviceKey(usedDeviceUid, returnedDeviceUid);
      if (!isGenerationCurrent(generation)) return;
      if (status === 'failed') {
        savePendingDeviceUidMigration(usedDeviceUid, returnedDeviceUid, account);
        return;
      }
      if (status === 'no-source-key' && pending?.toDeviceUid === returnedDeviceUid) return;
    }
    if (saveAdoptedDeviceUid(returnedDeviceUid, account)) {
      clearPendingDeviceUidMigration(account);
    }
  }

  function getSessionGeneration(): number {
    return sessionGeneration;
  }

  function isGenerationCurrent(gen: number): boolean {
    return gen === sessionGeneration;
  }

  function getToken(): string | null {
    return memoryToken;
  }

  function setToken(token: string | null): ClearSessionResult {
    const previousToken = memoryToken;
    sessionGeneration += 1;
    enrollment = undefined;
    for (const listener of sessionListeners) listener();
    if (token !== null) {
      const writeRes = writeSessionTokenDetailed(token);
      if (
        writeRes.reason === 'invalid_token' ||
        writeRes.reason === 'expired_token' ||
        writeRes.reason === 'revoked_token'
      ) {
        // 结构不合法、已过期或已撤销的令牌严禁进入内存会话
        memoryToken = null;
        return {
          storageCleared: false,
          revocationPersisted: false,
          durableRevocationPersisted: false,
        };
      }
      // persisted（含正向 lease）或仅浏览器存储只读退回当前内存会话（storage_failed）
      memoryToken = token.trim();
      return {
        storageCleared: true,
        revocationPersisted: false,
        durableRevocationPersisted: false,
      };
    }
    memoryToken = null;
    activeAccount = undefined;
    activeDeviceUid = undefined;
    return clearSessionToken(previousToken ?? undefined);
  }

  function clearSession(options?: { revoked?: boolean; revokedDeviceUid?: string }): ClearSessionResult {
    const account = activeAccount ?? (memoryToken ? readSessionAccount() : undefined);
    const revokedDeviceUid = options?.revokedDeviceUid ?? activeDeviceUid;
    const result = setToken(null);
    if (options?.revoked) clearAdoptedDeviceUid(account, revokedDeviceUid);
    return result;
  }

  function assertGeneration(requestGen: number): void {
    if (requestGen !== sessionGeneration) {
      throw new StaleSessionError();
    }
  }

  function handleUnauthorized(message: string, requestGen: number): never {
    // 若在途旧请求在登出/重新登录后才返回 401/1001，绝不可误清新会话！
    assertGeneration(requestGen);
    clearSession({ revoked: Boolean(getToken()) });
    options.onUnauthorized?.(message);
    throw new ApiError(ERROR_UNAUTHORIZED, message, 401);
  }

  async function requestJson<T>(
    path: string,
    init: RequestInit = {},
    requireAuth = true,
  ): Promise<T> {
    const requestGen = sessionGeneration;
    const headers = new Headers(init.headers ?? {});
    if (init.body !== undefined && !headers.has('Content-Type')) {
      headers.set('Content-Type', 'application/json');
    }
    if (requireAuth) {
      const token = getToken();
      if (!token) {
        handleUnauthorized('请先登录您的知序实例', requestGen);
      }
      headers.set('Authorization', `Bearer ${token}`);
    }

    let response: Response;
    try {
      response = await fetchFn(path, {
        ...init,
        headers,
        cache: 'no-store',
        credentials: 'same-origin',
        redirect: 'error',
      });
    } catch {
      assertGeneration(requestGen);
      throw new ApiError(2001, '网络请求失败，请检查个人后端连接是否正常', 0);
    }

    assertGeneration(requestGen);

    if (response.status === 401) {
      if (requireAuth) handleUnauthorized('登录会话已失效，请重新登录', requestGen);
      throw new ApiError(ERROR_UNAUTHORIZED, '登录会话已失效，请重新登录', 401);
    }

    let payload: ApiResponse<T>;
    try {
      payload = (await response.json()) as ApiResponse<T>;
    } catch {
      assertGeneration(requestGen);
      throw new ApiError(2001, `服务端返回了非 JSON 响应（HTTP ${response.status}）`, response.status);
    }

    assertGeneration(requestGen);

    if (payload.code === ERROR_UNAUTHORIZED && requireAuth) {
      handleUnauthorized(payload.message || '登录状态已过期，请重新登录', requestGen);
    }
    if (payload.code !== 0) {
      throw new ApiError(payload.code, payload.message || '请求失败', response.status);
    }
    return payload.data;
  }

  async function requestRawText(path: string, requireAuth = true): Promise<string> {
    const requestGen = sessionGeneration;
    const headers = new Headers();
    if (requireAuth) {
      const token = getToken();
      if (!token) {
        handleUnauthorized('请先登录您的知序实例', requestGen);
      }
      headers.set('Authorization', `Bearer ${token}`);
    }
    let response: Response;
    try {
      response = await fetchFn(path, {
        method: 'GET',
        headers,
        cache: 'no-store',
        credentials: 'same-origin',
      });
    } catch {
      assertGeneration(requestGen);
      throw new ApiError(2001, '导出请求失败，请检查网络连接', 0);
    }

    assertGeneration(requestGen);

    if (response.status === 401) {
      handleUnauthorized('登录会话已失效，请重新登录', requestGen);
    }
    const contentType = response.headers.get('content-type') || '';
    const text = await response.text();

    assertGeneration(requestGen);

    if (contentType.includes('application/json')) {
      try {
        const parsed = JSON.parse(text) as Partial<ApiResponse<unknown>>;
        if (typeof parsed.code === 'number' && parsed.code !== 0) {
          if (parsed.code === ERROR_UNAUTHORIZED) {
            handleUnauthorized(parsed.message || '登录状态已过期，请重新登录', requestGen);
          }
          throw new ApiError(parsed.code, parsed.message || '导出失败', response.status);
        }
      } catch (err) {
        if (err instanceof ApiError || err instanceof StaleSessionError) throw err;
      }
    }
    if (!response.ok) {
      throw new ApiError(2001, `导出失败（HTTP ${response.status}）`, response.status);
    }
    return text;
  }

  function post<T>(path: string, body: unknown, requireAuth = true, headers?: HeadersInit): Promise<T> {
    return requestJson<T>(path, { method: 'POST', body: JSON.stringify(body), headers }, requireAuth);
  }

  function deviceProof(deviceUid: string, fields: readonly string[]) {
    if (isPendingDeviceUidMigrationTarget(deviceUid)) return Promise.resolve(undefined);
    return createDeviceProof(deviceUid, fields, () =>
      post<LoginChallenge>('/api/v1/auth/login/challenge', { deviceUid }, false));
  }

  function acceptAuth(result: AuthResponse, account?: string, usedDeviceUid?: string): AuthResponse {
    if (result.approvalStatus === 'PENDING_APPROVAL') return result;
    if (!result.token || result.deviceId == null) {
      throw new ApiError(ERROR_UNAUTHORIZED, '服务端未返回有效会话令牌', 401);
    }
    setToken(result.token);
    if (!getToken()) throw new ApiError(ERROR_UNAUTHORIZED, '服务端返回了无效会话令牌', 401);
    activeAccount = account;
    activeDeviceUid = result.deviceUid ?? usedDeviceUid;
    writeSessionAccount(account);
    writeSessionDeviceUid(activeDeviceUid);
    return result;
  }

  async function authenticate(mode: 'login' | 'register' | 'device', account?: string, password?: string, code?: string) {
    const generation = getSessionGeneration();
    const normalized = account?.trim().toLowerCase();
    let migrationSource: string | undefined;
    if (mode === 'login') {
      const pending = readPendingDeviceUidMigration(normalized);
      if (pending) {
        const status = await migrateDeviceKey(pending.fromDeviceUid, pending.toDeviceUid);
        assertGeneration(generation);
        if (status === 'migrated' && saveAdoptedDeviceUid(pending.toDeviceUid, normalized)) {
          clearPendingDeviceUidMigration(normalized);
        } else {
          migrationSource = pending.fromDeviceUid;
        }
      }
    }
    const deviceUid = mode === 'login'
      ? migrationSource ?? getDeviceUidForAccount(normalized)
      : getOrCreateDeviceUid();
    const fields = mode === 'login'
      ? ['ORIVA-LOGIN-POP-V1', normalized!]
      : mode === 'register'
        ? ['ORIVA-REGISTER-POP-V1', normalized!]
        : ['ORIVA-GUEST-REUSE-POP-V1'];
    const proof = await deviceProof(deviceUid, fields).catch((error: unknown) => {
      // A v2.7 server has no challenge route. Its normal auth endpoint remains usable.
      if (error instanceof ApiError && (error.httpStatus === 404 || error.code === ERROR_NOT_FOUND)) return;
      throw error;
    });
    assertGeneration(generation);
    const token = getToken();
    const result = await post<AuthResponse>(`/api/v1/auth/${mode}`, {
      account: account?.trim(), password, code, deviceUid, deviceName: buildWebDeviceName(), platform: 'web', ...proof,
    }, false, mode === 'login' && token ? { Authorization: `Bearer ${token}` } : undefined);
    if (result.approvalStatus === 'PENDING_APPROVAL') {
      const pendingMeta = { account: normalized, deviceUid };
      if (result.approvalRequestId) {
        pendingDeviceClaims.set(result.approvalRequestId, pendingMeta);
      }
      lastPendingClaim = pendingMeta;
      return acceptAuth(result);
    }
    const accepted = acceptAuth(result, normalized, deviceUid);
    if (mode === 'login') {
      await adoptDeviceUidIfNeeded(deviceUid, accepted.deviceUid, normalized);
    }
    return accepted;
  }

  function approvalPath(requestId: string): string {
    if (!/^apr_[0-9a-f]{32}$/.test(requestId) || requestId.length !== 36) {
      throw new ApiError(1002, '审批单号无效');
    }
    return `/api/v1/auth/approvals/${requestId}`;
  }

  function pendingHeaders(token: string) {
    return { Authorization: `Bearer ${token}` };
  }

  function pushSync(mutations: SyncEntityPush & PluginSyncPush): Promise<SyncPushResult> {
    return post<SyncPushResult>('/api/v1/sync/push', mutations);
  }

  return {
    getSessionGeneration,
    onSessionChange(listener: () => void) {
      sessionListeners.add(listener);
      return () => { sessionListeners.delete(listener); };
    },
    fetchEvents(token: string, signal: AbortSignal): Promise<Response> {
      return fetchFn('/api/v1/events', {
        method: 'GET', signal, cache: 'no-store', credentials: 'omit', redirect: 'error',
        headers: { Authorization: `Bearer ${token}`, Accept: 'text/event-stream' },
      });
    },
    isGenerationCurrent,
    getToken,
    setToken,
    clearSession,

    /**
     * 登录：使用 ADR-022 D2 规定的 platform="web" 单次提交，不再回退 "windows"（B4）。
     */
    login: (account: string, password: string) => authenticate('login', account, password),
    register: (account: string, password: string, code: string) => authenticate('register', account, password, code),
    loginGuest: () => authenticate('device'),
    sendRegistrationCode: (account: string) => post<void>('/api/v1/auth/code/send', { account: account.trim(), scene: 'register' }, false),

    ensureDeviceKey(profile: MeResponse): Promise<boolean> {
      if (profile.deviceId == null || !globalThis.crypto?.subtle || !globalThis.indexedDB) return Promise.resolve(false);
      const generation = getSessionGeneration();
      const deviceId = profile.deviceId;
      enrollment ??= (async () => {
        const current = (await requestJson<DeviceItem[]>('/api/v1/devices')).find((item) => item.id === deviceId);
        if (!current || current.keyBound !== false) return false;
        const proof = await deviceProof(current.deviceUid, ['ORIVA-BIND-KEY-V1', String(profile.userId), String(deviceId)]);
        assertGeneration(generation);
        if (!proof) return false;
        await post<void>('/api/v1/devices/current/public-key', proof);
        return true;
      })().catch(() => false);
      return enrollment;
    },

    listPendingApprovals: () => requestJson<ApprovalRequest[]>('/api/v1/auth/approvals/pending'),
    pollApproval: (id: string, token: string, signal?: AbortSignal) =>
      requestJson<ApprovalPoll>(approvalPath(id), { headers: pendingHeaders(token), signal }, false),
    sendApprovalCode: (id: string, token: string) =>
      post<{ maskedTarget: string; cooldownSec: number }>(
        approvalPath(id) + '/fallback/send-code', { method: 'ACCOUNT_OTP' }, false, pendingHeaders(token)),
    verifyApprovalCode: (id: string, token: string, code: string) =>
      post<{ requestId: string; status: 'APPROVED'; resolvedAt: string }>(
        approvalPath(id) + '/fallback/verify', { method: 'ACCOUNT_OTP', code }, false, pendingHeaders(token)),
    decideApproval: (id: string, decision: 'APPROVE' | 'DENY', decisionNonce: string, verificationCode?: string) =>
      post<{ requestId: string; status: 'APPROVED' | 'DENIED'; resolvedAt: string }>(
        approvalPath(id) + '/decision', { decision, decisionNonce, verificationCode }),
    async claimApproval(id: string, token: string, signal?: AbortSignal) {
      const tracked = pendingDeviceClaims.get(id) ?? lastPendingClaim;
      const result = await requestJson<AuthResponse>(approvalPath(id) + '/claim', {
        method: 'POST', body: '{}', headers: pendingHeaders(token), signal,
      }, false);
      if (signal?.aborted) throw new StaleSessionError();
      if (result.approvalStatus !== 'APPROVED' || !result.token ||
          parseStrictJwtMetadata(result.token)?.scope !== 'full') {
        throw new ApiError(1005, '登录确认已失效');
      }
      pendingDeviceClaims.delete(id);
      if (lastPendingClaim === tracked) {
        lastPendingClaim = undefined;
      }
      const usedDeviceUid = tracked?.deviceUid ?? getOrCreateDeviceUid();
      const accepted = acceptAuth(result, tracked?.account, usedDeviceUid);
      await adoptDeviceUidIfNeeded(usedDeviceUid, accepted.deviceUid, tracked?.account);
      return accepted;
    },

    getRelease: () => requestJson<ClientRelease>('/api/v1/client/release?platform=web&clientVersion=2.8.0'),
    renderDeployment: (input: DeploymentInput) => post<DeploymentRender>('/api/v1/deployment/wizard/render', input),
    issueRelocationProof: (targetOrigin: string) => post<RelocationProof>('/api/v1/instance/relocation-proof', { targetOrigin }),
    listRecycleBin: () => requestJson<RecycleBin>('/api/v1/recycle-bin'),
    restoreRecycled: (kind: RecycleKind, id: number, version: number) =>
      post<unknown>(`/api/v1/recycle-bin/${kind}/${id}/restore?baseVersion=${version}`, {}),
    purgeRecycled: (kind: RecycleKind, id: number, version: number) =>
      requestJson<void>(`/api/v1/recycle-bin/${kind}/${id}?baseVersion=${version}`, { method: 'DELETE' }),
    emptyRecycleBin: () => requestJson<{ purgedPlans: number; purgedSchedules: number; purgedJournals: number }>(
      '/api/v1/recycle-bin', { method: 'DELETE' }),
    pushSync,

    getMe(): Promise<MeResponse> {
      return requestJson<MeResponse>('/api/v1/me');
    },

    getToday(tz?: string): Promise<TodaySummary> {
      const resolvedTz = tz || getBrowserTimeZone();
      const qs = new URLSearchParams({ tz: resolvedTz });
      return requestJson<TodaySummary>(`/api/v1/records/today?${qs.toString()}`);
    },

    async pullSyncMetadata(silent = false): Promise<SyncPullResponse> {
      const generation = sessionGeneration;
      const sequence = silent ? syncSequence : ++syncSequence;
      const isCurrent = () => !silent && generation === sessionGeneration && sequence === syncSequence;
      if (!silent) options.onSyncStatus?.('loading');
      try {
        const metadata = await requestJson<SyncPullResponse>('/api/v1/sync/pull');
        if (isCurrent()) options.onSyncStatus?.('ready');
        return metadata;
      } catch (error) {
        if (isCurrent()) options.onSyncStatus?.('failed');
        throw error;
      }
    },

    pushPlugins: (mutations: PluginSyncPush) => pushSync(mutations),

    getPluginReport(period: 'day' | 'week' | 'month'): Promise<Record<string, unknown>> {
      return requestJson('/api/v1/records/stats?period=' + period);
    },

    cachePlugin(request: { sourceId: string; pluginId: string; catalogUrl?: string }): Promise<CachedPlugin> {
      return requestJson('/api/v1/plugins/cache/sync', {
        method: 'POST',
        body: JSON.stringify(request),
      });
    },

    async getPluginArtifact(path: string): Promise<ArrayBuffer> {
      if (!/^\/api\/v1\/plugins\/artifacts\/(official|third-party)\/[A-Za-z\d][A-Za-z\d._-]*\.pljs$/.test(path)) {
        throw new Error('插件下载地址无效');
      }
      const generation = sessionGeneration;
      let response: Response;
      try {
        response = await fetchFn(path, { cache: 'no-store', credentials: 'omit', redirect: 'error' });
      } catch {
        assertGeneration(generation);
        throw new Error('无法下载插件，请检查连接后重试');
      }
      assertGeneration(generation);
      if (!response.ok) throw new Error('无法下载插件，请检查目录后重试');
      return readResponseBytesBounded(response, MAX_PLUGIN_BYTES, () => assertGeneration(generation));
    },

    // Plans
    listPlans(): Promise<PlanItem[]> {
      return requestJson<PlanItem[]>('/api/v1/plans');
    },

    createPlan(payload: PlanUpsertPayload): Promise<PlanItem> {
      return requestJson<PlanItem>('/api/v1/plans', {
        method: 'POST',
        body: JSON.stringify(payload),
      });
    },

    updatePlan(id: number, baseVersion: number, payload: PlanUpsertPayload): Promise<PlanItem> {
      return requestJson<PlanItem>(
        `/api/v1/plans/${id}?baseVersion=${encodeURIComponent(String(baseVersion))}`,
        {
          method: 'PUT',
          body: JSON.stringify(payload),
        },
      );
    },

    deletePlan(id: number, baseVersion?: number): Promise<void> {
      const suffix =
        baseVersion !== undefined ? `?baseVersion=${encodeURIComponent(String(baseVersion))}` : '';
      return requestJson<void>(`/api/v1/plans/${id}${suffix}`, { method: 'DELETE' });
    },

    pausePlan(id: number, date?: string): Promise<PlanItem> {
      const suffix = date ? `?date=${encodeURIComponent(date)}` : '';
      return requestJson<PlanItem>(`/api/v1/plans/${id}/pause${suffix}`, { method: 'POST' });
    },

    exportPlansIcs(): Promise<string> {
      return requestRawText('/api/v1/plans/export');
    },

    // Plan Strategy
    getPlanStrategy(planId: number): Promise<StrategyItem> {
      return requestJson<StrategyItem>(`/api/v1/plans/${planId}/strategy`);
    },

    upsertPlanStrategy(
      planId: number,
      payload: StrategyUpsertPayload,
      baseVersion?: number,
    ): Promise<StrategyItem> {
      const suffix =
        baseVersion !== undefined ? `?baseVersion=${encodeURIComponent(String(baseVersion))}` : '';
      return requestJson<StrategyItem>(`/api/v1/plans/${planId}/strategy${suffix}`, {
        method: 'PUT',
        body: JSON.stringify(payload),
      });
    },

    // Schedules
    listSchedules(): Promise<ScheduleItem[]> {
      return requestJson<ScheduleItem[]>('/api/v1/schedules');
    },

    createSchedule(payload: ScheduleUpsertPayload): Promise<ScheduleItem> {
      return requestJson<ScheduleItem>('/api/v1/schedules', {
        method: 'POST',
        body: JSON.stringify(payload),
      });
    },

    updateSchedule(
      id: number,
      baseVersion: number,
      payload: ScheduleUpsertPayload,
    ): Promise<ScheduleItem> {
      return requestJson<ScheduleItem>(
        `/api/v1/schedules/${id}?baseVersion=${encodeURIComponent(String(baseVersion))}`,
        {
          method: 'PUT',
          body: JSON.stringify(payload),
        },
      );
    },

    deleteSchedule(id: number, baseVersion?: number): Promise<void> {
      const suffix =
        baseVersion !== undefined ? `?baseVersion=${encodeURIComponent(String(baseVersion))}` : '';
      return requestJson<void>(`/api/v1/schedules/${id}${suffix}`, { method: 'DELETE' });
    },

    // Rhythm & Records Export
    getRhythm(days = 62, tz?: string): Promise<RhythmSummary> {
      const resolvedTz = tz || getBrowserTimeZone();
      const qs = new URLSearchParams({
        days: String(days),
        tz: resolvedTz,
      });
      return requestJson<RhythmSummary>(`/api/v1/stats/rhythm?${qs.toString()}`);
    },

    exportRecords(format: 'json' | 'csv'): Promise<string> {
      return requestRawText(`/api/v1/records/export?format=${format}`);
    },

    // Journals
    listJournals(params: { from?: string; to?: string; mood?: string } = {}): Promise<JournalItem[]> {
      const qs = new URLSearchParams();
      if (params.from) qs.set('from', params.from);
      if (params.to) qs.set('to', params.to);
      if (params.mood) qs.set('mood', params.mood);
      const query = qs.toString();
      return requestJson<JournalItem[]>(`/api/v1/journals${query ? `?${query}` : ''}`);
    },

    createJournal(payload: JournalUpsertPayload): Promise<JournalItem> {
      return requestJson<JournalItem>('/api/v1/journals', {
        method: 'POST',
        body: JSON.stringify(payload),
      });
    },

    updateJournal(
      id: number,
      baseVersion: number,
      payload: JournalUpsertPayload,
    ): Promise<JournalItem> {
      return requestJson<JournalItem>(
        `/api/v1/journals/${id}?baseVersion=${encodeURIComponent(String(baseVersion))}`,
        {
          method: 'PUT',
          body: JSON.stringify(payload),
        },
      );
    },

    deleteJournal(id: number, baseVersion?: number): Promise<void> {
      const suffix =
        baseVersion !== undefined ? `?baseVersion=${encodeURIComponent(String(baseVersion))}` : '';
      return requestJson<void>(`/api/v1/journals/${id}${suffix}`, { method: 'DELETE' });
    },

    exportJournalsMarkdown(): Promise<string> {
      return requestRawText('/api/v1/journals/export?format=markdown');
    },

    // Devices
    listDevices(): Promise<DeviceItem[]> {
      return requestJson<DeviceItem[]>('/api/v1/devices');
    },

    setPrimaryDevice(id: number): Promise<void> {
      return requestJson<void>(`/api/v1/devices/${id}/primary`, { method: 'PUT' });
    },

    unbindDevice(id: number): Promise<void> {
      return requestJson<void>(`/api/v1/devices/${id}`, { method: 'DELETE' });
    },

    /**
     * 同源公开插件目录（WebConfig PUBLIC_API_PATTERNS 明确放行官方/第三方目录端点）：
     * - 不携带 Bearer JWT（遵循最小权限原则，Astra B3）；
     * - 通过 ReadableStream 逐块按解码后字节限读（<= 2 MiB），超限立即 reader.cancel()（Astra R2）；
     * - 校验会话代际防止过时响应回写页面，并对正文执行有界 schema 校验（Astra B5）。
     */
    async getPluginCatalog(source: 'official' | 'third-party'): Promise<PluginCatalogDocument> {
      const requestGen = sessionGeneration;
      let response: Response;
      try {
        response = await fetchFn(`/api/v1/plugins/catalog/${source}`, {
          method: 'GET',
          cache: 'no-store',
          credentials: 'same-origin',
        });
      } catch {
        assertGeneration(requestGen);
        throw new ApiError(2001, '无法连接插件目录接口', 0);
      }

      assertGeneration(requestGen);

      if (!response.ok) {
        await response.body?.cancel().catch(() => {});
        throw new ApiError(2001, `插件目录加载失败（HTTP ${response.status}）`, response.status);
      }

      const contentLength = Number(response.headers.get('content-length') || '0');
      if (Number.isFinite(contentLength) && contentLength > MAX_CATALOG_BYTES) {
        await response.body?.cancel().catch(() => {});
        throw new ApiError(2001, '插件目录响应体积超出 2 MiB 安全上限', response.status);
      }

      const rawBytes = await readResponseBytesBounded(
        response,
        MAX_CATALOG_BYTES,
        () => assertGeneration(requestGen),
      );
      assertGeneration(requestGen);

      const validated = validateSameOriginCatalog(new TextDecoder('utf-8').decode(rawBytes), source);
      if (!validated.valid || !validated.catalog) {
        throw new ApiError(
          2001,
          `插件目录响应未通过安全结构校验：${validated.errors[0] || '结构无效'}`,
          response.status,
        );
      }
      return validated.catalog;
    },
  };
}

async function readResponseBytesBounded(
  response: Response,
  maxBytes: number,
  assertStillValid: () => void,
): Promise<ArrayBuffer> {
  if (!response.body || typeof response.body.getReader !== 'function') {
    throw new ApiError(
      2001,
      '插件下载响应缺少可读流，无法校验体积上限',
      response.status,
    );
  }
  const reader = response.body.getReader();
  const chunks: Uint8Array[] = [];
  let totalBytes = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      try {
        assertStillValid();
      } catch (err) {
        await reader.cancel().catch(() => {});
        throw err;
      }
      if (done) break;
      if (!value || value.byteLength === 0) continue;
      totalBytes += value.byteLength;
      if (totalBytes > maxBytes) {
        await reader.cancel().catch(() => {});
        throw new ApiError(2001, `插件下载响应体积超出 ${maxBytes / 1024 / 1024} MiB 安全上限`, response.status);
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  const merged = new Uint8Array(totalBytes);
  let offset = 0;
  for (const chunk of chunks) {
    merged.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return merged.buffer;
}

export type ApiClient = ReturnType<typeof createApiClient>;
