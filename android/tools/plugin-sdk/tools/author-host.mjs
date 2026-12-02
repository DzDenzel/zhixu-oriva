import { readFile } from 'node:fs/promises';
import { runInNewContext } from 'node:vm';
import JSZip from 'jszip';

// Execute only the examples built from this SDK's own source.
export async function loadExample(path) {
  const zip = await JSZip.loadAsync(await readFile(path));
  const manifest = JSON.parse(await zip.file('plugin.json').async('string'));
  const context = {};
  runInNewContext(await zip.file('index.js').async('string'), context, { timeout: 500 });
  return {
    manifest,
    invoke: (event, host) => JSON.parse(JSON.stringify(context[manifest.entryPoint](event, host))),
  };
}

export function authorHost(today, records = new Map()) {
  const requests = [];
  const fixture = { today, requests, records, host: {
    postMessage(raw) {
      const request = JSON.parse(raw);
      requests.push(request);
      const { op, args } = request;
      let data;
      switch (op) {
        case 'query.today':
          data = fixture.today ? { today: fixture.today, arrangements: [], plans: [] } : null;
          break;
        case 'storage.get': data = { value: records.get(args.key) ?? null }; break;
        case 'storage.set': records.set(args.key, args.value); data = { ok: true }; break;
        case 'storage.remove': records.delete(args.key); data = { ok: true }; break;
        case 'storage.list': data = { items: [...records].filter(([key]) => key.startsWith(args.prefix ?? ''))
          .map(([key, value]) => ({ key, value })) }; break;
        default: return JSON.stringify({ ok: false, error: 'Operation not available in this preview' });
      }
      return JSON.stringify({ ok: true, data });
    },
  } };
  return fixture;
}
