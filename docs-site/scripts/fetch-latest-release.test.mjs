import assert from 'node:assert/strict'
import test from 'node:test'
import { compareVersion, hasBothArchApks, pickLatestRelease, sanitizeReleaseBody } from './fetch-latest-release.mjs'

test('rc 不大于同号正式版', () => {
  assert.ok(compareVersion('1.22.2-rc.112', '1.22.2') < 0)
  assert.ok(compareVersion('1.22.2', '1.22.2-rc.999') > 0)
  assert.ok(compareVersion('1.22.3-rc.1', '1.22.2') > 0)
})

test('rc 序号按数值比较', () => {
  assert.ok(compareVersion('1.22.2-rc.112', '1.22.2-rc.99') > 0)
  assert.equal(compareVersion('v1.22.2', '1.22.2'), 0)
})

test('双架构挂齐才算完整 Release', () => {
  const rel = (names) => ({ assets: names.map((name) => ({ name })) })
  assert.equal(hasBothArchApks(rel(['hulicode-v1-arm64.apk'])), false)
  assert.equal(hasBothArchApks(rel(['hulicode-v1-x86_64.apk'])), false)
  assert.equal(
    hasBothArchApks(rel(['hulicode-v1-arm64.apk', 'hulicode-v1-x86_64.apk'])),
    true,
  )
})

test('按版本号选最新，旧分支热修复后发不顶掉新版', () => {
  const rel = (tag, date) => ({ tag_name: tag, published_at: date, draft: false })
  assert.equal(pickLatestRelease([rel('v1.22.3', '2026-01-01'), rel('v1.22.2', '2026-02-01')]).tag_name, 'v1.22.3')
  assert.equal(pickLatestRelease([{ tag_name: 'v9.9.9', published_at: '2026-01-01', draft: true }]), null)
})

test('Release body 注入净化', () => {
  const dirty = '<script>alert(1)</script>hi <img src=x onerror=alert(1)> [x](javascript:alert(1)) {{ 1+1 }} <MyComp />'
  const clean = sanitizeReleaseBody(dirty)
  assert.doesNotMatch(clean, /<script|onerror|javascript:|\{\{|<MyComp/)
  assert.match(clean, /hi/)
})
