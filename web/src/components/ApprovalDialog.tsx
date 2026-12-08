import { useEffect, useState } from 'preact/hooks';
import { ApiError, type ApiClient } from '../api/client';
import type { ApprovalRequest } from '../types';
import { formatDeviceLoginLocation, formatDevicePlatformLabel, formatLocalDeviceTime } from '../utils/format';
import { Dialog } from './Dialog';

export function ApprovalDialog({ api, request, onClose }: {
  api: ApiClient;
  request: ApprovalRequest;
  onClose: () => void;
}) {
  const [code, setCode] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    const expires = Date.parse(request.expiresAt);
    const timer = setTimeout(onClose, Math.max(0, expires - Date.now()));
    return () => clearTimeout(timer);
  }, [request.expiresAt, onClose]);

  const matches = /^[0-9]{6}$/.test(code) && code === request.verificationCode;

  async function decide(decision: 'APPROVE' | 'DENY') {
    if (busy || (decision === 'APPROVE' && !matches)) return;
    setBusy(true);
    setError('');
    try {
      await api.decideApproval(request.requestId, decision, request.decisionNonce, decision === 'APPROVE' ? code : undefined);
      onClose();
    } catch (failure) {
      if (failure instanceof ApiError && failure.code === 1005) onClose();
      else setError(failure instanceof ApiError ? failure.message : '提交失败，请重试');
    } finally {
      setBusy(false);
    }
  }

  const locationText = formatDeviceLoginLocation(request.ip, request.coarseLocation);

  return <Dialog title="新设备登录确认" titleId="device-approval-title" onClose={onClose}>
    <dl class="stack-sm approval-details">
      <div><dt>设备</dt><dd>{request.newDeviceName} · {formatDevicePlatformLabel(request.platform)}</dd></div>
      <div><dt>登录时间</dt><dd>{formatLocalDeviceTime(request.loginAt)}</dd></div>
      <div><dt>登录位置</dt><dd>{locationText || '未知'}</dd></div>
    </dl>
    <label class="field">
      <span class="field-label">输入新设备显示的六位核对码</span>
      <input class="input mono approval-code-input" maxLength={6} inputMode="numeric" autoComplete="off" value={code}
        disabled={busy} onInput={(event) => setCode(event.currentTarget.value)} />
    </label>
    {code.length === 6 && code !== request.verificationCode && <p class="muted">核对码不匹配</p>}
    {error && <p role="alert">{error}</p>}
    <div class="row-wrap">
      <button class="btn btn-primary" type="button" disabled={busy || !matches}
        onClick={() => void decide('APPROVE')}>允许</button>
      <button class="btn btn-danger" type="button" disabled={busy} onClick={() => void decide('DENY')}>拒绝</button>
    </div>
  </Dialog>;
}
