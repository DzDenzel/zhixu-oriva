import { writeFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { buildExample } from './toolkit.mjs';
try {
  for (const [example, metadataName] of [['focus-advice', 'artifact.json'], ['quick-notes', 'quick-notes-artifact.json']]) {
    const metadata = await buildExample({ exampleDir: new URL(`../examples/${example}/`, import.meta.url),
      outDir: fileURLToPath(new URL('../dist/', import.meta.url)) });
    await writeFile(new URL(`../dist/${metadataName}`, import.meta.url), JSON.stringify(metadata, null, 2) + '\n', 'utf8');
    console.log(JSON.stringify(metadata, null, 2));
  }
  console.log('Unsigned authoring package built; sign with tools/sign-package.ps1 before installation.');
} catch (failure) { console.error(`Build failed: ${failure.message}`); process.exitCode = 1; }
