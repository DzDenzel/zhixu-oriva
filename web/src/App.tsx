import type { SyncStatus } from './api/client';
import { useCallback, useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { createApiClient, type ApiClient } from './api/client';
import { Shell } from './components/Shell';
import { DevicesPage } from './pages/DevicesPage';
import { ExtensionPage } from './pages/ExtensionPage';
import { JournalPage } from './pages/JournalPage';
import { LoginPage } from './pages/LoginPage';
import { PlansPage } from './pages/PlansPage';
import { PluginsPage } from './pages/PluginsPage';
import { RecycleBinPage } from './pages/RecycleBinPage';
import { RhythmPage } from './pages/RhythmPage';
import { SchedulesPage } from './pages/SchedulesPage';
import { TodayPage } from './pages/TodayPage';
import { declaresSlot, PluginContext } from './plugins/PluginSlot';
import { PluginSession } from './plugins/session';
import { countPendingPluginUpdates } from './plugins/updates';
import type { MeResponse, ToastMessage } from './types';
import { navigateTo, resolveRoute, type PortalRoute } from './utils/router';
import {
  applyThemeToDocument,
  readInitialTheme,
  saveTheme,
  type InkThemeMode,
} from './utils/session';

export interface AppProps {
  apiClient?: ApiClient;
  initialPath?: string;
}

export function App({ apiClient, initialPath }: AppProps) {
  const [revisions, setRevisions] = useState<Record<string, number>>({});
  const [pathname, setPathname] = useState<string>(
    () => initialPath ?? (typeof window !== 'undefined' ? window.location.pathname : '/'),
  );
  const [syncStatus, setSyncStatus] = useState<SyncStatus>('idle');
  const [theme, setTheme] = useState<InkThemeMode>(() => readInitialTheme());
  const [me, setMe] = useState<MeResponse | null>(null);
  const [bootstrapping, setBootstrapping] = useState<boolean>(true);
  const [loginNotice, setLoginNotice] = useState<string | null>(null);
  const [toast, setToast] = useState<ToastMessage | null>(null);
  const [draft, setDraft] = useState<{ title: string } | null>(null);
  const [pluginState, setPluginState] = useState<PluginSession['state'] | null>(null);
  const toastCounter = useRef(0);
  const toastTimer = useRef<number | null>(null);

  const notify = useCallback((text: string, tone: 'ok' | 'warn' | 'error' = 'ok') => {
    toastCounter.current += 1;
    setToast({ id: toastCounter.current, text, tone });
    if (toastTimer.current !== null) {
      window.clearTimeout(toastTimer.current);
    }
    toastTimer.current = window.setTimeout(() => {
      setToast(null);
    }, 3200);
  }, []);

  const handleUnauthorized = useCallback((reason: string) => {
    setMe(null);
    setSyncStatus('idle');
    setBootstrapping(false);
    setLoginNotice(reason || '登录会话已过期，请重新登录');
    navigateTo('/login', true);
  }, []);

  const api = useMemo(
    () => apiClient ?? createApiClient({ onUnauthorized: handleUnauthorized, onSyncStatus: setSyncStatus }),
    [apiClient, handleUnauthorized],
  );

  useEffect(() => {
    applyThemeToDocument(theme);
    saveTheme(theme);
  }, [theme]);

  useEffect(() => {
    const onPopState = () => {
      setPathname(window.location.pathname);
    };
    window.addEventListener('popstate', onPopState);
    return () => window.removeEventListener('popstate', onPopState);
  }, []);

  const hydrateSession = useCallback(async (): Promise<boolean> => {
    const gen = api.getSessionGeneration();
    if (!api.getToken()) {
      setMe(null);
      setBootstrapping(false);
      return false;
    }
    try {
      const profile = await api.getMe();
      if (!api.isGenerationCurrent(gen)) return false;
      setMe(profile);
      setLoginNotice(null);
      setBootstrapping(false);
      return true;
    } catch {
      if (api.isGenerationCurrent(gen)) {
        setMe(null);
        setBootstrapping(false);
      }
      return false;
    }
  }, [api]);

  useEffect(() => {
    void hydrateSession();
  }, [hydrateSession]);

  const resolved = resolveRoute(pathname);
  const authenticated = Boolean(api.getToken() && me);
  const generation = api.getSessionGeneration();
  const pluginSession = useMemo(() => authenticated ? new PluginSession(api, setPluginState) : null,
    [api, authenticated, generation]);
  useEffect(() => {
    setPluginState(null);
    setDraft(null);
    if (!pluginSession) return;
    const sync = () => { void pluginSession.refresh().catch(() => {}); };
    const onVisible = () => { if (document.visibilityState === 'visible') sync(); };
    sync();
    const timer = window.setInterval(onVisible, 60_000);
    document.addEventListener('visibilitychange', onVisible);
    window.addEventListener('online', sync);
    return () => {
      pluginSession.stop();
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisible);
      window.removeEventListener('online', sync);
    };
  }, [pluginSession]);
  useEffect(() => {
    if (!me || !authenticated) return;
    let active = true;
    void api.ensureDeviceKey?.(me).then((bound) => {
      if (active && bound) setRevisions((previous) => ({ ...previous, devices: (previous.devices ?? 0) + 1 }));
    });
    return () => { active = false; };
  }, [api, me, generation, authenticated]);

  function refreshDomains(domains: ReadonlySet<string>) {
    setRevisions((previous) => {
      const next = { ...previous };
      for (const domain of domains) next[domain] = (next[domain] ?? 0) + 1;
      return next;
    });
    if (domains.has('plugins')) void pluginSession?.refresh().catch(() => {});
  }
  const timelineRevision = (revisions.plans ?? 0) + (revisions.schedules ?? 0) + (revisions.journals ?? 0);
  const dismissDraft = useCallback(() => setDraft(null), []);
  const openDraft = useCallback((title: string) => {
    setDraft({ title });
    navigateTo('/plans');
  }, []);

  useEffect(() => {
    if (bootstrapping) return;
    if (resolved.kind === 'known') {
      if (resolved.path === '/') {
        navigateTo(authenticated ? '/today' : '/login', true);
      } else if (resolved.path === '/login' && authenticated) {
        navigateTo('/today', true);
      } else if (resolved.path !== '/login' && !authenticated) {
        navigateTo('/login', true);
      }
    }
  }, [bootstrapping, resolved, authenticated]);

  function handleToggleTheme() {
    setTheme((prev) => (prev === 'dark' ? 'light' : 'dark'));
  }

  function handleLogout(reason: 'user' | 'revoked' = 'user') {
    const result = api.clearSession(reason === 'revoked' ? { revoked: true } : undefined);
    setSyncStatus('idle');
    setMe(null);
    setLoginNotice(
      result.storageCleared
        ? '您已安全退出当前浏览器会话。'
        : result.durableRevocationPersisted
          ? '已退出登录。浏览器限制了清理操作，请关闭本标签页。'
          : result.revocationPersisted
            ? '当前页面已退出登录。请立即关闭本标签页，确保退出生效。'
            : '浏览器限制了退出操作，请立即关闭当前标签页或浏览器窗口。',
    );
    navigateTo('/login', true);
  }

  if (bootstrapping) {
    return (
      <div class="login-shell">
        <div class="paper-card">正在载入知序…</div>
      </div>
    );
  }

  if (resolved.kind === 'unknown') {
    return (
      <div class="login-shell">
        <section class="login-sheet stack-md">
          <span class="tag tag-brass">未找到页面</span>
          <h1 class="page-title">页面不存在</h1>
          <p class="muted">
            路径 <span class="mono">{resolved.rawPath}</span> 暂不可访问，请返回首页继续浏览。
          </p>
          <button
            type="button"
            class="btn btn-primary"
            onClick={() => navigateTo(authenticated ? '/today' : '/login', true)}
          >
            {authenticated ? '返回今日总览' : '前往登录'}
          </button>
        </section>
      </div>
    );
  }

  if (resolved.path === '/login' || !authenticated) {
    return (
      <LoginPage
        api={api}
        theme={theme}
        noticeMessage={loginNotice}
        onToggleTheme={handleToggleTheme}
        onLoginSuccess={async () => {
          const loginGen = api.getSessionGeneration();
          const hydrated = await hydrateSession();
          if (hydrated && api.isGenerationCurrent(loginGen)) {
            navigateTo('/today', true);
          }
        }}
      />
    );
  }

  const activeRoute: PortalRoute = resolved.path === '/' ? '/today' : resolved.path;
  const currentPluginState = pluginState === pluginSession?.state ? pluginState : null;
  const activePlugins = currentPluginState?.active ?? [];
  const showExtension = activePlugins.some(plugin => declaresSlot(plugin, 'nav.extension'));
  const pluginUpdateCount = currentPluginState
    ? countPendingPluginUpdates(currentPluginState.installs, currentPluginState.catalog, currentPluginState.unavailable)
    : 0;

  return (
    <PluginContext.Provider value={pluginSession ? {
      session: pluginSession, active: activePlugins, revision: currentPluginState?.revision ?? 0, draftPlan: openDraft, notify,
    } : null}>
    <Shell
      key={generation}
      api={api}
      onRefresh={refreshDomains}
      currentPath={activeRoute}
      me={me}
      theme={theme}
      toast={toast}
      syncStatus={syncStatus}
      showExtension={showExtension}
      pluginUpdateCount={pluginUpdateCount}
      onDismissToast={() => setToast(null)}
      onToggleTheme={handleToggleTheme}
      onLogout={handleLogout}
    >
      {activeRoute === '/today' && <TodayPage api={api} me={me} revision={timelineRevision} />}
      {activeRoute === '/plans' && <PlansPage api={api} onNotify={notify} revision={revisions.plans} draft={draft} onDraftOpened={dismissDraft} />}
      {activeRoute === '/schedules' && <SchedulesPage api={api} onNotify={notify} revision={(revisions.schedules ?? 0) + (revisions.plans ?? 0)} />}
      {activeRoute === '/rhythm' && <RhythmPage api={api} onNotify={notify} revision={timelineRevision} />}
      {activeRoute === '/journal' && <JournalPage api={api} onNotify={notify} revision={revisions.journals} />}
      {activeRoute === '/devices' && (
        <DevicesPage api={api} me={me} onNotify={notify} onLogout={handleLogout} revision={revisions.devices} />
      )}
      {activeRoute === '/recycle-bin' && <RecycleBinPage api={api} revision={revisions.recycle_bin} />}
      {activeRoute === '/plugins' && <PluginsPage session={pluginSession} state={currentPluginState} onNotify={notify} />}
      {activeRoute === '/extension' && <ExtensionPage />}
    </Shell>
    </PluginContext.Provider>
  );
}
