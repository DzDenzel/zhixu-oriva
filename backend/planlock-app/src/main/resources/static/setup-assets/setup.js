'use strict';

const form = document.getElementById('setup-form');
const setupTokenInput = document.getElementById('setupToken');
const instanceLabelInput = document.getElementById('instanceLabel');
const accountInput = document.getElementById('account');
const address = document.getElementById('accessUrl');
const lanWarning = document.getElementById('lan-warning');
const passwordInput = document.getElementById('password');
const confirmPasswordInput = document.getElementById('confirmPassword');
const message = document.getElementById('message');
const submitButton = document.getElementById('submit');

address.value = location.origin;
submitButton.disabled = false;

function isLoopbackAddress(raw) {
  if (!raw || !raw.trim()) return false;
  try {
    const parsed = new URL(raw.trim());
    const host = (parsed.hostname || '').toLowerCase();
    return host === 'localhost'
      || host === '127.0.0.1'
      || host.startsWith('127.')
      || host === '0.0.0.0'
      || host === '[::1]'
      || host === '::1';
  } catch (_) {
    return /^https?:\/\/(localhost|127\.\d+\.\d+\.\d+|0\.0\.0\.0|\[::1\])(?::\d+)?(?:\/|$)/i.test(raw.trim());
  }
}

function updateAccessUrlWarning() {
  if (!lanWarning) return;
  lanWarning.hidden = !isLoopbackAddress(address.value);
}

updateAccessUrlWarning();
address.addEventListener('input', updateAccessUrlWarning);
address.addEventListener('change', updateAccessUrlWarning);

function resetVisibilityToggles() {
  document.querySelectorAll('.toggle-visibility').forEach((btn) => {
    const targetId = btn.getAttribute('data-target');
    const target = targetId ? document.getElementById(targetId) : null;
    if (target) target.type = 'password';
    btn.setAttribute('aria-pressed', 'false');
    btn.setAttribute('aria-label', btn.getAttribute('data-show-label') || '显示密码');
    btn.classList.remove('is-visible');
    const textSpan = btn.querySelector('.toggle-text');
    if (textSpan) textSpan.textContent = '显示';
  });
}

document.querySelectorAll('.toggle-visibility').forEach((btn) => {
  btn.addEventListener('click', () => {
    const targetId = btn.getAttribute('data-target');
    const target = targetId ? document.getElementById(targetId) : null;
    if (!target) return;
    const showing = target.type === 'text';
    target.type = showing ? 'password' : 'text';
    btn.setAttribute('aria-pressed', showing ? 'false' : 'true');
    btn.setAttribute(
      'aria-label',
      showing
        ? (btn.getAttribute('data-show-label') || '显示密码')
        : (btn.getAttribute('data-hide-label') || '隐藏密码')
    );
    btn.classList.toggle('is-visible', !showing);
    const textSpan = btn.querySelector('.toggle-text');
    if (textSpan) textSpan.textContent = showing ? '显示' : '隐藏';
  });
});

function clearMismatchMessage() {
  if (message.textContent && message.textContent.includes('两次输入的登录密码不一致')) {
    message.textContent = '';
  }
}

passwordInput.addEventListener('input', clearMismatchMessage);
confirmPasswordInput.addEventListener('input', clearMismatchMessage);

form.addEventListener('submit', async (event) => {
  event.preventDefault();
  submitButton.disabled = true;

  let payload = null;
  let focusTarget = null;
  try {
    if (passwordInput.value !== confirmPasswordInput.value) {
      focusTarget = confirmPasswordInput;
      throw new Error('两次输入的登录密码不一致，请核对后再试');
    }

    message.textContent = '正在创建你的实例…';
    payload = {
      setupToken: setupTokenInput.value,
      instanceLabel: instanceLabelInput.value,
      account: accountInput.value,
      password: passwordInput.value,
      accessUrl: address.value,
    };

    const response = await fetch('/api/v1/setup', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      cache: 'no-store',
      credentials: 'omit',
    });
    const result = await response.json();
    if (!response.ok) {
      throw new Error(result.message || '设置暂时无法完成，请稍后重试');
    }

    form.reset();
    form.hidden = true;
    document.getElementById('intro').hidden = true;

    const apiBaseUrl = (result.connection && result.connection.apiBaseUrl) || '';
    const serverOrigin = apiBaseUrl.replace(/\/api\/v1\/?$/, '');
    document.getElementById('serverUrl').value = serverOrigin;
    document.getElementById('connectUri').value = result.connectUri || '';
    document.getElementById('connection').value = JSON.stringify(result.connection, null, 2);
    document.getElementById('qr').src = result.qrDataUrl;
    document.getElementById('download').href = result.qrDataUrl;
    document.getElementById('result').hidden = false;
  } catch (error) {
    message.textContent = error.message || '网络连接失败，请确认后端仍在运行';
  } finally {
    if (payload) {
      payload.password = '';
      payload.setupToken = '';
    }
    setupTokenInput.value = '';
    passwordInput.value = '';
    confirmPasswordInput.value = '';
    resetVisibilityToggles();
    submitButton.disabled = false;
    if (focusTarget) {
      focusTarget.focus();
    }
  }
});

async function copyField(elementId, successText) {
  const target = document.getElementById(elementId);
  const status = document.getElementById('copy-status');
  if (!target) return;
  try {
    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      await navigator.clipboard.writeText(target.value);
      status.textContent = successText;
      return;
    }
  } catch (_) {
    // Fall back to execCommand on HTTP LAN origins where Clipboard API is restricted.
  }
  try {
    target.focus();
    target.select();
    if (typeof target.setSelectionRange === 'function') {
      target.setSelectionRange(0, target.value.length);
    }
    if (document.execCommand && document.execCommand('copy')) {
      status.textContent = successText;
      return;
    }
  } catch (_) {
    // Ignore and prompt manual copy below.
  }
  target.focus();
  target.select();
  status.textContent = '请长按或按 Ctrl+C 复制已选中的内容';
}

document.getElementById('copy-url').addEventListener('click', () => copyField('serverUrl', '已复制服务器地址'));
document.getElementById('copy-uri').addEventListener('click', () => copyField('connectUri', '已复制紧凑连接 URI'));
document.getElementById('copy').addEventListener('click', () => copyField('connection', '已复制连接配置 JSON'));
