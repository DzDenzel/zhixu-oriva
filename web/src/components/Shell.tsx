import type { ComponentChildren } from 'preact';
import { useEffect, useRef, useState } from 'preact/hooks';
import type { ApiClient, SyncStatus } from '../api/client';
import { subscribeEvents } from '../api/sse';
import type { ApprovalRequest, ClientRelease, MeResponse, ToastMessage } from '../types';
import { ApprovalDialog } from './ApprovalDialog';
import type { InkThemeMode } from '../utils/session';
import { navigateTo, type PortalRoute } from '../utils/router';
import { BrandMark, NavIcon, type NavIconName } from './Icons';

interface NavEntry {
  path: PortalRoute;
  icon: NavIconName;
  label: string;
}

const SYNC_DOMAINS = ['plans', 'schedules', 'journals', 'devices', 'plugins', 'recycle_bin'];

const NAV_ENTRIES: NavEntry[] = [
  { path: '/today', icon: 'today', label: '今日总览' },
  { path: '/plans', icon: 'plans', label: '计划' },
  { path: '/schedules', icon: 'schedules', label: '日程' },
  { path: '/rhythm', icon: 'rhythm', label: '我的节奏' },
  { path: '/journal', icon: 'journal', label: '日常记录' },
  { path: '/devices', icon: 'devices', label: '设备管理' },
  { path: '/plugins', icon: 'plugins', label: '插件商店' },
];

export interface ShellProps {
  api?: ApiClient;
  onRefresh?: (domains: ReadonlySet<string>) => void;
  currentPath: PortalRoute;
  me: MeResponse | null;
  theme: InkThemeMode;
  toast: ToastMessage | null;
  syncStatus?: SyncStatus;
  showExtension?: boolean;
  pluginUpdateCount?: number;
  onDismissToast: () => void;
  onToggleTheme: () => void;
  onLogout: (reason?: 'user' | 'revoked') => void;
  children: ComponentChildren;
}

