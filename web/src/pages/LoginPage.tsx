import { useState } from 'preact/hooks';
import type { ApiClient } from '../api/client';
import { ApiError } from '../api/client';
import { BrandMark } from '../components/Icons';
import type { InkThemeMode } from '../utils/session';
import { getOrCreateDeviceUid } from '../utils/session';

export interface LoginPageProps {
  api: ApiClient;
  theme: InkThemeMode;
  noticeMessage: string | null;
  onToggleTheme: () => void;
  onLoginSuccess: () => Promise<void>;
}

export function LoginPage({
  api,
  theme,
  noticeMessage,
  onToggleTheme,
  onLoginSuccess,
}: LoginPageProps) {
  const [account, setAccount] = useState('');
  const [password, setPassword] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [errorText, setErrorText] = useState<string | null>(null);
  const deviceUid = getOrCreateDeviceUid();

  async function handleSubmit(evt: Event) {
    evt.preventDefault();
    const trimmedAccount = account.trim();
    if (!trimmedAccount) {
      setErrorText('请输入手机号或邮箱账号');
      return;
    }
    if (!password) {
      setErrorText('请输入登录密码');
      return;
    }
    setSubmitting(true);
    setErrorText(null);
    try {
      await api.login(trimmedAccount, password);
      setPassword('');
      await onLoginSuccess();
    } catch (err) {
      if (err instanceof ApiError) {
        if (err.message.includes('15 分钟') || err.message.includes('尝试过多')) {
          setErrorText('尝试次数过多（15 分钟内最多 5 次），请 15 分钟后再试。');
        } else {
          setErrorText(err.message);
        }
      } else {
        setErrorText('登录失败，请稍后重试');
      }
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <div class="login-shell">
      <section class="login-sheet stack-lg" aria-labelledby="login-heading">
        <div class="login-top">
          <div class="brand-lockup">
            <div class="brand-seal brand-seal-lg" aria-hidden="true">
              <BrandMark idPrefix="login-brand" />
            </div>
            <div class="brand-copy">
              <h1 id="login-heading" class="login-brand-title">
                知序 ORIVA
              </h1>
              <p class="brand-sub">知你所想 · 序你所行</p>
            </div>
          </div>
          <button
            type="button"
            class="btn btn-sm btn-ghost"
            onClick={onToggleTheme}
            aria-pressed={theme === 'dark'}
          >
            {theme === 'dark' ? '宣纸浅色' : '夜墨深色'}
          </button>
        </div>

        {noticeMessage && (
          <div class="notice notice-brass" role="alert">
            <span>{noticeMessage}</span>
          </div>
        )}

        {errorText && (
          <div class="notice notice-crimson" role="alert">
            <span>{errorText}</span>
          </div>
        )}

        <form class="stack-md" onSubmit={handleSubmit}>
          <label class="field">
            <span class="field-label">账号</span>
            <input
              type="text"
              class="input"
              name="account"
              autoComplete="username"
              placeholder="手机号或邮箱"
              value={account}
              disabled={submitting}
              onInput={(evt) => setAccount((evt.currentTarget as HTMLInputElement).value)}
            />
          </label>

          <label class="field">
            <span class="field-label">密码</span>
            <input
              type="password"
              class="input"
              name="password"
              autoComplete="current-password"
              placeholder="请输入登录密码"
              value={password}
              disabled={submitting}
              onInput={(evt) => setPassword((evt.currentTarget as HTMLInputElement).value)}
            />
          </label>

          <button type="submit" class="btn btn-primary btn-block" disabled={submitting}>
            {submitting ? '正在登录…' : '进入知序'}
          </button>
        </form>

        <footer class="login-footnote">
          <p class="login-footnote-text">
            此浏览器的登录凭据仅存于当前标签页，关闭标签页或退出登录即自动清除。
          </p>
          <p class="login-footnote-code mono">会话编号 · {deviceUid}</p>
        </footer>
      </section>
    </div>
  );
}
