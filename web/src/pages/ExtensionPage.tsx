import { useContext } from 'preact/hooks';
import { PluginContext, PluginSlot, declaresSlot } from '../plugins/PluginSlot';
import { navigateTo } from '../utils/router';

export function ExtensionPage() {
  const pluginCtx = useContext(PluginContext);
  const hasVisiblePlugin = pluginCtx?.active.some(
    (plugin) => declaresSlot(plugin, 'nav.extension') || declaresSlot(plugin, 'assistant.tool'),
  ) ?? false;

  return <div class="extension-page stack-lg">
    <header class="page-header"><h1 class="page-title">扩展</h1></header>
    {hasVisiblePlugin ? (
      <>
        <PluginSlot slot="nav.extension" />
        <PluginSlot slot="assistant.tool" />
      </>
    ) : (
      <section class="paper-card extension-empty-state" aria-label="暂无扩展模块">
        <h2 class="extension-empty-title">暂无已启用的扩展界面</h2>
        <p class="extension-empty-desc">前往插件商店安装或启用扩展后，对应功能会出现在这里。</p>
        <div class="extension-empty-actions">
          <button type="button" class="btn btn-sm btn-primary" onClick={() => navigateTo('/plugins')}>前往插件商店</button>
          <button type="button" class="btn btn-sm" onClick={() => navigateTo('/today')}>返回今日</button>
        </div>
      </section>
    )}
  </div>;
}
