import type { ApiClient } from './client';
import type { ServerEvent } from '../types';

export const SSE_LIMIT_BYTES = 65_536;
const terminalCodes = new Set([1001, 1002, 1004, 1005]);

/** Reads decoded transfer bytes before UTF-8 decoding or accumulating strings. */
export async function readSse(
  reader: ReadableStreamDefaultReader<Uint8Array>,
  onFrame: (event: string, data: string) => void,
  heartbeat: () => void,
): Promise<void> {
  const bytes = new Uint8Array(SSE_LIMIT_BYTES);
  const decoder = new TextDecoder('utf-8', { fatal: true });
  let lineSize = 0;
  let frameSize = 0;
  let event = '';
  let data: string[] = [];
  let afterCr = false;
  function countByte() {
    if (++frameSize > SSE_LIMIT_BYTES) throw new Error('SSE frame too large');
  }
  function finishLine() {
    const line = decoder.decode(bytes.subarray(0, lineSize));
    lineSize = 0;
    if (line === '') {
      if (data.length) {
        heartbeat();
        onFrame(event, data.join('\n'));
      }
      frameSize = 0;
      event = '';
      data = [];
    } else if (line.startsWith('event:')) {
      event = line.slice(6).replace(/^ /, '');
    } else if (line.startsWith('data:')) {
      data.push(line.slice(5).replace(/^ /, ''));
    } else if (/^: heartbeat(?: |$)/.test(line)) {
      heartbeat();
    }
  }
  try {
    while (true) {
      const chunk = await reader.read();
      if (chunk.done) {
        if (afterCr) finishLine();
        return;
      }
      for (const byte of chunk.value) {
        if (afterCr) {
          afterCr = false;
          if (byte === 10) {
            countByte();
            finishLine();
            continue;
          }
          finishLine();
        }
        countByte();
        if (byte === 13) {
          afterCr = true;
        } else if (byte === 10) {
          finishLine();
        } else {
          if (lineSize >= bytes.length) throw new Error('SSE line too large');
          bytes[lineSize++] = byte;
        }
      }
    }
  } finally {
    void reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}

async function errorCode(response: Response): Promise<number | undefined> {
  if (!response.body) return;
  const reader = response.body.getReader();
  const bytes = new Uint8Array(16_384);
  let used = 0;
  try {
    while (true) {
      const chunk = await reader.read();
      if (chunk.done) return (JSON.parse(new TextDecoder().decode(bytes.subarray(0, used))) as { code?: number }).code;
      if (chunk.value.length > bytes.length - used) return;
      bytes.set(chunk.value, used);
      used += chunk.value.length;
    }
  } catch {
    return;
  } finally {
    void reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}

export function subscribeEvents(
  api: ApiClient,
  options: {
    pendingToken?: string;
    onEvent: (event: ServerEvent) => void;
    onTerminal?: (httpStatus: number, code?: number) => void;
  },
): () => void {
  const token = options.pendingToken ?? api.getToken();
  if (!token) return () => {};
  const generation = api.getSessionGeneration();
  let stopped = false;
  let controller: AbortController | undefined;
  let reconnect: ReturnType<typeof setTimeout> | undefined;
  let watchdog: ReturnType<typeof setTimeout> | undefined;
  let attempt = 0;
  const current = () => !stopped && api.isGenerationCurrent(generation);
  const unsubscribe = api.onSessionChange(stop);

  function stop() {
    stopped = true;
    controller?.abort();
    clearTimeout(reconnect);
    clearTimeout(watchdog);
    unsubscribe();
  }

  async function connect() {
    if (!current()) return;
    const connection = new AbortController();
    controller = connection;
    const heartbeat = () => {
      clearTimeout(watchdog);
      watchdog = setTimeout(() => connection.abort(), 65_000);
    };
    heartbeat();
    try {
      const response = await api.fetchEvents(token!, connection.signal);
      if (!response.ok || !response.headers.get('content-type')?.startsWith('text/event-stream')) {
        const terminalHttp = response.status === 400 || response.status === 401;
        if (terminalHttp) {
          void response.body?.cancel().catch(() => {});
          if (current()) options.onTerminal?.(response.status);
          stop();
          return;
        }
        const code = await errorCode(response);
        if (terminalCodes.has(code ?? -1)) {
          if (current()) options.onTerminal?.(response.status, code);
          stop();
        }
        return;
      }
      if (!response.body || !current()) return;
      await readSse(response.body.getReader(), (event, data) => {
        if (!current()) return;
        let envelope: ServerEvent;
        try {
          envelope = JSON.parse(data) as ServerEvent;
        } catch {
          return;
        }
        if (!envelope || envelope.type !== event || !envelope.payload) return;
        if (event === 'connected') attempt = 0;
        options.onEvent(envelope);
      }, heartbeat);
    } catch {
      // Transient transport, watchdog, UTF-8, and size failures use the same retry policy.
    } finally {
      clearTimeout(watchdog);
      if (current()) {
        const cap = Math.min(30_000, 1_000 * 2 ** Math.min(attempt++, 5));
        reconnect = setTimeout(() => void connect(), cap * (0.5 + Math.random() * 0.5));
      }
    }
  }

  void connect();
  return stop;
}
