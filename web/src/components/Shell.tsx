import type { ComponentChildren } from 'preact';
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
  { path: '/plugins', icon: 'plugins', label: '插件站' },
];

export interface ShellProps {
  currentPath: PortalRoute;
  me: MeResponse | null;
  theme: InkThemeMode;
  toast: ToastMessage | null;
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
  onDismissToast,
  onToggleTheme,
  onLogout,
  children,
}: ShellProps) {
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
          {NAV_ENTRIES.map((item) => {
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
              </a>
            );
          })}
        </nav>

        <div class="sidebar-footer">
          {me && (
            <div class="profile-summary">
              <div class="profile-name">{me.accountMasked}</div>
              <div class="profile-meta">
                {me.deviceName || '当前浏览器'} · {me.deploymentEnabled ? '私有实例' : '个人空间'} · 已同步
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
