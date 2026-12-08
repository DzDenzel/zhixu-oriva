import { render } from 'preact';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../src/App';
import { ApiError } from '../src/api/client';
import { DevicesPage } from '../src/pages/DevicesPage';
import { JournalPage } from '../src/pages/JournalPage';
import { LoginPage } from '../src/pages/LoginPage';
import type { JournalItem, MeResponse } from '../src/types';
import { resetSessionGuardForTest, writeSessionToken } from '../src/utils/session';
import { baseClientStub, flushUi, makeValidTestJwt, useTestContainer } from './viewTestHarness';

describe('Security, auth lifecycle, and XSS neutralization views', () => {
  const getContainer = useTestContainer();
  let container: HTMLDivElement;
  beforeEach(() => {
    container = getContainer();
  });

  it('keeps the server address available when an invalid device QR label is refused', async () => {
    const api = baseClientStub({ listDevices: vi.fn().mockResolvedValue([]) });
    let me: MeResponse = {
      userId: 1, deviceId: null, accountMasked: 'ow***@example.com', userType: 'OWNER', guest: false,
      deviceName: null, devicePlatform: 'web', instanceLabel: '书房 📚', deploymentEnabled: true, version: '2.4',
    };
    const showDevices = () => render(<DevicesPage api={api} me={me} onNotify={() => {}} onLogout={() => {}} />, container);
    showDevices();
    await flushUi();
    Array.from(container.querySelectorAll('button')).find((button) => button.textContent?.trim() === '获取接入二维码')!.click();
    await flushUi();
    const dialog = container.querySelector('dialog[open]')!;
    const address = dialog.querySelector<HTMLInputElement>('input[type="text"]')!;
    address.value = 'https://oriva.example';
    address.dispatchEvent(new Event('input', { bubbles: true }));
    await flushUi();
    expect(dialog.querySelector('svg[aria-label="手机接入二维码"]')).not.toBeNull();

    for (const instanceLabel of ['\t书房', '书房\n', '\u0085书房', '\ud800书房', '书房\udc00']) {
      me = { ...me, instanceLabel };
      showDevices();
      expect(dialog.querySelector('svg[aria-label="手机接入二维码"]')).toBeNull();
      expect(dialog.textContent).toContain('请在手机上输入服务器地址');
      const copy = Array.from(dialog.querySelectorAll('button')).find((button) => button.textContent === '复制地址');
      expect(copy?.disabled).toBe(false);
      expect(address.value).toBe('https://oriva.example');
    }
  });

  it.each([
    [new ApiError(1002, '登录尝试过多，请 1 分钟后重试'), '登录尝试过多，请 1 分钟后重试'],
    [new ApiError(1002, '登录尝试过多，请 45 秒后重试'), '登录尝试过多，请 45 秒后重试'],
    [new ApiError(1002, '登录尝试过多，请 15 分钟后重试'), '登录尝试过多，请 15 分钟后重试'],
    [new ApiError(1001, '账号或密码错误'), '账号或密码错误'],
    [new ApiError(1002, ''), '登录失败，请稍后重试'],
    [new Error('Offline'), '登录失败，请稍后重试'],
  ])('masks the password while submitting and after a failed login', async (error, message) => {
    let rejectLogin!: (reason: Error) => void;
    const api = baseClientStub({
      login: vi.fn(() => new Promise<never>((_, reject) => { rejectLogin = reject; })),
    });

    render(
      <LoginPage
        api={api}
        theme="light"
        noticeMessage={null}
        onToggleTheme={() => {}}
        onLoginSuccess={async () => {}}
      />,
      container,
    );

    const accountInput = container.querySelector('input[name="account"]') as HTMLInputElement;
    const pwdInput = container.querySelector('input[name="password"]') as HTMLInputElement;
    accountInput.value = 'owner@example.com';
    accountInput.dispatchEvent(new Event('input', { bubbles: true }));
    pwdInput.value = 'wrong';
    pwdInput.dispatchEvent(new Event('input', { bubbles: true }));
    const toggle = container.querySelector<HTMLButtonElement>('[aria-controls="login-password"]')!;
    toggle.click();
    await flushUi();
    expect(pwdInput.type).toBe('text');

    container.querySelector('form')?.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await flushUi();
    expect(pwdInput.type).toBe('password');
    expect(toggle.disabled).toBe(true);
    rejectLogin(error);
    await flushUi();

    expect(container.querySelector('[role="alert"]')?.textContent).toBe(message);
    expect(pwdInput.type).toBe('password');
    expect(pwdInput.value).toBe('wrong');
    expect(toggle.disabled).toBe(false);
  });

  it('returns to an empty masked password field after a successful login and logout', async () => {
    window.history.replaceState(null, '', '/login');
    let token: string | null = null;
    const jwt = makeValidTestJwt('login-mask');
    const api = baseClientStub({
      getToken: () => token,
      login: vi.fn().mockImplementation(async () => { token = jwt; }),
      clearSession: vi.fn(() => {
        token = null;
        return { storageCleared: true, revocationPersisted: true, durableRevocationPersisted: true };
      }),
      getMe: vi.fn().mockResolvedValue({ userId: 1, accountMasked: 'ow***@example.com', instanceLabel: '书房' }),
      getToday: vi.fn().mockResolvedValue({ date: '2026-12-01', executions: [], violationCount: 0, unlockCount: 0 }),
      listPlans: vi.fn().mockResolvedValue([]),
      listSchedules: vi.fn().mockResolvedValue([]),
      pullSyncMetadata: vi.fn().mockResolvedValue({ planTypes: [] }),
    });

    render(<App apiClient={api} initialPath="/login" />, container);
    await flushUi();
    const account = container.querySelector<HTMLInputElement>('[name="account"]')!;
    const password = container.querySelector<HTMLInputElement>('#login-password')!;
    account.value = 'owner@example.com';
    account.dispatchEvent(new Event('input', { bubbles: true }));
    password.value = 'example-password';
    password.dispatchEvent(new Event('input', { bubbles: true }));
    container.querySelector<HTMLButtonElement>('[aria-label="显示密码"]')!.click();
    await flushUi();
    expect(password.type).toBe('text');

    container.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    await flushUi();
    expect(api.login).toHaveBeenCalledWith('owner@example.com', 'example-password');
    expect(container.querySelector('#login-password')).toBeNull();
    Array.from(container.querySelectorAll('button')).find((button) => button.textContent === '退出登录')!.click();
    await flushUi();
    const returnedPassword = container.querySelector<HTMLInputElement>('#login-password')!;
    expect(returnedPassword.type).toBe('password');
    expect(returnedPassword.value).toBe('');
    expect(container.textContent).toContain('您已安全退出当前浏览器会话');
  });

  it('renders Journal XSS payloads strictly as inert text nodes with zero injected HTML elements', async () => {
    const xssPayload = '<img src=x onerror=alert(1)><script>window.__xss=1</script>';
    const entries: JournalItem[] = [
      {
        id: 1,
        userId: 1,
        entryDate: '2026-11-26',
        mood: '<b>平静</b>',
        tags: ['<svg onload=alert(1)>'],
        content: xssPayload,
        status: 1,
        version: 1,
      },
    ];
    const api = baseClientStub({
      listJournals: vi.fn(async () => entries),
    });

    render(<JournalPage api={api} onNotify={() => {}} />, container);
    await flushUi();

    expect(container.querySelectorAll('img')).toHaveLength(0);
    expect(container.querySelectorAll('script')).toHaveLength(0);
    expect(container.querySelectorAll('svg')).toHaveLength(0);
    expect(container.textContent).toContain(xssPayload);
  });

  it('exits bootstrapping to LoginPage when cold-start token receives 1001 or HTTP 401 on App mount (R1)', async () => {
    for (const statusCase of ['code-1001', 'http-401'] as const) {
      render(null, container);
      resetSessionGuardForTest();
      window.localStorage.clear();
      window.sessionStorage.clear();
      expect(writeSessionToken(makeValidTestJwt(`cold-${statusCase}`))).toBe(true);
      window.history.replaceState(null, '', '/today');

      const fetchSpy = vi.spyOn(window, 'fetch').mockResolvedValue(
        statusCase === 'code-1001'
          ? new Response(JSON.stringify({ code: 1001, message: '登录会话已失效', data: null }), {
              status: 200,
              headers: { 'Content-Type': 'application/json' },
            })
          : new Response('Unauthorized', { status: 401 }),
      );

      render(<App />, container);
      await flushUi();

      expect(container.textContent).not.toContain('正在载入知序…');
      expect(container.querySelector('input[name="account"]')).not.toBeNull();
      expect(container.textContent).toContain('登录会话已失效');

      fetchSpy.mockRestore();
    }
    resetSessionGuardForTest();
    window.sessionStorage.clear();
  });

  it('displays honest close-tab/window warning on App logout when storage and window.name writes fail (R1 v1.4)', async () => {
    resetSessionGuardForTest();
    window.localStorage.clear();
    window.sessionStorage.clear();
    const jwt = makeValidTestJwt('logout-warn');
    expect(writeSessionToken(jwt)).toBe(true);
    window.history.replaceState(null, '', '/today');

    const mockApi = baseClientStub({
      getToken: () => jwt,
      getMe: vi.fn(async () => ({
        userId: 1,
        deviceId: 10,
        accountMasked: 'ow***@example.com',
        userType: 'OWNER',
        guest: false,
        deviceName: 'Web',
        devicePlatform: 'web',
        instanceLabel: '书房主机',
        deploymentEnabled: true,
        version: '2.2.0',
      })),
      getToday: vi.fn(async () => ({
        date: '2026-11-27',
        executions: [],
        violationCount: 0,
        unlockCount: 0,
      })),
      listPlans: vi.fn(async () => []),
      listSchedules: vi.fn(async () => []),
      pullSyncMetadata: vi.fn(async () => ({ planTypes: [] })),
      clearSession: vi.fn(() => ({
        storageCleared: false,
        revocationPersisted: false,
        durableRevocationPersisted: false,
      })),
    });

    render(<App apiClient={mockApi} initialPath="/today" />, container);
    await flushUi();

    const logoutBtn = Array.from(container.querySelectorAll('button')).find(
      (b) => b.textContent === '退出登录',
    );
    expect(logoutBtn).toBeDefined();
    logoutBtn?.click();
    await flushUi();

    expect(container.textContent).toContain('请立即关闭当前标签页或浏览器窗口');
    expect(container.textContent).not.toContain('不可逆');
    resetSessionGuardForTest();
  });
});
