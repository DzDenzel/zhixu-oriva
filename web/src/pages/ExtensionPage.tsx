import { PluginSlot } from '../plugins/PluginSlot';

export function ExtensionPage() {
  return <div class="extension-page stack-lg">
    <header class="page-header"><h1 class="page-title">扩展</h1></header>
    <PluginSlot slot="nav.extension" />
    <PluginSlot slot="assistant.tool" />
  </div>;
}
