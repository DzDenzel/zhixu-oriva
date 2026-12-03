import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { copyFile, mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';

const windowsOnly = { skip: process.platform !== 'win32' };

async function fixture(t) {
  const android = await mkdtemp(join(tmpdir(), 'oriva-sign-package-'));
  t.after(() => rm(android, { recursive: true, force: true }));
  const tools = join(android, 'tools', 'plugin-sdk', 'tools');
  const signing = join(android, '.plugin-signing');
  await mkdir(tools, { recursive: true });
  await mkdir(signing);
  const script = join(tools, 'sign-package.ps1');
  await copyFile(new URL('../tools/sign-package.ps1', import.meta.url), script);
  const input = join(android, 'sample.unsigned.pljs');
  await writeFile(input, '');
  return { script, signing, input };
}

function expectSigningError({ script, input }, signingEnabled, expected, ...args) {
  const env = { ...process.env };
  for (const name of Object.keys(env)) {
    if (name.toUpperCase() === 'ORIVA_PLUGIN_STOREPASS') delete env[name];
  }
  if (signingEnabled) env.ORIVA_PLUGIN_STOREPASS = randomUUID();
  const run = spawnSync('powershell.exe', [
    '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', script,
    '-Package', input, '-Destination', input, ...args,
  ], { env, encoding: 'utf8', timeout: 10000 });
  assert.ifError(run.error);
  assert.equal(run.status, 1);
  const firstMessage = run.stderr.split(/\r?\nAt\s/)[0].replace(/\r?\n/g, '');
  assert.match(firstMessage, expected);
}

test('signing reports the required environment variable before checking inputs', windowsOnly, async t => {
  expectSigningError(await fixture(t), false, /Set ORIVA_PLUGIN_STOREPASS/);
});

test('signing finds the existing PlanLock keystore when the ORIVA default is absent', windowsOnly, async t => {
  const files = await fixture(t);
  await writeFile(join(files.signing, 'planlock-plugin-dev.p12'), '');
  expectSigningError(files, true, /Output must differ from unsigned input/);
});

test('signing checks an explicit keystore path without falling back', windowsOnly, async t => {
  const files = await fixture(t);
  await writeFile(join(files.signing, 'planlock-plugin-dev.p12'), '');
  expectSigningError(files, true, /Required input is missing:[^\r\n]*custom\.p12/,
    '-Keystore', join(files.signing, 'custom.p12'));
});
