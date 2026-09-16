#!/usr/bin/env node
// Generates template SVG image sets in Assets.xcassets from lucide-react icon modules.
//
// The Pubky design library uses Lucide icons (same as the web app). Given a lucide-react
// install (e.g. the web app's node_modules) this writes one `Icon<Name>.imageset` per icon so
// SwiftUI can render `Image(.iconTag)` with template tinting.
//
// Usage: node scripts/import-lucide-icons.mjs <path-to-lucide-react> <icon-name>...
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const [lucideDir, ...names] = process.argv.slice(2);
if (!lucideDir || names.length === 0) {
  console.error('usage: import-lucide-icons.mjs <lucide-react dir> <icon-name>...');
  process.exit(2);
}

const assets = join(import.meta.dirname, '..', 'PubkyApp', 'Resources', 'Assets.xcassets');
const pascal = (name) => name.split('-').map((part) => part[0].toUpperCase() + part.slice(1)).join('');

for (const name of names) {
  const source = readFileSync(join(lucideDir, 'dist', 'esm', 'icons', `${name}.mjs`), 'utf8');
  const match = source.match(/const __iconNode = (\[[\s\S]*?\]);\n/);
  if (!match) throw new Error(`no icon node in ${name}`);
  const nodes = new Function(`return ${match[1]}`)();
  const body = nodes
    .map(([tag, attrs]) => {
      const attributes = Object.entries(attrs)
        .filter(([key]) => key !== 'key')
        .map(([key, value]) => `${key}="${String(value).replace('currentColor', '#000000')}"`)
        .join(' ');
      return `  <${tag} ${attributes}/>`;
    })
    .join('\n');
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="#000000" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">\n${body}\n</svg>\n`;

  const setName = `Icon${pascal(name)}`;
  const dir = join(assets, `${setName}.imageset`);
  mkdirSync(dir, { recursive: true });
  writeFileSync(join(dir, `${name}.svg`), svg);
  writeFileSync(
    join(dir, 'Contents.json'),
    JSON.stringify(
      {
        images: [{ filename: `${name}.svg`, idiom: 'universal' }],
        info: { author: 'xcode', version: 1 },
        properties: { 'preserves-vector-representation': true, 'template-rendering-intent': 'template' },
      },
      null,
      2,
    ) + '\n',
  );
  console.log(`wrote ${setName}`);
}
