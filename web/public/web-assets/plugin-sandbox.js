(() => {
  const TIMEOUT_MS = 2000;

  // The bootstrap is same-origin, but its Workers only need Blob scripts.
  // Tighten the inherited policy before accepting any bundle, including on the backend fallback page.
  const workerPolicy = document.createElement('meta');
  workerPolicy.httpEquiv = 'Content-Security-Policy';
  workerPolicy.content = "script-src blob:; worker-src blob:; connect-src 'none'";
  document.head.append(workerPolicy);

  function workerMain() {
    const importBundle = self.importScripts.bind(self);
    for (let prototype = self; prototype; prototype = Object.getPrototypeOf(prototype)) {
      if (Object.hasOwn(prototype, 'importScripts')) Object.defineProperty(prototype, 'importScripts', { value: undefined });
    }
    Object.defineProperty(self, 'Worker', { value: undefined });
    Object.defineProperty(self, 'SharedWorker', { value: undefined });

    self.addEventListener('message', ({ data, ports }) => {
      const reply = ports[0].postMessage.bind(ports[0]);
      const records = new Map(Object.entries(data.records));
      const changes = new Map();
      const capabilities = new Set(data.capabilities);
      const stringify = JSON.stringify;
      const clone = structuredClone;
      let feedback;
      let draftPlan;
      let calls = 0;
      const host = Object.freeze({
        postMessage(requestJson) {
          try {
            if (++calls > 256 || typeof requestJson !== 'string' || requestJson.length > 32768) throw Error('Invalid request');
            const { op, args = {} } = JSON.parse(requestJson);
            if (!args || typeof args !== 'object' || Array.isArray(args)) throw Error('Invalid arguments');
            let result = null;
            if (op === 'query.today' && capabilities.has('QUERY_TODAY')) {
              if (args.date !== undefined && args.date !== '' && (typeof args.date !== 'string' ||
                  !/^\d{4}-\d{2}-\d{2}$/.test(args.date))) throw Error('Invalid date');
              result = !args.date || args.date === data.today?.today ? data.today : null;
            } else if (op === 'query.plan' && capabilities.has('QUERY_PLAN')) {
              if (!Number.isSafeInteger(args.id) || args.id === 0) throw Error('Invalid plan');
              result = data.plans?.[String(args.id)] ?? null;
            } else if (op === 'query.report' && capabilities.has('QUERY_REPORT')) {
              if (!['day', 'week', 'month'].includes(args.period)) throw Error('Invalid report');
              result = data.reports?.[String(args.period)] ?? null;
            } else if (op === 'feedback' && capabilities.has('FEEDBACK')) {
              if (typeof args.code !== 'string' || args.code.length > 128) throw Error('Invalid feedback');
              feedback = args.code;
            } else if (op === 'draftPlan') {
              if (data.event.kind === 'load' || typeof args.title !== 'string' || !args.title.trim()) {
                throw Error('Invalid draft');
              }
              draftPlan = { title: args.title.trim().slice(0, 120) };
            } else if (typeof op === 'string' && op.startsWith('storage.') && capabilities.has('STORAGE')) {
              if (op === 'storage.list') {
                const prefix = args.prefix ?? '';
                if (typeof prefix !== 'string' || prefix.length > 128 || /[\x00-\x1f\x7f-\x9f]/.test(prefix)) throw Error('Invalid prefix');
                result = { items: Array.from(records, ([key, value]) => ({ key, value })).filter(({ key }) => key.startsWith(prefix)) };
              } else {
                const key = args.key;
                if (typeof key !== 'string' || !key.trim() || key.length > 128 || /[\x00-\x1f\x7f-\x9f]/.test(key)) {
                  throw Error('Invalid key');
                }
                if (op === 'storage.get') result = { value: records.get(key) ?? null };
                else if (op === 'storage.remove') {
                  if (records.delete(key)) changes.set(key, { key, deleted: true });
                  result = { ok: true };
                } else if (op === 'storage.set') {
                  const json = args.value;
                  if (typeof json !== 'string' || new TextEncoder().encode(json).length > 16384 ||
                      (!records.has(key) && records.size >= 200)) throw Error('Storage limit');
                  JSON.parse(json);
                  records.set(key, json);
                  changes.set(key, { key, json });
                  result = { ok: true };
                } else throw Error('Unsupported operation');
              }
            } else throw Error('Operation unavailable');
            return stringify({ ok: true, data: result ?? null });
          } catch {
            return '{"ok":false,"error":"Operation unavailable or invalid arguments"}';
          }
        },
      });

      try {
        // importScripts evaluates the verified classic script synchronously inside the Worker.
        const event = clone(data.event);
        importBundle(data.bundleUrl);
        const result = stringify(self[data.entryPoint](event, host) ?? {});
        if (result.length > 131072) throw Error('Result exceeds limit');
        reply({ result, changes: Array.from(changes.values()), feedback, draftPlan });
      } catch {
        reply({ error: '插件执行失败' });
      }
    }, { once: true });
  }

  window.addEventListener('message', ({ source, origin, data, ports }) => {
    if (source !== parent || origin !== new URL(location.href).origin || data?.type !== 'run-plugin' || ports.length !== 1) return;
    const port = ports[0];
    const workerUrl = URL.createObjectURL(new Blob(['(', workerMain.toString(), ')()'], { type: 'text/javascript' }));
    const bundleUrl = URL.createObjectURL(new Blob([data.script], { type: 'text/javascript' }));
    const channel = new MessageChannel();
    let worker;
    let timeout;
    function finish(result) {
      clearTimeout(timeout);
      worker?.terminate();
      channel.port1.close();
      URL.revokeObjectURL(bundleUrl);
      URL.revokeObjectURL(workerUrl);
      port.postMessage(result);
      port.close();
    }
    try {
      worker = new Worker(workerUrl);
      timeout = setTimeout(() => finish({ error: '插件运行超时（2 秒）' }), TIMEOUT_MS);
      worker.addEventListener('error', () => finish({ error: '无法启动插件运行环境' }), { once: true });
      channel.port1.onmessage = ({ data: result }) => finish(result);
      worker.postMessage({ ...data.snapshot, bundleUrl, event: data.event, entryPoint: data.entryPoint }, [channel.port2]);
    } catch {
      finish({ error: '当前浏览器无法安全运行插件' });
    }
  });
})();
