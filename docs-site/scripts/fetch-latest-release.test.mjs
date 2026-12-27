import assert from 'node:assert/strict'
import test from 'node:test'
import { compareVersion, hasBothArchApks } from './fetch-latest-release.mjs'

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
