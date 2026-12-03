import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { render } from 'preact';
import { afterEach, beforeEach } from 'vitest';
import type { ApiClient } from '../src/api/client';

export function makeValidTestJwt(sub = 'view-u'): string {
  const encodeB64Url = (raw: string) =>
    btoa(raw).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  const exp = Math.floor(Date.now() / 1000) + 3600;
  return `${encodeB64Url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }))}.${encodeB64Url(JSON.stringify({ sub, exp }))}.${encodeB64Url(`viewsig:${sub}`)}`;
}

export async function flushUi(): Promise<void> {
  await Promise.resolve();
  await new Promise((resolve) => setTimeout(resolve, 25));
  await Promise.resolve();
  await new Promise((resolve) => setTimeout(resolve, 25));
}

export function baseClientStub(overrides: Partial<ApiClient>): ApiClient {
  return {
    getSessionGeneration: () => 1,
    isGenerationCurrent: () => true,
    ...overrides,
  } as unknown as ApiClient;
}

export function useTestContainer(): () => HTMLDivElement {
  let container: HTMLDivElement;

  beforeEach(() => {
    container = document.createElement('div');
    document.body.appendChild(container);
  });

  afterEach(() => {
    render(null, container);
    container.remove();
  });

  return () => container;
}

export function readCombinedInkCss(): string {
  const currentDir = path.dirname(fileURLToPath(import.meta.url));
  const stylesDir = path.resolve(currentDir, '../src/styles');
  const barrel = fs.readFileSync(path.join(stylesDir, 'ink.css'), 'utf-8');
  const imports = Array.from(barrel.matchAll(/@import\s+['"](\.\/[^'"]+\.css)['"];/g), (m) => m[1]);
  if (imports.length === 0) return barrel;
  return imports.map((rel) => fs.readFileSync(path.resolve(stylesDir, rel), 'utf-8')).join('\n');
}
