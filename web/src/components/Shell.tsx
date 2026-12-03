import type { ComponentChildren } from 'preact';
import { useEffect, useState } from 'preact/hooks';
import type { SyncStatus } from '../api/client';
import type { MeResponse, ToastMessage } from '../types';
import type { InkThemeMode } from '../utils/session';
import { navigateTo, type PortalRoute } from '../utils/router';
import { BrandMark, NavIcon, type NavIconName } from './Icons';

interface NavEntry {
  path: PortalRoute;
  icon: NavIconName;
  label: string;
}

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
  currentPath: PortalRoute;
  me: MeResponse | null;
  theme: InkThemeMode;
  toast: ToastMessage | null;
  syncStatus?: SyncStatus;
  showExtension?: boolean;
  pluginUpdateCount?: number;
  onDismissToast: () => void;
  onToggleTheme: () => void;
  onLogout: () => void;
  children: ComponentChildren;
}

export function Shell({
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

          <div class="sidebar-actions">
            <button
              type="button"
              class="btn btn-sm"
              onClick={onToggleTheme}
              aria-pressed={theme === 'dark'}
            >
              {theme === 'dark' ? '宣纸浅色' : '夜墨深色'}
            </button>
            <button type="button" class="btn btn-sm btn-ghost" onClick={onLogout}>
              退出登录
            </button>
          </div>
        </div>
      </aside>

      <main class="main-stage">{children}</main>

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
