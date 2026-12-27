#!/usr/bin/env node
/**
 * 对账统一宿主 dispatcher 与插件 SDK 的进程侧方法表。
 *
 * 统一 dispatcher 的 `dispatchInternal` 分支是进程侧能力的唯一事实源；
 * `plugins/sdk/types/host.d.ts` 的 `HostMethodMap` 是插件作者看到的声明的唯一事实源。
 *
 * 用法：node scripts/check-host-methods.mjs
 * 退出码：0 一致；1 有差异或解析失败。
 */

import { readFileSync } from 'node:fs';
import { dirname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const HOST_KT = 'app/src/main/java/com/hulicode/feature/plugin/runtime/PluginHostApiDispatcher.kt';
const SDK_DTS = 'plugins/sdk/types/host.d.ts';
const DTS_PATTERN = /^\s*'(host\.[A-Za-z0-9_.]+)'\s*:/gm;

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

function dispatchInternalBody(source) {
  const start = source.indexOf('fun dispatchInternal(');
  return start < 0 ? null : matchingBraceBody(source, start);
}

function collectHostMethods() {
  const source = readFileSync(join(root, HOST_KT), 'utf8');
  const body = dispatchInternalBody(source);
  if (!body) return { methods: new Set(), error: `未找到 dispatchInternal：${HOST_KT}` };
  const methods = new Set();
  for (const line of body.split('\n')) {
    const branch = line.match(/^\s*((?:"[A-Za-z][A-Za-z0-9_.]*"\s*,\s*)*"[A-Za-z][A-Za-z0-9_.]*")\s*->/);
    if (!branch) continue;
    for (const name of branch[1].matchAll(/"([A-Za-z][A-Za-z0-9_.]*)"/g)) methods.add(`host.${name[1]}`);
  }
  return { methods, error: null };
}

// 启用即生效（低危）方法显式清单：新增宿主方法必须先做能力分类——
// 要么进 dispatcher 的 requiredCapability/RUNTIME_METHODS（高危/运行时门禁），
// 要么加到这里并同步更新插件指南的能力表；否则本脚本失败，防止新方法默认无门禁上线。
const ENABLE_EFFECTIVE_METHODS = new Set([
  'fs.read', 'fs.write', 'fs.list', 'fs.delete', 'fs.stat', 'fs.mkdir', 'fs.rename',
  'fs.copy', 'fs.append', 'fs.readBinary', 'fs.writeBinary',
  'app.isForeground', 'app.info', 'notify', 'tip',
  'overlay.create', 'overlay.update', 'overlay.close', 'overlay.postMessage',
  'chat.listSessions', 'chat.createSession', 'chat.listMessages', 'chat.sendMessage',
  'chat.setDraft', 'chat.stop', 'chat.openSession', 'chat.getSession',
  'chat.renameSession', 'chat.pinSession', 'chat.deleteSession', 'chat.getRunState',
  'chat.waitForRun', 'chat.listApprovals',
  'providers.register', 'providers.unregister', 'providers.setBaseUrl',
  'providers.listModels', 'providers.addModel', 'providers.deleteModel',
  'providers.setModelContext', 'providers.setApiKey',
  'clipboard.read', 'clipboard.write', 'share.text', 'ui.openUrl', 'log',
  'secrets.get', 'secrets.set', 'secrets.delete', 'secrets.list',
  'tools.list', 'permissions.request', 'permissions.cancel', 'tools.execute',
  'tools.pending', 'http.request', 'ports.forward', 'ports.close', 'ports.list',
  'workspaces.upsert', 'workspaces.remove', 'workspaces.set'
]);

function collectClassifiedMethods() {
  const source = readFileSync(join(root, HOST_KT), 'utf8');
  const classified = new Set(ENABLE_EFFECTIVE_METHODS);
  // requiredCapability 的前缀门禁与显式集合
  const prefixes = [...source.matchAll(/name\.startsWith\("([A-Za-z]+\.)"\)/g)].map((m) => m[1]);
  const runtimeBlock = source.match(/RUNTIME_METHODS = setOf\(([\s\S]*?)\)/);
  const runtime = runtimeBlock ? [...runtimeBlock[1].matchAll(/"([A-Za-z][A-Za-z0-9_.]*)"/g)].map((m) => m[1]) : [];
  const resolveBlock = source.match(/name in setOf\(\s*"chat\.resolveToolApproval"[\s\S]*?\) -> PluginCapability\.HOOK_TRANSFORM/);
  const gated = resolveBlock ? [...resolveBlock[0].matchAll(/"([A-Za-z][A-Za-z0-9_.]*)"/g)].map((m) => m[1]) : [];
  if (source.includes('name == "mcp.status"')) gated.push('mcp.status');
  return { classified, prefixes, runtime: new Set(runtime), gated: new Set(gated) };
}

function collectDeclaredMethods() {
  const source = readFileSync(join(root, SDK_DTS), 'utf8');
  const methods = new Set();
  for (const match of source.matchAll(DTS_PATTERN)) methods.add(match[1]);
  return methods;
}

function main() {
  const { methods: hostMethods, error } = collectHostMethods();
  const declaredMethods = collectDeclaredMethods();
  const problems = [];
  if (error) problems.push(error);
  if (hostMethods.size === 0) problems.push(`未从 ${HOST_KT} 解析到任何方法，正则可能已失效`);
  if (declaredMethods.size === 0) problems.push(`未从 ${SDK_DTS} 解析到任何 HostMethodMap 键，正则可能已失效`);

  const processOnlyMethods = new Set([...hostMethods].filter((method) => method !== 'host.log.write'));
  const missingInSdk = [...processOnlyMethods].filter((m) => !declaredMethods.has(m)).sort();
  const missingInHost = [...declaredMethods].filter((m) => !hostMethods.has(m)).sort();
  if (missingInSdk.length > 0) {
    problems.push(`宿主已实现但 SDK 未声明：\n${missingInSdk.map((m) => `  - ${m}`).join('\n')}`);
  }
  if (missingInHost.length > 0) {
    problems.push(`SDK 声明但宿主没有对应分支：\n${missingInHost.map((m) => `  - ${m}`).join('\n')}`);
  }
  const { classified, prefixes, runtime, gated } = collectClassifiedMethods();
  const unclassified = [...hostMethods]
    .map((m) => m.replace(/^host\./, ''))
    .filter((name) => name !== 'log.write' && !classified.has(name) && !runtime.has(name)
      && !gated.has(name) && !prefixes.some((prefix) => name.startsWith(prefix)))
    .sort();
  if (unclassified.length > 0) {
    problems.push(`宿主方法未做能力分类（新方法默认无门禁）：\n${unclassified.map((m) => `  - ${m}`).join('\n')}\n请进 requiredCapability/RUNTIME_METHODS，或加入 ENABLE_EFFECTIVE_METHODS 并同步插件指南能力表`);
  }
  const staleAllowlist = [...classified].filter((name) => !hostMethods.has(`host.${name}`)).sort();
  if (staleAllowlist.length > 0) {
    problems.push(`ENABLE_EFFECTIVE_METHODS 有已不存在的方法：${staleAllowlist.join(', ')}`);
  }
  if (problems.length > 0) {
    console.error(`插件 host 方法表不一致（${relative(root, join(root, SDK_DTS))}）：\n`);
    for (const problem of problems) console.error(`\n${problem}`);
    process.exit(1);
  }
  console.log(`插件 host 方法表一致：宿主 ${processOnlyMethods.size} 个方法，SDK 声明 ${declaredMethods.size} 个`);
}

main();
