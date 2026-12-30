#!/usr/bin/env node
/**
 * 本地/PR 质量门禁汇总：把仓库已有的 check 脚本与离线自测一次跑完。
 * 现状：CI 尚未接入本脚本（ci.yml 待落地），目前靠本地手动跑；
 * steps 已含 check-secure-overlays 与两 Worker 单测，红了就是真红，别当已过门禁。
 *
 * 用法：node scripts/check-all.mjs
 * 退出码：0 全部通过；1 有一项失败（继续跑完其余项后汇总）。
 */
import { spawnSync } from 'node:child_process';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');

const steps = [
  ['host 方法表+能力分类', 'node', ['scripts/check-host-methods.mjs']],
  ['页面桥对账', 'node', ['scripts/check-page-bridge.mjs']],
  ['插件清单 schema', 'node', ['scripts/check-plugin-manifests.mjs']],
  ['插件 SDK 单测', 'node', ['--test', 'scripts/test-plugin-sdk.cjs']],
  ['插件工具委托单测', 'node', ['--test', 'scripts/test-plugin-tool-delegate.cjs']],
  ['远程数据文件钉扎', 'python3', ['scripts/check-data-files.py']],
  ['预编译二进制来源清单', 'python3', ['scripts/check-binary-provenance.py']],
  ['迁移版本对账', 'python3', ['scripts/check_migrations.py']],
  ['容器镜像解析自测', 'python3', ['scripts/sync-container-images.py', '--self-test']],
  // 文件体积只提示不阻塞（脚本退出码恒 0），纳入汇总避免长尾文件无人看。
  ['源码文件体积预警', 'python3', ['scripts/check-file-growth.py']],
  ['docs-site 单测', 'node', ['--test', 'docs-site/scripts/fetch-latest-release.test.mjs']],
  ['禁止截屏弹层门禁', 'node', ['scripts/check-secure-overlays.mjs']],
  ['free-proxy Worker 单测', 'npm', ['--prefix', 'cloudflare/hulicode-free-proxy', 'test']],
  ['gitee-oauth Worker 单测', 'npm', ['--prefix', 'cloudflare/gitee-oauth-proxy', 'test']],
];

let failed = 0;
for (const [name, cmd, args] of steps) {
  const result = spawnSync(cmd, args, { cwd: root, stdio: 'inherit' });
  if (result.error || result.status !== 0) {
    failed += 1;
    console.error(
      `✗ ${name} 失败（${result.error ? result.error.message : `退出码 ${result.status}`}）`
    );
  } else {
    console.log(`✓ ${name}`);
  }
}
if (failed > 0) {
  console.error(`\n${failed} / ${steps.length} 项检查失败`);
  process.exit(1);
}
console.log(`\n全部 ${steps.length} 项检查通过`);
