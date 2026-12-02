import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { validatePackage } from './toolkit.mjs';
try {
  const paths = process.argv.slice(2);
  if (!paths.length) {
    for (const example of ['focus-advice', 'quick-notes']) {
      paths.push(fileURLToPath(new URL(`../dist/plugin-${example}-0.1.0.unsigned.pljs`, import.meta.url)));
    }
  }
  for (const path of paths) console.log(JSON.stringify({ path, ...await validatePackage(await readFile(path)) }, null, 2));
  console.log('Structure validated. Signature trust must be checked with JarFile/native host.');
} catch (failure) { console.error(`Local validation failed: ${failure.message}`); process.exitCode = 1; }
