export interface PluginEvent {
  kind: 'load' | 'action' | 'assistant';
  slot: string;
  planId?: number;
  actionId?: string;
  fieldId?: string;
  value?: string;
  payload?: string;
  itemId?: string;
  queryText?: string;
  configuration?: Record<string, string>;
}

export interface Delta {
  key: string;
  deleted?: boolean;
  json?: string;
}

export interface PluginSnapshot {
  capabilities: string[];
  records: Record<string, unknown>;
  today?: unknown;
  plans?: Record<string, unknown>;
  reports?: Record<string, unknown>;
}

export interface SandboxResult {
  result: string;
  changes: Delta[];
  feedback?: string;
  draftPlan?: { title: string };
}

export async function runPlugin(script: string, entryPoint: string, event: PluginEvent, snapshot: PluginSnapshot,
  signal: AbortSignal): Promise<SandboxResult> {
  return new Promise((resolve, reject) => {
    const frame = document.createElement('iframe');
    frame.hidden = true;
    frame.setAttribute('sandbox', 'allow-scripts');
    frame.src = '/plugin-sandbox.html';
    const channel = new MessageChannel();
    const timeout = window.setTimeout(() => finish(undefined, '插件运行环境没有响应'), 5000);
    function abort() {
      finish(undefined, '插件运行已取消');
    }
    function finish(result?: SandboxResult, error?: string) {
      window.clearTimeout(timeout);
      signal.removeEventListener('abort', abort);
      frame.remove();
      channel.port1.close();
      channel.port2.close();
      if (result) resolve(result);
      else reject(new Error(error ?? '插件执行失败'));
    }
    channel.port1.onmessage = ({ data }) => {
      if (typeof data?.result === 'string' && Array.isArray(data.changes)) finish(data);
      else finish(undefined, typeof data?.error === 'string' ? data.error : undefined);
    };
    frame.addEventListener('load', () => {
      // The frame has an opaque origin. Transfer a private one-shot channel to its WindowProxy.
      frame.contentWindow?.postMessage({ type: 'run-plugin', script, entryPoint, event, snapshot }, '*', [channel.port2]);
    }, { once: true });
    signal.addEventListener('abort', abort, { once: true });
    if (signal.aborted) abort();
    else document.body.append(frame);
  });
}