export function Shell({
  api,
  onRefresh,
  currentPath,
  me,
  theme,
  toast,
  syncStatus = 'idle',
  showExtension = false,
  pluginUpdateCount = 0,
  onDismissToast,
  onToggleTheme,
  onLogout,
  children,
}: ShellProps) {
  const [online, setOnline] = useState(() => navigator.onLine);
  const [approvals, setApprovals] = useState<ApprovalRequest[]>([]);
  const [release, setRelease] = useState<ClientRelease | null>(null);
  const [ignoredRelease, setIgnoredRelease] = useState(() => {
    try { return localStorage.getItem('oriva.ignored-release'); } catch { return null; }
  });
  const callbacks = useRef({ onRefresh, onLogout });
  callbacks.current = { onRefresh, onLogout };
  const deviceId = me?.deviceId;
  const userId = me?.userId;

  useEffect(() => {
    if (!api?.fetchEvents || deviceId == null) return;
    let live = true;
    let firstConnection = true;
    let releaseSequence = 0;
    let refreshTimer: ReturnType<typeof setTimeout>;
    const domains = new Set<string>();
    const resolved = new Set<string>();
    setApprovals([]);
    setRelease(null);
    function enqueue(request: ApprovalRequest) {
      if (!live || resolved.has(request.requestId) || !(Date.parse(request.expiresAt) > Date.now())) return;
      setApprovals((items) => items.some((item) => item.requestId === request.requestId) ? items : [...items, request]);
    }
    function refresh(next: string[]) {
      for (const domain of next) {
        if (SYNC_DOMAINS.includes(domain)) domains.add(domain);
      }
      if (domains.size === 0) return;
      clearTimeout(refreshTimer);
      refreshTimer = setTimeout(() => {
        const active = new Set(domains);
        domains.clear();
        callbacks.current.onRefresh?.(active);
      }, 500);
    }
    function loadRelease() {
      const sequence = ++releaseSequence;
      void api!.getRelease().then((info) => {
        if (live && sequence === releaseSequence) setRelease(info);
      }).catch(() => {});
    }
    loadRelease();

    const stop = subscribeEvents(api, {
      onEvent: (event) => {
        if (event.userId !== userId) return;
        switch (event.type) {
          case 'connected':
            void api.listPendingApprovals().then((requests) => requests.forEach(enqueue)).catch(() => {});
            if (!firstConnection) refresh(SYNC_DOMAINS);
            firstConnection = false;
            break;
          case 'sync.nudge':
            if (event.payload.sourceDeviceId !== deviceId && Array.isArray(event.payload.domains)) refresh(event.payload.domains);
            break;
          case 'device.approval.requested':
            enqueue(event.payload);
            break;
          case 'device.approval.resolved':
            resolved.add(event.payload.requestId);
            setApprovals((items) => items.filter((item) => item.requestId !== event.payload.requestId));
            break;
          case 'device.revoked':
            if (event.payload.revokedDeviceId === deviceId) callbacks.current.onLogout('revoked');
            else refresh(['devices']);
            break;
          case 'release.updated':
            loadRelease();
            break;
        }
      },
      onTerminal: (status, code) => {
        if (status === 401 || code === 1001) callbacks.current.onLogout('revoked');
      },
    });
    return () => {
      live = false;
      stop();
      clearTimeout(refreshTimer);
    };
  }, [api, deviceId, userId]);

  const approval = approvals[0];
  const releaseUrl = (() => {
    try {
      const url = new URL(release?.releasePageUrl ?? '');
      return url.protocol === 'https:' && !url.username && !url.password ? url.href : undefined;
    } catch { return undefined; }
  })();
  useEffect(() => {
    const update = () => setOnline(navigator.onLine);
    window.addEventListener('online', update);
    window.addEventListener('offline', update);
    return () => {
      window.removeEventListener('online', update);
      window.removeEventListener('offline', update);
    };
  }, []);
  const syncLabel = !online ? '当前离线' : {
    idle: '尚未同步',
    loading: '正在同步…',
    ready: '上次同步成功',
    failed: '同步未完成',
  }[syncStatus];

  return (
    <div class="app-shell">
      <aside class="sidebar" aria-label="主导航">
        <div class="brand-lockup">
          <div class="brand-seal" aria-hidden="true">
            <BrandMark idPrefix="shell-brand" />
          </div>
          <div class="brand-copy">
            <p class="brand-title">知序 ORIVA</p>
            <p class="brand-sub">{me?.instanceLabel || '私人时间秩序'}</p>
          </div>
        </div>

        <nav class="nav-list">
          {(showExtension ? [...NAV_ENTRIES, { path: '/extension', icon: 'plugins', label: '扩展' } as NavEntry] : NAV_ENTRIES).map((item) => {
            const active = currentPath === item.path;
            return (
              <a
                key={item.path}
                href={item.path}
                class={`nav-link${active ? ' is-active' : ''}`}
                aria-current={active ? 'page' : undefined}
                onClick={(evt) => {
                  evt.preventDefault();
                  navigateTo(item.path);
                }}
              >
                <span class="nav-icon" aria-hidden="true">
                  <NavIcon name={item.icon} />
                </span>
                <span>{item.label}</span>
                {item.path === '/plugins' && pluginUpdateCount > 0 && (
                  <span class="nav-badge" aria-label={`${pluginUpdateCount} 个扩展有新版本`}>
                    {pluginUpdateCount}
                  </span>
                )}
              </a>
            );
          })}
        </nav>

        <div class="sidebar-footer">
          {me && (
            <div class="profile-summary">
              <div class="profile-name">{me.accountMasked}</div>
              <div class="profile-meta">
                {me.deviceName || '当前浏览器'} · <span role="status">{syncLabel}</span>
              </div>
            </div>
          )}

          {release?.comparison === 'UPGRADE_REQUIRED' &&
            <p class="notice notice-brass">客户端需升级至 {release.minClientVersion}。</p>}
          {release?.comparison === 'UPDATE_AVAILABLE' && ignoredRelease !== release.recommendedClientVersion && (
            <div class="stack-sm">
              {releaseUrl ? <a href={releaseUrl} target="_blank" rel="noopener noreferrer">
                发现新版本 {release.recommendedClientVersion}</a> : <span>发现新版本 {release.recommendedClientVersion}</span>}
              <button type="button" class="btn btn-sm btn-ghost" onClick={() => {
                setIgnoredRelease(release.recommendedClientVersion);
                try { localStorage.setItem('oriva.ignored-release', release.recommendedClientVersion); } catch { /* Memory remains available. */ }
              }}>忽略此版本</button>
            </div>
          )}
          {release?.comparison === 'SERVER_BEHIND' && me?.userType === 'OWNER' &&
            <button type="button" class="btn btn-sm" onClick={() => navigateTo('/devices')}>前往设备管理升级服务端</button>}
          <a class={`nav-link${currentPath === '/recycle-bin' ? ' is-active' : ''}`} href="/recycle-bin"
            aria-current={currentPath === '/recycle-bin' ? 'page' : undefined} onClick={(event) => {
              event.preventDefault();
              navigateTo('/recycle-bin');
            }}>回收站</a>
          <div class="sidebar-actions">
            <button
              type="button"
              class="btn btn-sm"
              onClick={onToggleTheme}
              aria-pressed={theme === 'dark'}
            >
              {theme === 'dark' ? '宣纸浅色' : '夜墨深色'}
            </button>
            <button type="button" class="btn btn-sm btn-ghost" onClick={() => onLogout('user')}>
              退出登录
            </button>
          </div>
        </div>
      </aside>

      <main class="main-stage">{children}</main>

      {api && approval && <ApprovalDialog api={api} key={approval.requestId} request={approval}
        onClose={() => setApprovals((items) => items.filter((item) => item.requestId !== approval.requestId))} />}
      {toast && (
        <div class="toast-host" role="status" aria-live="polite">
          <div
            class={`toast-card${toast.tone === 'warn' ? ' is-warn' : toast.tone === 'error' ? ' is-error' : ''}`}
          >
            <span>{toast.text}</span>
            <button
              type="button"
              class="btn btn-sm btn-ghost"
              aria-label="关闭提示"
              onClick={onDismissToast}
            >
              ×
            </button>
          </div>
        </div>
      )}
    </div>
  );
}
