import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import type { ApiClient } from '../api/client';
import { ApiError, StaleSessionError } from '../api/client';
import type { DeviceItem, MeResponse } from '../types';
import { DeploymentWizard } from '../components/DeploymentWizard';
import { Dialog } from '../components/Dialog';
import { NavIcon } from '../components/Icons';
import { copyToClipboard } from '../utils/clipboard';
import {
  isLoopback, MAX_PHONE_ADDRESS_LENGTH, phoneConnectionLink, phoneConnectionOrigin, phoneInstanceLabel,
} from '../utils/connection';
import { formatDeviceLoginLocation, formatDevicePlatformLabel, formatLocalDeviceTime } from '../utils/format';
import { encodeQr, MAX_QR_BYTES, qrPath } from '../utils/qr';

export interface DevicesPageProps {
  revision?: number;
  api: ApiClient;
  me: MeResponse | null;
  onNotify: (text: string, tone?: 'ok' | 'warn' | 'error') => void;
  onLogout: (reason?: 'user' | 'revoked') => void;
}

export function DevicesPage({ revision = 0, api, me, onNotify, onLogout }: DevicesPageProps) {
  const [devices, setDevices] = useState<DeviceItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [errorText, setErrorText] = useState<string | null>(null);
  const [confirmUnbind, setConfirmUnbind] = useState<DeviceItem | null>(null);
  const [busyId, setBusyId] = useState<number | null>(null);
  const [wizardOpen, setWizardOpen] = useState(false);
  const [connectOpen, setConnectOpen] = useState(false);
  const [copyStatus, setCopyStatus] = useState('');
  const localBrowser = isLoopback(window.location.hostname);
  const initialOrigin = phoneConnectionOrigin(window.location.origin);
  const [address, setAddress] = useState(initialOrigin ?? '');
  const origin = phoneConnectionOrigin(address, window.location.protocol);
  const instanceLabel = me?.instanceLabel ? phoneInstanceLabel(me.instanceLabel) : null;
  const qr = useMemo(() => {
    if (!connectOpen || !origin) return null;
    const link = phoneConnectionLink(origin, me?.instanceLabel);
    // URLSearchParams serializes the whole link as ASCII.
    if (!link || link.length > MAX_QR_BYTES) return null;
    const matrix = encodeQr(link);
    return matrix && { size: matrix.length + 8, path: qrPath(matrix) };
  }, [connectOpen, origin, me?.instanceLabel]);
  const deviceName = (device: DeviceItem) => device.deviceName ||
    (device.platform === 'web' ? '浏览器' : device.platform === 'android' ? '安卓手机' : '设备');
  const primaryDevice = devices.find((d) => d.isPrimary);
  const canManageDevices = primaryDevice ? me?.deviceId === primaryDevice.id : devices.length <= 1;

  const loadSequence = useRef(0);

  async function loadDevices(silent = false) {
    const sequence = ++loadSequence.current;
    const gen = api.getSessionGeneration();
    const current = () => sequence === loadSequence.current && api.isGenerationCurrent(gen);
    if (!silent) {
      setLoading(true);
      setErrorText(null);
    }
    try {
      const list = await api.listDevices();
      if (!current()) return;
      setDevices(list);
    } catch (err) {
      if (!current() || silent || err instanceof StaleSessionError) return;
      if (err instanceof ApiError && !err.isUnauthorized) {
        setErrorText(err.message);
      }
    } finally {
      if (current()) {
        setLoading(false);
      }
    }
  }

  const lastRevision = useRef(revision);
  useEffect(() => {
    if (lastRevision.current === revision) return;
    lastRevision.current = revision;
    void loadDevices(true);
  }, [revision]);

  useEffect(() => {
    void loadDevices();
  }, []);

  async function handleSetPrimary(device: DeviceItem) {
    setBusyId(device.id);
    try {
      await api.setPrimaryDevice(device.id);
      onNotify(`已将「${deviceName(device)}」设为主设备`);
      await loadDevices();
    } catch (err) {
      if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
      }
    } finally {
      setBusyId(null);
    }
  }

  async function handleConfirmUnbind() {
    if (!confirmUnbind) return;
    const target = confirmUnbind;
    setBusyId(target.id);
    try {
      await api.unbindDevice(target.id);
      setConfirmUnbind(null);
      if (me?.deviceId && target.id === me.deviceId) {
        onNotify('已解绑当前浏览器，正在退出登录…', 'warn');
        onLogout('revoked');
        return;
      }
      onNotify(`已解绑设备「${deviceName(target)}」`);
      await loadDevices();
    } catch (err) {
      if (err instanceof ApiError && !err.isUnauthorized) {
        onNotify(err.message, 'error');
      }
    } finally {
      setBusyId(null);
    }
  }

  return (
    <div class="stack-lg">
      <header class="page-header">
        <div>
          <p class="eyebrow">账号与多端</p>
          <h1 class="page-title">设备管理</h1>
          <p class="page-subtitle">
            查看已关联的手机与浏览器设备，支持切换主设备或解绑闲置设备。
          </p>
        </div>
        <div class="header-actions">
          <button type="button" class="btn" onClick={() => setWizardOpen(true)}>部署与域名迁移</button>
          <button type="button" class="btn" onClick={() => void loadDevices()} disabled={loading}>
            刷新设备
          </button>
        </div>
      </header>

      {errorText && (
        <div class="notice notice-crimson" role="alert">
          <span>{errorText}</span>
        </div>
      )}

      <section class="paper-card connect-card row-between">
        <div class="row-wrap">
          <span class="store-icon" aria-hidden="true"><NavIcon name="devices" /></span>
          <div class="stack-sm">
            <h2 class="section-title">连接手机</h2>
            <p class="muted">用手机知序连接{instanceLabel ? `「${instanceLabel}」` : '当前空间'}。</p>
          </div>
        </div>
        <button type="button" class="btn btn-primary" onClick={() => {
          setCopyStatus('');
          setConnectOpen(true);
        }}>
          获取接入二维码
        </button>
      </section>

      {wizardOpen && <DeploymentWizard api={api} owner={me?.userType === 'OWNER'} onClose={() => setWizardOpen(false)} />}
      {connectOpen && (
        <Dialog title="扫码接入" titleId="connect-title" onClose={() => setConnectOpen(false)}>
          <p>打开手机知序「设置 › 后端连接」，扫码或输入地址，再用当前网页账号登录即可同步。</p>
          {localBrowser && (
            <p class="notice notice-brass" role="note">
              手机无法访问此网页使用的本机地址。让手机和电脑连接同一网络，填入电脑的局域网 IP 和服务端口。
            </p>
          )}
          <label class="field">
            <span class="field-label">服务器地址</span>
            <input class="input" type="text" value={address} placeholder="192.168.1.5:18080"
              maxLength={MAX_PHONE_ADDRESS_LENGTH} autoComplete="off" spellcheck={false}
              onInput={(event) => {
                setAddress(event.currentTarget.value);
                setCopyStatus('');
              }} />
          </label>
          {address.trim() && !origin && (
            <p class="notice notice-brass" role="status">请输入局域网地址或 HTTPS 地址，例如 192.168.1.5:18080。</p>
          )}
          {qr && (
            <svg class="connection-qr" role="img" aria-label="手机接入二维码"
              viewBox={`0 0 ${qr.size} ${qr.size}`} shape-rendering="crispEdges">
              <rect width={qr.size} height={qr.size} fill="white" />
              <path d={qr.path} fill="black" />
            </svg>
          )}
          {origin && !qr && <p role="status">地址或空间名无法生成二维码，请在手机上输入服务器地址。</p>}
          <div class="row-wrap">
            <button type="button" class="btn btn-primary" disabled={!origin} onClick={async () => {
              if (!origin) return;
              setCopyStatus(await copyToClipboard(origin)
                ? '已复制服务器地址' : '复制失败，请选中服务器地址手动复制');
            }}>复制地址</button>
            <button type="button" class="btn" onClick={() => setConnectOpen(false)}>关闭</button>
          </div>
          <p class="dialog-status" role="status">{copyStatus}</p>
        </Dialog>
      )}

      {!canManageDevices && (
        <p class="notice notice-brass" role="note">
          {primaryDevice
            ? `当前账号主设备为「${deviceName(primaryDevice)}」，仅主设备可执行解绑或切换主设备操作；如需退出当前浏览器，请使用左下角「退出登录」。`
            : '账号主设备状态异常，请先通过管理员恢复主设备权限'}
        </p>
      )}

      {loading ? (
        <div class="paper-card muted">正在加载已绑定设备…</div>
      ) : devices.length === 0 ? (
        <div class="paper-card empty-state">暂无已绑定设备记录。</div>
      ) : (
        <div class="ledger-list">
          {devices.map((dev) => {
            const isCurrent = me?.deviceId === dev.id;
            const isWeb = dev.deviceUid.startsWith('web-') || dev.platform === 'web';
            const platformTag = isWeb ? '网页端' : formatDevicePlatformLabel(dev.platform);
            const loginPlace = formatDeviceLoginLocation(dev.lastLoginIp, dev.lastLoginLocation);
            return (
              <article key={dev.id} class="ledger-item">
                <div class="ledger-body">
                  <div class="row-wrap">
                    <span class={`tag ${dev.isPrimary ? 'tag-vermilion' : 'tag-brass'}`}>
                      {dev.isPrimary ? '主设备' : platformTag}
                    </span>
                    <h2 class="ledger-title">{deviceName(dev)}</h2>
                    {isCurrent && <span class="tag tag-indigo">当前设备</span>}
                    {dev.keyBound !== undefined && <span class="tag tag-stone">
                      {dev.keyBound ? '已绑定设备密钥' : '未绑定设备密钥'}
                    </span>}
                    <span class={`tag ${dev.online ? 'tag-jade' : 'tag-stone'}`}>
                      {dev.online ? '在线' : '离线'}
                    </span>
                  </div>
                  <div class="ledger-meta">
                    最近在线 {formatLocalDeviceTime(dev.lastOnlineAt)}
                  </div>
                  {dev.lastLoginAt && <div class="ledger-meta">
                    最近登录 {formatLocalDeviceTime(dev.lastLoginAt)}
                    {loginPlace && ` · ${loginPlace}`}
                  </div>}
                </div>
                {canManageDevices && (
                  <div class="row-wrap">
                    {!dev.isPrimary && (
                      <button
                        type="button"
                        class="btn btn-sm"
                        disabled={busyId === dev.id}
                        onClick={() => void handleSetPrimary(dev)}
                      >
                        设为主设备
                      </button>
                    )}
                    {dev.isPrimary && devices.length > 1 ? (
                      <span class="ledger-meta">转移主设备后可解绑</span>
                    ) : (
                      <button
                        type="button"
                        class="btn btn-sm btn-danger"
                        disabled={busyId === dev.id}
                        onClick={() => setConfirmUnbind(dev)}
                      >
                        解绑
                      </button>
                    )}
                  </div>
                )}
              </article>
            );
          })}
        </div>
      )}

      {canManageDevices && confirmUnbind
        && devices.some((device) => device.id === confirmUnbind.id && (!device.isPrimary || devices.length === 1)) && (
        <div class="modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="unbind-title">
          <div class="modal-panel stack-md">
            <h2 id="unbind-title" class="section-title">
              确认解绑设备「{deviceName(confirmUnbind)}」？
            </h2>
            <p class="muted">
              {me?.deviceId === confirmUnbind.id
                ? '解绑后将退出当前浏览器。'
                : '解绑后，该设备需重新登录才能同步此空间的数据。'}
            </p>
            <div class="row-wrap">
              <button
                type="button"
                class="btn btn-danger"
                disabled={busyId === confirmUnbind.id}
                onClick={() => void handleConfirmUnbind()}
              >
                确认解绑
              </button>
              <button
                type="button"
                class="btn btn-ghost"
                onClick={() => setConfirmUnbind(null)}
              >
                取消
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
