import { useEffect, useRef, useState } from 'preact/hooks';
import { ApiError, type ApiClient } from '../api/client';
import { subscribeEvents } from '../api/sse';
import type { ApprovalStatus } from '../types';
import { copyToClipboard } from '../utils/clipboard';

export interface PendingLoginData {
  requestId: string;
  token: string;
  verificationCode: string;
  expiresAt: string;
  methods: readonly string[];
  onlineTrustedDeviceCount: number;
}

export function PendingLogin({ api, pending, onSuccess, onEnd }: {
  api: ApiClient;
  pending: PendingLoginData;
  onSuccess: () => Promise<void>;
  onEnd: (message?: string) => void;
}) {
  const { requestId, token, verificationCode, methods } = pending;
  const [code, setCode] = useState('');
  const [status, setStatus] = useState('');
  const [online, setOnline] = useState(pending.onlineTrustedDeviceCount);
  const [busy, setBusy] = useState(false);
  const [resendAt, setResendAt] = useState(0);
  const [now, setNow] = useState(Date.now);
  const action = useRef<AbortController>();
  const claimed = useRef(false);
  const resolve = useRef<(status: ApprovalStatus) => void>();
  const callbacks = useRef({ onSuccess, onEnd });
  callbacks.current = { onSuccess, onEnd };

  useEffect(() => {
    const controller = new AbortController();
    action.current = controller;
    let pollTimer: ReturnType<typeof setTimeout>;
    let polling = false;
    let terminal = false;
    const finish = (message: string) => {
      terminal = true;
      callbacks.current.onEnd(message);
    };

    resolve.current = (next) => {
      if (terminal || controller.signal.aborted || claimed.current || next === 'PENDING') return;
      if (next !== 'APPROVED') {
        finish(next === 'DENIED' ? '新设备登录已被拒绝' : '登录确认已过期，请重新登录');
        return;
      }
      claimed.current = true;
      setBusy(true);
      void api.claimApproval(requestId, token, controller.signal).then(
        () => { if (!controller.signal.aborted) void callbacks.current.onSuccess(); },
        () => { if (!controller.signal.aborted) finish('无法领取登录会话，请重新登录'); },
      );
    };

    async function poll() {
      if (polling || terminal || controller.signal.aborted || claimed.current) return;
      clearTimeout(pollTimer);
      polling = true;
      try {
        const result = await api.pollApproval(requestId, token, controller.signal);
        if (controller.signal.aborted || result.requestId !== requestId) return;
        setOnline(result.onlineTrustedDeviceCount);
        resolve.current?.(result.status);
      } catch (error) {
        if (!claimed.current && !controller.signal.aborted && error instanceof ApiError &&
            (error.isUnauthorized || error.code === 1005)) {
          finish('登录确认已拒绝或已过期，请重新登录');
        }
      } finally {
        polling = false;
        if (!terminal && !controller.signal.aborted && !claimed.current) {
          pollTimer = setTimeout(() => void poll(), 3000);
        }
      }
    }

    const stop = subscribeEvents(api, {
      pendingToken: token,
      onEvent: ({ type, payload }) => {
        if (type === 'device.approval.resolved' && payload.requestId === requestId) resolve.current?.(payload.status);
      },
      // An approval can resolve before this stream connects. The status API can still confirm it.
      onTerminal: () => void poll(),
    });
    void poll();
    const tick = setInterval(() => setNow(Date.now()), 1000);
    const expire = setTimeout(() => {
      if (!claimed.current) finish('登录确认已过期，请重新登录');
    }, Math.max(0, Date.parse(pending.expiresAt) - Date.now()));

    return () => {
      action.current = undefined;
      resolve.current = undefined;
      controller.abort();
      stop();
      clearInterval(tick);
      clearTimeout(expire);
      clearTimeout(pollTimer);
    };
  }, [api, pending, requestId, token]);

  async function otp(verify: boolean) {
    if (busy || claimed.current) return;
    const current = action.current;
    setBusy(true);
    setStatus('');
    try {
      if (verify) {
        const result = await api.verifyApprovalCode(requestId, token, code);
        if (!current?.signal.aborted && result.requestId === requestId) resolve.current?.(result.status);
      } else {
        const result = await api.sendApprovalCode(requestId, token);
        if (current?.signal.aborted) return;
        setResendAt(Date.now() + result.cooldownSec * 1000);
        setStatus(`验证码已发送至 ${result.maskedTarget}`);
      }
    } catch (error) {
      if (!current?.signal.aborted) setStatus(error instanceof ApiError ? error.message : '验证码请求失败，请稍后重试');
    } finally {
      if (!current?.signal.aborted && !claimed.current) setBusy(false);
    }
  }

  const posix = `sh deploy/approve-login.sh ${requestId} ${verificationCode}`;
  const powershell = `powershell -ExecutionPolicy Bypass -File .\\deploy\\approve-login.ps1 ${requestId} ${verificationCode}`;
  return (
    <section class="stack-md" aria-labelledby="pending-login-title">
      <h2 class="section-title" id="pending-login-title">等待新设备登录确认</h2>
      <p>请在已绑定设备上核对下面的六位数字并批准登录。</p>
      <strong class="approval-code mono">{verificationCode}</strong>
      <p class="muted">在线受信任设备 {online} · 剩余 {Math.max(0, Math.ceil((Date.parse(pending.expiresAt) - now) / 1000))} 秒</p>
      {methods.includes('ACCOUNT_OTP') && (
        <div class="stack-sm">
          <button type="button" class="btn" disabled={busy || now < resendAt} onClick={() => void otp(false)}>
            发送账号验证码
          </button>
          <label class="field">
            <span class="field-label">账号验证码</span>
            <input class="input" inputMode="numeric" autoComplete="one-time-code" maxLength={6} value={code}
              onInput={(event) => setCode(event.currentTarget.value)} />
          </label>
          <button type="button" class="btn btn-primary" disabled={busy || !/^[0-9]{6}$/.test(code)}
            onClick={() => void otp(true)}>验证账号验证码</button>
        </div>
      )}
      {methods.includes('ADMIN_CONSOLE') && (
        <details class="stack-sm">
          <summary>通过服务器控制台放行</summary>
          <p>在自建服务器的项目目录运行适合宿主机的命令。</p>
          {[posix, powershell].map((command, index) => (
            <div key={command} class="stack-sm">
              <pre class="command-snippet">{command}</pre>
              <button type="button" class="btn btn-sm" onClick={async () => {
                setStatus(await copyToClipboard(command) ? '已复制命令' : '请选中命令手动复制');
              }}>{index === 0 ? '复制 POSIX 命令' : '复制 PowerShell 命令'}</button>
            </div>
          ))}
        </details>
      )}
      {status ? <p role="status">{status}</p> : null}
      <button type="button" class="btn btn-ghost" onClick={() => onEnd()}>取消登录</button>
    </section>
  );
}
