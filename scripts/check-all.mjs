#!/usr/bin/env node
/**
 * 本地/PR 质量门禁汇总：把仓库已有的 check 脚本与离线自测一次跑完。
 * （当前仓库没有 PR CI 工作流，发版工作流按既定策略跳过测试；
 *  提交前请跑本脚本，未来的 PR CI 也应直接调用它。）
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
  ['远程数据文件钉扎', 'python3', ['scripts/check-data-files.py']],
  ['迁移版本对账', 'python3', ['scripts/check_migrations.py']],
  ['容器镜像解析自测', 'python3', ['scripts/sync-container-images.py', '--self-test']],
  ['docs-site 单测', 'node', ['--test', 'docs-site/scripts/fetch-latest-release.test.mjs']],
];

let failed = 0;
for (const [name, cmd, args] of steps) {
  const result = spawnSync(cmd, args, { cwd: root, stdio: 'inherit' });
  if (result.status !== 0) {
    failed += 1;
    console.error(`✗ ${name} 失败（退出码 ${result.status}）`);
  } else {
    console.log(`✓ ${name}`);
  }
}
if (failed > 0) {
  console.error(`\n${failed} / ${steps.length} 项检查失败`);
  process.exit(1);
}
console.log(`\n全部 ${steps.length} 项检查通过`);
