#!/usr/bin/env node
/**
 * 对账插件页面桥的统一 dispatcher、页面专属分支与页面 SDK 调用点。
 *
 * 公共页面能力由 `PluginHostApiDispatcher.dispatchInternal` 提供；普通页面和浮层桥只保留
 * 各自的生命周期与权限专属方法。页面 SDK 调用但三者都没有实现时是运行期硬错误。
 *
 * 用法：node scripts/check-page-bridge.mjs
 * 退出码：0 一致；1 有硬错误或解析失败。
 */

import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const HOST_BRIDGES = [
  'app/src/main/java/com/hulicode/feature/plugin/presentation/PluginWebBridge.kt',
  'app/src/main/java/com/hulicode/feature/plugin/overlay/PluginOverlayBridge.kt',
  'app/src/main/java/com/hulicode/feature/plugin/runtime/PluginHostApiDispatcher.kt'
];
const PAGE_SDK = 'app/src/main/assets/plugin-ui/hulicode.js';

/**
 * 从 startIndex 处的第一个 '{' 起找配对的 '}'，正确跳过 Kotlin 字符串
 * （含模板/转义）、字符字面量、行注释与嵌套块注释，避免字符串/注释里
 * 的花括号截断函数体。返回 [bodyStart, bodyEndExclusive] 或 null。
 */
function matchingBraceBody(source, startIndex) {
  const bodyStart = source.indexOf('{', startIndex);
  if (bodyStart < 0) return null;
  let depth = 0;
  let i = bodyStart;
  while (i < source.length) {
    const c = source[i];
    const next = source[i + 1] || '';
    if (c === '/' && next === '/') {
      while (i < source.length && source[i] !== '\n') i += 1;
      continue;
    }
    if (c === '/' && next === '*') {
      let commentDepth = 1;
      i += 2;
      while (i < source.length && commentDepth > 0) {
        if (source[i] === '/' && source[i + 1] === '*') { commentDepth += 1; i += 2; }
        else if (source[i] === '*' && source[i + 1] === '/') { commentDepth -= 1; i += 2; }
        else i += 1;
      }
      continue;
    }
    if (c === '"' && source.startsWith('"""', i)) {
      const end = source.indexOf('"""', i + 3);
      i = end < 0 ? source.length : end + 3;
      continue;
    }
    if (c === '"' || c === "'") {
      const quote = c;
      i += 1;
      while (i < source.length && source[i] !== quote) {
        if (source[i] === '\\') i += 1;
        i += 1;
      }
      i += 1;
      continue;
    }
    if (c === '{') depth += 1;
    else if (c === '}' && --depth === 0) return source.slice(bodyStart, i + 1);
    i += 1;
  }
  return null;
}

function collectDispatchBodies(source) {
  const bodies = [];
  for (const match of source.matchAll(/fun (dispatchInternal|dispatch)\s*\(/g)) {
    const body = matchingBraceBody(source, match.index);
    if (body) bodies.push(body);
  }
  return bodies;
}

function collectKotlinMethods(file) {
  const source = readFileSync(join(root, file), 'utf8');
  const bodies = collectDispatchBodies(source);
  const methods = new Set();
  for (const body of bodies) {
    for (const line of body.split('\n')) {
      const branch = line.match(/^\s*((?:"[A-Za-z][A-Za-z0-9_.]*"\s*,\s*)*"[A-Za-z][A-Za-z0-9_.]*")\s*->/);
      if (!branch) continue;
      for (const name of branch[1].matchAll(/"([A-Za-z][A-Za-z0-9_.]*)"/g)) methods.add(name[1]);
    }
  }
  return { methods, error: bodies.length === 0 ? `未找到 dispatch 函数：${file}` : null };
}

function collectPageSdkCalls(file) {
  const source = readFileSync(join(root, file), 'utf8');
  const calls = new Set();
  for (const match of source.matchAll(/call\(\s*'([A-Za-z][\w.]*)'/g)) calls.add(match[1]);
  return calls;
}

function main() {
  const problems = [];
  const hostMethods = new Set();
  HOST_BRIDGES.forEach((file) => {
    const { methods, error } = collectKotlinMethods(file);
    if (error) problems.push(error);
    methods.forEach((method) => hostMethods.add(method));
  });
  const pageCalls = collectPageSdkCalls(PAGE_SDK);
  if (pageCalls.size === 0) problems.push(`未从 ${PAGE_SDK} 解析到任何 call(...)`);
  const unimplemented = [...pageCalls].filter((method) => !hostMethods.has(method)).sort();
  if (unimplemented.length > 0) {
    problems.push(`页面 SDK 调用但宿主没有对应分支：\n${unimplemented.map((m) => `  - ${m}`).join('\n')}`);
  }
  if (problems.length > 0) {
    console.error('插件页面桥不一致：');
    problems.forEach((problem) => console.error(`\n${problem}`));
    process.exit(1);
  }
  console.log(`插件页面桥一致：宿主 ${hostMethods.size} 个分支，页面 SDK ${pageCalls.size} 个调用点`);
}

main();
