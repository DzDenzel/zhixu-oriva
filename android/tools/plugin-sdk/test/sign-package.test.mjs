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

test('signing prefers oriva-plugin-dev and oriva-thirdparty-dev over legacy planlock keystores', windowsOnly, async t => {
  const files = await fixture(t);
  await writeFile(join(files.signing, 'oriva-plugin-dev.p12'), '');
  await writeFile(join(files.signing, 'planlock-plugin-dev.p12'), '');
  expectSigningError(files, true, /Output must differ from unsigned input/);

  await writeFile(join(files.signing, 'oriva-thirdparty-dev.p12'), '');
  await writeFile(join(files.signing, 'planlock-thirdparty-dev.p12'), '');
  expectSigningError(files, true, /Output must differ from unsigned input/, '-Alias', 'oriva-thirdparty-dev');

  // Falls back to planlock-thirdparty-dev.p12 when oriva-thirdparty-dev.p12 is absent
  await rm(join(files.signing, 'oriva-thirdparty-dev.p12'));
  expectSigningError(files, true, /Output must differ from unsigned input/, '-Alias', 'oriva-thirdparty-dev');
});

test('signing checks an explicit keystore path without falling back', windowsOnly, async t => {
  const files = await fixture(t);
  await writeFile(join(files.signing, 'planlock-plugin-dev.p12'), '');
  expectSigningError(files, true, /Required input is missing:[^\r\n]*custom\.p12/,
    '-Keystore', join(files.signing, 'custom.p12'));
});

test('default official signing rejects mismatched keystore certificate before creating destination', windowsOnly, async t => {
  const files = await fixture(t);
  const rootDir = join(files.signing, '..');
  const distDir = join(rootDir, 'tools', 'plugin-sdk', 'dist');
  const unsigned = join(distDir, 'sample.unsigned.pljs');
  const destination = join(distDir, 'sample.pljs');
  await mkdir(distDir, { recursive: true });
  const JSZip = (await import('jszip')).default;
  const zip = new JSZip();
  zip.file('plugin.json', '{}');
  zip.file('index.js', 'function entryPoint() {}');
  await writeFile(unsigned, await zip.generateAsync({ type: 'nodebuffer' }));
  const password = randomUUID();
  const fakeKeystore = join(files.signing, 'planlock-plugin-dev.p12');
  const keytool = join('C:\\Program Files\\Java\\jdk-21', 'bin', 'keytool.exe');
  const gen = spawnSync(keytool, [
    '-genkeypair', '-storetype', 'PKCS12', '-keystore', fakeKeystore,
    '-storepass', password, '-keypass', password, '-alias', 'planlock-plugin-dev',
    '-keyalg', 'RSA', '-dname', 'CN=Untrusted Fixture', '-validity', '1',
  ], { encoding: 'utf8', timeout: 15000 });
  if (gen.error) throw gen.error;
  assert.equal(gen.status, 0);
  const run = spawnSync('powershell.exe', [
    '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', files.script,
    '-Package', unsigned, '-Destination', destination,
  ], { env: { ...process.env, ORIVA_PLUGIN_STOREPASS: password }, encoding: 'utf8', timeout: 20000 });
  assert.ifError(run.error);
  assert.equal(run.status, 1);
  const firstMessage = run.stderr.split(/\r?\nAt\s/)[0].replace(/\r?\n/g, '');
  assert.match(firstMessage, /Default official signing certificate fingerprint mismatch/);
  const { access } = await import('node:fs/promises');
  await assert.rejects(access(destination));

  // Default third-party signing must ALSO reject mismatched keystore certificate before creating destination
  const thirdPartyKeystore = join(files.signing, 'oriva-thirdparty-dev.p12');
  const thirdPartyDest = join(distDir, 'sample-thirdparty.pljs');
  const genTp = spawnSync(keytool, [
    '-genkeypair', '-storetype', 'PKCS12', '-keystore', thirdPartyKeystore,
    '-storepass', password, '-keypass', password, '-alias', 'oriva-thirdparty-dev',
    '-keyalg', 'RSA', '-dname', 'CN=Untrusted Third-Party Fixture', '-validity', '1',
  ], { encoding: 'utf8', timeout: 15000 });
  if (genTp.error) throw genTp.error;
  assert.equal(genTp.status, 0);
  const runTp = spawnSync('powershell.exe', [
    '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', files.script,
    '-Package', unsigned, '-Destination', thirdPartyDest, '-Alias', 'oriva-thirdparty-dev',
  ], { env: { ...process.env, ORIVA_PLUGIN_STOREPASS: password }, encoding: 'utf8', timeout: 20000 });
  assert.ifError(runTp.error);
  assert.equal(runTp.status, 1);
  const tpMessage = runTp.stderr.split(/\r?\nAt\s/)[0].replace(/\r?\n/g, '');
  assert.match(tpMessage, /Default third-party signing certificate fingerprint mismatch/);
  await assert.rejects(access(thirdPartyDest));
});

