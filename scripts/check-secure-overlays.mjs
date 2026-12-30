#!/usr/bin/env node
/**
 * 禁止截屏弹层门禁：Compose Dialog/BottomSheet/Popup/DropdownMenu 是
 * 独立窗口，不继承主窗口 FLAG_SECURE。裸用这些组件的文件必须调用
 * SecureOverlayWindowEffect（或走已接该效应的中央入口
 * AdaptiveModalBottomSheet/AppDropdownMenu），否则截图/录屏会拍到
 * 弹层内容。确属非敏感且已评估的例外在文件内写
 * `secure-overlay-exempt: <原因>` 显式豁免，禁止静默漏接。
 */
import { readdirSync, readFileSync, statSync } from 'node:fs';
import { dirname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const srcRoot = join(root, 'app/src/main/java');
const BARE = /\b(AlertDialog|ModalBottomSheet|DropdownMenu|Popup|Dialog)\s*\(/g;
const WRAPPER_DEFS = new Set([
  'SecureOverlayWindow.kt',
]);

function walk(dir, out = []) {
  for (const name of readdirSync(dir)) {
    const path = join(dir, name);
    if (statSync(path).isDirectory()) walk(path, out);
    else if (name.endsWith('.kt')) out.push(path);
  }
  return out;
}

let failures = 0;
for (const file of walk(srcRoot)) {
  const base = file.split('/').pop();
  if (WRAPPER_DEFS.has(base)) continue;
  const text = readFileSync(file, 'utf8');
  // 中央入口定义文件自身接了效应或转调已接入口，按文件名豁免定义处。
  const definesWrapper = /fun\s+(AdaptiveModalBottomSheet|AppDropdownMenu)\b/.test(text);
  const matches = [...text.matchAll(BARE)]
    .filter((m) => !/fun\s+$/.test(text.slice(Math.max(0, m.index - 8), m.index)));
  if (matches.length === 0) continue;
  if (definesWrapper) continue;
  if (text.includes('SecureOverlayWindowEffect')) continue;
  if (text.includes('secure-overlay-exempt:')) continue;
  failures += 1;
  console.error(
    `✗ ${relative(root, file)} 裸用弹层组件 (${[...new Set(matches.map((m) => m[1]))].join(', ')}) ` +
    '但未调用 SecureOverlayWindowEffect；请接入效应、改走中央入口，或写 secure-overlay-exempt: 原因'
  );
}
if (failures > 0) {
  console.error(`\n${failures} 个文件弹层未接禁止截屏效应`);
  process.exit(1);
}
console.log('secure overlay check ok');
