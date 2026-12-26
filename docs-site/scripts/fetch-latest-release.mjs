// 构建前自动生成「只显示最新一个版本」的更新日志。
// 拉取 GitHub 最新 Release（含 prerelease，按发布时间取最新）写入中英文 changelog 页；
// 拉取失败/无网络时保留仓库内静态回退内容；静态版本比最新 Release 更新时（如新版构建中）也保留静态。
import { readFileSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const zhPath = join(here, '..', 'docs', 'guide', 'changelog.md')
const enPath = join(here, '..', 'docs', 'en', 'guide', 'changelog.md')
const API = process.env.HULICODE_RELEASES_API
  || 'https://api.github.com/repos/huliaiya/huliCode/releases?per_page=20'

/** 版本号拆成数字段比较，如 1.22.2-rc.101 > 1.22.2-rc.100。 */
function versionParts(v) {
  return (String(v).match(/\d+/g) || []).map(Number)
}
function compareVersion(a, b) {
  const pa = versionParts(a)
  const pb = versionParts(b)
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const d = (pa[i] || 0) - (pb[i] || 0)
    if (d) return d
  }
  return 0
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
  // 去掉 GitHub 自动生成的 Full Changelog 对比行，避免页面出现旧版本号，只留最新版。
  const body = (release.body || '')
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
      const mb = (a.size / 1048576).toFixed(1)
      lines.push(`- [${a.name}](${a.browser_download_url})（${mb} MB）`)
    }
    lines.push('')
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
  const latest = (Array.isArray(releases) ? releases : [])
    .filter((r) => !r.draft && r.published_at)
    .sort((a, b) => b.published_at.localeCompare(a.published_at))[0]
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
  // 双架构分开构建时 Release 可能先只有一个 APK；静态同版已有双链接时保留静态，避免丢下载项。
  const apkCount = (latest.assets || []).filter((a) => a.name.endsWith('.apk')).length
  if (fallback && compareVersion(fallback, latestVersion) === 0 && apkCount < 2) {
    console.log(`[changelog] latest release ${latestVersion} has only ${apkCount} apk(s) so far, keeping static`)
    return
  }
  writeFileSync(zhPath, render(latest, 'zh'))
  writeFileSync(enPath, render(latest, 'en'))
  console.log(`[changelog] updated to latest release ${latest.tag_name} (only this version shown)`)
}

await main()
