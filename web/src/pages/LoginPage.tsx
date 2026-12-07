import { useState } from 'preact/hooks';
import type { ApiClient } from '../api/client';
import { ApiError } from '../api/client';
import { PendingLogin, type PendingLoginData } from '../components/PendingLogin';
import { BrandMark } from '../components/Icons';
import type { InkThemeMode } from '../utils/session';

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
  const [showPassword, setShowPassword] = useState(false);
  const [pending, setPending] = useState<PendingLoginData | null>(null);
  const [register, setRegister] = useState(false);
  const [registrationCode, setRegistrationCode] = useState('');
  const [registrationNotice, setRegistrationNotice] = useState('');

  async function handleSubmit(evt?: Event, guest = false) {
    evt?.preventDefault();
    setShowPassword(false);
    if (submitting) return;
    const trimmedAccount = account.trim();
    if (!guest && !trimmedAccount) {
      setErrorText('请输入手机号或邮箱账号');
      return;
    }
    if (!guest && !password) {
      setErrorText('请输入登录密码');
      return;
    }
    setSubmitting(true);
    setErrorText(null);
    try {
      const result = guest ? await api.loginGuest()
        : register ? await api.register(trimmedAccount, password, registrationCode)
          : await api.login(trimmedAccount, password);
      setPassword('');
      setRegistrationCode('');
      if (result?.approvalStatus === 'PENDING_APPROVAL') {
        const { approvalRequestId, pendingToken, verificationCode, expiresAt } = result;
        if (!approvalRequestId || approvalRequestId.length !== 36 || !/^apr_[0-9a-f]{32}$/.test(approvalRequestId) ||
            !pendingToken || !verificationCode || verificationCode.length !== 6 || !/^[0-9]{6}$/.test(verificationCode) ||
            !expiresAt || !Number.isFinite(Date.parse(expiresAt))) {
          throw new ApiError(1002, '服务端返回的登录确认信息无效');
        }
        setPending({
          requestId: approvalRequestId, token: pendingToken, verificationCode, expiresAt,
          methods: result.fallbackMethods ?? [], onlineTrustedDeviceCount: result.onlineTrustedDeviceCount ?? 0,
        });
      } else {
        await onLoginSuccess();
      }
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

        {pending ? <PendingLogin api={api} pending={pending} onSuccess={async () => {
          setPending(null);
          await onLoginSuccess();
        }} onEnd={(message) => {
          setPending(null);
          setErrorText(message ?? null);
        }} /> : <form class="stack-md" onSubmit={handleSubmit}>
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

          <div class="field">
            <label class="field-label" for="login-password">密码</label>
            <div class="password-field">
              <input
                id="login-password"
                type={showPassword ? 'text' : 'password'}
                class="input"
                name="password"
                autoComplete="current-password"
                placeholder="请输入登录密码"
                value={password}
                disabled={submitting}
                onInput={(evt) => setPassword((evt.currentTarget as HTMLInputElement).value)}
              />
              <button type="button" class="password-toggle" aria-controls="login-password"
                aria-label={showPassword ? '隐藏密码' : '显示密码'}
                disabled={submitting}
                onClick={() => setShowPassword(!showPassword)}>
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"
                  stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M2 12s3.5-6 10-6 10 6 10 6-3.5 6-10 6S2 12 2 12Z" />
                  <circle cx="12" cy="12" r="2.5" />
                  {showPassword && <path d="m4 4 16 16" />}
                </svg>
              </button>
            </div>
          </div>

          {register && <div class="stack-sm">
            <label class="field">
              <span class="field-label">注册验证码</span>
              <input class="input" inputMode="numeric" autoComplete="one-time-code" value={registrationCode}
                onInput={(event) => setRegistrationCode(event.currentTarget.value)} required />
            </label>
            <button type="button" class="btn" disabled={submitting || !account.trim()} onClick={async () => {
              setSubmitting(true);
              setErrorText(null);
              try {
                await api.sendRegistrationCode(account);
                setRegistrationNotice('注册验证码已发送');
              } catch (error) {
                setErrorText(error instanceof ApiError ? error.message : '验证码发送失败');
              } finally {
                setSubmitting(false);
              }
            }}>发送注册验证码</button>
            <p role="status">{registrationNotice}</p>
          </div>}
          <button type="submit" class="btn btn-primary btn-block" disabled={submitting}>
            {submitting ? '正在提交…' : register ? '注册并登录' : '进入知序'}
          </button>
          <div class="row-wrap">
            <button type="button" class="btn btn-ghost" disabled={submitting} onClick={() => {
              setErrorText(null);
              setRegistrationNotice('');
              setRegister(!register);
            }}>{register ? '返回账号登录' : '注册账号'}</button>
            {!register && <button type="button" class="btn btn-ghost" disabled={submitting}
              onClick={() => void handleSubmit(undefined, true)}>以游客身份登录</button>}
          </div>
        </form>}

        <footer class="login-footnote">
          <p class="login-footnote-text">
            此浏览器的登录凭据仅存于当前标签页，关闭标签页或退出登录即自动清除。
          </p>
        </footer>
      </section>
    </div>
  );
}