test('official signing replaces an existing destination atomically and preserves it on failure', windowsOnly, async t => {
  const files = await fixture(t);
  const { chmod, copyFile: copy } = await import('node:fs/promises');
  const distDir = join(files.signing, '..', 'tools', 'plugin-sdk', 'dist');
  const unsigned = join(distDir, 'atomic.unsigned.pljs');
  const destination = join(distDir, 'atomic.pljs');
  await mkdir(distDir, { recursive: true });
  const JSZip = (await import('jszip')).default;
  const zip = new JSZip();
  zip.file('plugin.json', '{}');
  zip.file('index.js', 'function entryPoint() {}');
  await writeFile(unsigned, await zip.generateAsync({ type: 'nodebuffer' }));
  await writeFile(destination, 'existing-artifact');
  const password = randomUUID();
  const fakeKeystore = join(files.signing, 'custom-atomic.p12');
  const keytool = join('C:\\Program Files\\Java\\jdk-21', 'bin', 'keytool.exe');
  const gen = spawnSync(keytool, [
    '-genkeypair', '-storetype', 'PKCS12', '-keystore', fakeKeystore,
    '-storepass', password, '-keypass', password, '-alias', 'atomic-alias',
    '-keyalg', 'RSA', '-dname', 'CN=Atomic Fixture', '-validity', '1',
  ], { encoding: 'utf8', timeout: 15000 });
  if (gen.error) throw gen.error;
  assert.equal(gen.status, 0);

  const okRun = spawnSync('powershell.exe', [
    '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', files.script,
    '-Package', unsigned, '-Destination', destination, '-Keystore', fakeKeystore, '-Alias', 'atomic-alias',
  ], { env: { ...process.env, ORIVA_PLUGIN_STOREPASS: password }, encoding: 'utf8', timeout: 20000 });
  assert.ifError(okRun.error);
  assert.equal(okRun.status, 0);
  const { readFile: read } = await import('node:fs/promises');
  const signedBytes = await read(destination);
  assert.notEqual(signedBytes.toString('utf8'), 'existing-artifact');

  await chmod(destination, 0o444);
  t.after(() => chmod(destination, 0o666).catch(() => {}));
  const failRun = spawnSync('powershell.exe', [
    '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', files.script,
    '-Package', unsigned, '-Destination', destination, '-Keystore', fakeKeystore, '-Alias', 'atomic-alias',
  ], { env: { ...process.env, ORIVA_PLUGIN_STOREPASS: password }, encoding: 'utf8', timeout: 20000 });
  assert.ifError(failRun.error);
  assert.equal(failRun.status, 1);
  assert.deepEqual(await read(destination), signedBytes);

  // Partial failure simulation (e.g. Win32 ReplaceFile 1177 after target moved to backup):
  // destination disappears before move completes -> helper must restore original from backup.
  const partialScript = [
    `. '${files.script.replace(/'/g, "''")}' -LoadHelpersOnly`,
    `$s = '${unsigned.replace(/'/g, "''")}'`,
    `$d = '${destination.replace(/'/g, "''")}'`,
    `try {`,
    `  Move-SignedPackageArtifact -StagedPath $s -DestinationPath $d -ReplaceOperation {`,
    `    param($src, $dst, $bak)`,
    `    [System.IO.File]::Move($dst, $bak)`,
    `    throw [System.IO.IOException]::new('Simulated Win32 1177 partial failure')`,
    `  }`,
    `} catch { [Console]::Error.WriteLine($_.Exception.Message) }`,
  ].join('\n');
  await chmod(destination, 0o666);
  await writeFile(destination, 'original-v1');
  const partialRun = spawnSync('powershell.exe', [
    '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-Command', partialScript,
  ], { encoding: 'utf8', timeout: 15000 });
  assert.ifError(partialRun.error);
  assert.match(partialRun.stderr, /Simulated Win32 1177 partial failure/);
  assert.equal(await read(destination, 'utf8'), 'original-v1');
});
