// 构建前自动生成「只显示最新一个版本」的更新日志。
// 拉取 GitHub 最新 Release（含 prerelease，按版本号取最新）写入中英文 changelog 页；
// 拉取失败/无网络时保留仓库内静态回退内容；静态版本比最新 Release 更新时（如新版构建中）也保留静态。
import { readFileSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const zhPath = join(here, '..', 'docs', 'guide', 'changelog.md')
const enPath = join(here, '..', 'docs', 'en', 'guide', 'changelog.md')
const DEFAULT_API = 'https://api.github.com/repos/huliaiya/huliCode/releases?per_page=20'
// 环境变量只能指向本仓库的 GitHub Releases API，防止构建环境被改指向任意数据源注入更新日志
const API = (() => {
  const raw = process.env.HULICODE_RELEASES_API
  if (!raw) return DEFAULT_API
  try {
    const u = new URL(raw)
    if (u.protocol === 'https:' && u.hostname === 'api.github.com'
      && u.pathname.startsWith('/repos/huliaiya/huliCode/releases')) return raw
  } catch { /* fall through */ }
  console.log('[changelog] ignoring non-allowlisted HULICODE_RELEASES_API')
  return DEFAULT_API
})()

/**
 * SemVer 比较：主.次.修相同则正式版 > 预发布版（1.22.2 > 1.22.2-rc.999），
 * 预发布段逐段比、数字段按数值（rc.112 > rc.99）。
 * 旧实现把所有数字抽出来比，会把 rc.112 误判为大于同号正式版。
 */
export function compareVersion(a, b) {
  const parse = (v) => {
    const clean = String(v).trim().replace(/^v/i, '').split('+')[0]
    const dash = clean.indexOf('-')
    return {
      core: (dash < 0 ? clean : clean.slice(0, dash)).split('.').map((n) => Number(n) || 0),
      pre: dash < 0 ? '' : clean.slice(dash + 1),
    }
  }
  const pa = parse(a)
  const pb = parse(b)
  for (let i = 0; i < Math.max(pa.core.length, pb.core.length); i++) {
    const d = (pa.core[i] || 0) - (pb.core[i] || 0)
    if (d) return d
  }
  if (!pa.pre && pb.pre) return 1
  if (pa.pre && !pb.pre) return -1
  const seg = (pre) => pre.match(/[A-Za-z]+|\d+/g) || []
  const sa = seg(pa.pre)
  const sb = seg(pb.pre)
  for (let i = 0; i < Math.max(sa.length, sb.length); i++) {
    const x = sa[i] || ''
    const y = sb[i] || ''
    if (x === y) continue
    const xn = /^\d+$/.test(x) ? Number(x) : null
    const yn = /^\d+$/.test(y) ? Number(y) : null
    if (xn !== null && yn !== null) return xn - yn
    if (!x) return -1
    if (!y) return 1
    if (xn !== null) return -1
    if (yn !== null) return 1
    return x.toLowerCase() < y.toLowerCase() ? -1 : 1
  }
  return 0
}

/** Release 是否已挂齐 arm64 与 x86_64 两个 APK（双架构分开发版的完整标志）。 */
export function hasBothArchApks(release) {
  const names = (release.assets || []).map((a) => a.name.toLowerCase())
  return names.some((n) => n.endsWith('-arm64.apk'))
    && names.some((n) => n.endsWith('-x86_64.apk'))
}

/** 净化 Release body：VitePress 允许 md 内 HTML/Vue，发布说明被注入不得在文档站执行脚本/改版面。 */
export function sanitizeReleaseBody(body) {
  return String(body || '')
    .replace(/<(script|iframe|object|embed|form|style|link|meta|base)\b[\s\S]*?(?:<\/\1\s*>|\/>|>)/gi, '')
    .replace(/\son\w+\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)/gi, '')
    .replace(/(href|src)\s*=\s*(["'])\s*javascript:[^"']*\2/gi, '$1=$2#$2')
    .replace(/\]\(\s*javascript:[^)]*\)/gi, '](#)')
    .replace(/\{\{/g, '{\u200b{')
    .replace(/<([A-Z][A-Za-z0-9]*)(\s|>)/g, '&lt;$1$2')
}

/** 按版本号（而非发布时间）选最新 Release：旧分支热修复后发不得顶掉新版日志。 */
export function pickLatestRelease(releases) {
  return (Array.isArray(releases) ? releases : [])
    .filter((r) => r && !r.draft && r.published_at && r.tag_name)
    .sort((a, b) => compareVersion(b.tag_name, a.tag_name)
      || String(b.published_at).localeCompare(String(a.published_at)))[0] || null
}

function escapeMdText(text) {
  return String(text).replace(/([\[\]])/g, '\\$1')
}

function isAllowedAssetUrl(url) {
  try {
    const u = new URL(url)
    return u.protocol === 'https:' && u.hostname === 'github.com'
      && u.pathname.startsWith('/huliaiya/huliCode/releases/download/')
  } catch { return false }
}

/** 静态回退页里声明的最新版本（首个 ## 标题）。 */
function staticVersion() {
  try {
    const m = readFileSync(zhPath, 'utf8').match(/^##\s+v?([\w.-]+)/m)
    return m ? m[1] : null
  } catch {
    return null
  }
}

function render(release, lang) {
  const version = release.tag_name.replace(/^v/, '')
  const date = (release.published_at || '').slice(0, 10)
  const apks = (release.assets || []).filter((a) => a.name.endsWith('.apk'))
    .sort((a, b) => a.name.localeCompare(b.name))
  // 去掉 GitHub 自动生成的 Full Changelog 对比行，避免页面出现旧版本号，只留最新版。
  const body = sanitizeReleaseBody(release.body || '')
    .split('\n')
    .filter((l) => !/^\*\*Full Changelog\*\*/.test(l.trim()))
    .join('\n')
    .trim()
  const t = lang === 'zh'
    ? {
        title: '更新日志',
        desc: 'HuliCode 最新版本的更新内容（只显示最新一个版本，构建时自动同步 GitHub Release）。',
        pre: '预发布版',
        stable: '正式版',
        published: '发布于',
        download: '下载',
        noNotes: '本次更新未提供更新说明。',
        history: '历史版本见',
      }
    : {
        title: 'Changelog',
        desc: 'Latest HuliCode release only, synced automatically from GitHub Releases at build time.',
        pre: 'Pre-release',
        stable: 'Stable',
        published: 'Published',
        download: 'Download',
        noNotes: 'No release notes provided.',
        history: 'Older versions:',
      }
  const lines = [
    '---',
    `title: ${t.title}`,
    `description: ${t.desc}`,
    '---',
    '',
    `# ${t.title}`,
    '',
    `## ${version}`,
    '',
    `${release.prerelease ? t.pre : t.stable} · ${t.published} ${date}`,
    '',
  ]
  if (apks.length) {
    lines.push(`### ${t.download}`, '')
    for (const a of apks) {
      if (!isAllowedAssetUrl(a.browser_download_url)) continue
      const mb = (a.size / 1048576).toFixed(1)
      lines.push(`- [${escapeMdText(a.name)}](${a.browser_download_url})（${mb} MB）`)
    }
    lines.push('')
  }
  if (lang === 'en' && /[\u4e00-\u9fff]/.test(body)) {
    lines.push('> Release notes below are provided in Chinese in the original release.', '')
  }
  lines.push(body || t.noNotes, '')
  lines.push(`${t.history} [GitHub Releases](https://github.com/huliaiya/huliCode/releases)`, '')
  return lines.join('\n')
}

async function main() {
  if (process.env.HULICODE_DOCS_OFFLINE === '1') {
    console.log('[changelog] offline mode, keeping static fallback')
    return
  }
  let releases
  try {
    const res = await fetch(API, {
      headers: { accept: 'application/vnd.github+json', 'user-agent': 'hulicode-docs' },
      signal: AbortSignal.timeout(15000),
    })
    if (!res.ok) throw new Error(`HTTP ${res.status}`)
    releases = await res.json()
  } catch (e) {
    console.log(`[changelog] fetch failed (${e.message}), keeping static fallback`)
    return
  }
  const latest = pickLatestRelease(releases)
  if (!latest) {
    console.log('[changelog] no release found, keeping static fallback')
    return
  }
  const latestVersion = latest.tag_name.replace(/^v/, '')
  const fallback = staticVersion()
  if (fallback && compareVersion(fallback, latestVersion) > 0) {
    console.log(`[changelog] static ${fallback} is newer than latest release ${latestVersion}, keeping static`)
    return
  }
  // 双架构分开构建时 Release 可能先只有一个 APK（另一架构还在构建/失败待补）：
  // 未挂齐 arm64 + x86_64 前不采纳新版，保留静态回退，避免更新日志只挂单架构下载。
  if (!hasBothArchApks(latest)) {
    const apkCount = (latest.assets || []).filter((a) => a.name.endsWith('.apk')).length
    console.log(`[changelog] latest release ${latestVersion} has only ${apkCount} apk(s) so far, keeping static`)
    return
  }
  writeFileSync(zhPath, render(latest, 'zh'))
  writeFileSync(enPath, render(latest, 'en'))
  console.log(`[changelog] updated to latest release ${latest.tag_name} (only this version shown)`)
}

// 直接运行才拉取；被单测 import 时只暴露纯函数。
if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  await main()
}
