import { render } from 'preact';
import { describe, expect, it, vi } from 'vitest';
import { ApiError, type ApiClient } from '../src/api/client';
import { DevicesPage } from '../src/pages/DevicesPage';
import { PlansPage } from '../src/pages/PlansPage';
import type { DeviceItem, MeResponse, PlanItem, ScheduleItem } from '../src/types';
import { baseClientStub, flushUi, useTestContainer } from './viewTestHarness';

const getContainer = useTestContainer();

function buttons(root: ParentNode, label: string) {
  return Array.from(root.querySelectorAll('button')).filter((button) => button.textContent?.trim() === label);
}

describe('primary-only Web device management', () => {
  const browser: DeviceItem = {
    id: 1, userId: 1, deviceName: '书房浏览器', platform: 'web', deviceUid: 'web-test',
    isPrimary: false, lastOnlineAt: null, createdAt: '', updatedAt: '', online: true,
  };
  const phone: DeviceItem = {
    ...browser, id: 2, deviceName: '小米手机', platform: 'android', deviceUid: 'android-test',
  };
  const me: MeResponse = {
    userId: 1, deviceId: browser.id, accountMasked: 'ow***', userType: 'OWNER', guest: false,
    deviceName: browser.deviceName, devicePlatform: browser.platform, instanceLabel: null,
    deploymentEnabled: true, version: '2.8.0',
  };

  async function showDevices(devices: DeviceItem[]) {
    const api = baseClientStub({ listDevices: async () => devices });
    const container = getContainer();
    render(<DevicesPage api={api} me={me} onNotify={vi.fn()} onLogout={vi.fn()} />, container);
    await flushUi();
    return container;
  }

  it('hides all management actions and names the primary device on a secondary browser', async () => {
    const container = await showDevices([browser, { ...phone, isPrimary: true }]);
    expect(container.querySelectorAll('.ledger-item')).toHaveLength(2);
    expect(buttons(container, '设为主设备')).toHaveLength(0);
    expect(buttons(container, '解绑')).toHaveLength(0);
    expect(container.querySelector('.notice.notice-brass[role="note"]')?.textContent).toBe(
      '当前账号主设备为「小米手机」，仅主设备可执行解绑或切换主设备操作；如需退出当前浏览器，请使用左下角「退出登录」。',
    );
  });

  it('allows transfer and secondary unbind when the browser is primary', async () => {
    const container = await showDevices([{ ...browser, isPrimary: true }, phone]);
    expect(buttons(container, '设为主设备')).toHaveLength(1);
    expect(buttons(container, '解绑')).toHaveLength(1);
    expect(container.textContent).toContain('转移主设备后可解绑');
    expect(container.querySelector('.notice.notice-brass[role="note"]')).toBeNull();
  });

  it('requires admin recovery when several devices have no primary', async () => {
    const container = await showDevices([browser, phone]);
    expect(buttons(container, '设为主设备')).toHaveLength(0);
    expect(buttons(container, '解绑')).toHaveLength(0);
    expect(container.textContent).toContain('账号主设备状态异常，请先通过管理员恢复主设备权限');
  });

  it('allows the only primary device to unbind itself', async () => {
    const container = await showDevices([{ ...browser, isPrimary: true }]);
    expect(buttons(container, '解绑')).toHaveLength(1);
    expect(container.textContent).not.toContain('转移主设备后可解绑');
  });
});

describe('linked schedules in the plan deletion dialog', () => {
  const plan: PlanItem = {
    id: 1, userId: 1, name: '晨间阅读', type: '阅读',
    startTime: '08:00:00', endTime: '10:00:00', status: 1, version: 1,
  };
  const secondPlan = { ...plan, id: 2, name: '晚间复习' };
  const schedule: ScheduleItem = {
    id: 1, userId: 1, title: '阅读交流', linkedPlanId: plan.id, allDay: true,
    startDate: '2026-12-08', endDate: '2026-12-08', status: 1, version: 1,
  };

  async function showPlans(overrides: Partial<ApiClient>) {
    const api = baseClientStub({
      listPlans: async () => [plan, secondPlan],
      pullSyncMetadata: vi.fn().mockResolvedValue(null),
      ...overrides,
    });
    const container = getContainer();
    render(<PlansPage api={api} onNotify={vi.fn()} />, container);
    await flushUi();
    return container;
  }

  it('warns about active linked schedules and deletes only after confirmation', async () => {
    const deletePlan = vi.fn().mockResolvedValue(undefined);
    const container = await showPlans({
      deletePlan,
      listSchedules: async () => [
        { ...schedule, id: 2, title: '已删除日程', deletedAt: '2026-12-08T00:00:00' },
        { ...schedule, id: 3, title: '未关联日程', linkedPlanId: secondPlan.id },
        schedule,
        { ...schedule, id: 4, title: '图书归还' },
        { ...schedule, id: 5, title: '读书笔记' },
        { ...schedule, id: 6, title: '下周阅读' },
      ],
    });
    buttons(container, '删除')[0].click();
    await flushUi();

    const dialog = container.querySelector('dialog[open]')!;
    expect(dialog.querySelector('.notice.notice-brass[role="note"]')?.textContent).toBe(
      '仍有 4 个日程关联此计划（「阅读交流」、「图书归还」、「读书笔记」 等），移入回收站后这些日程将提示原计划已删除。',
    );
    expect(deletePlan).not.toHaveBeenCalled();
    buttons(dialog, '移入回收站')[0].click();
    await flushUi();
    expect(deletePlan).toHaveBeenCalledExactlyOnceWith(plan.id, plan.version);
  });

  it('still opens the confirmation when the schedules endpoint fails', async () => {
    const container = await showPlans({
      listSchedules: vi.fn().mockRejectedValue(new ApiError(1003, 'Not found', 404)),
    });
    buttons(container, '删除')[0].click();
    await flushUi();

    const dialog = container.querySelector('dialog[open]')!;
    expect(dialog.textContent).toContain('将「晨间阅读」移入回收站？');
    expect(dialog.querySelector('[role="note"]')).toBeNull();
  });

  it('keeps the last delete confirmation when a previous lookup returns late', async () => {
    let resolveFirst!: (schedules: ScheduleItem[]) => void;
    const container = await showPlans({
      listSchedules: vi.fn()
        .mockReturnValueOnce(new Promise<ScheduleItem[]>((resolve) => { resolveFirst = resolve; }))
        .mockResolvedValueOnce([{ ...schedule, linkedPlanId: secondPlan.id, title: '复习交流' }]),
    });
    const [firstDelete, secondDelete] = buttons(container, '删除');
    firstDelete.click();
    secondDelete.click();
    await flushUi();
    resolveFirst([schedule]);
    await flushUi();

    const dialog = container.querySelector('dialog[open]')!;
    expect(dialog.textContent).toContain('将「晚间复习」移入回收站？');
    expect(dialog.querySelector('[role="note"]')?.textContent).toContain('复习交流');
  });

  it('ignores lookups that finish after the session changes', async () => {
    let generation = 1;
    let resolveSchedules!: (schedules: ScheduleItem[]) => void;
    const container = await showPlans({
      getSessionGeneration: () => generation,
      isGenerationCurrent: (gen) => gen === generation,
      listSchedules: () => new Promise<ScheduleItem[]>((resolve) => { resolveSchedules = resolve; }),
    });
    buttons(container, '删除')[0].click();
    generation += 1;
    resolveSchedules([schedule]);
    await flushUi();

    expect(container.querySelector('dialog')).toBeNull();
  });
});
