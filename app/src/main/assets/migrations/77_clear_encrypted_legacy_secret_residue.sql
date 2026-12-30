-- 77 号补清 73/74 的密文字段 LIKE 盲区。
-- 背景：apiKey/apiKeys/customHeaders/scriptParams/proxyPassword 落库为
-- Keystore 密文（HULICODEENC1: 前缀）时，73/74 里对明文内容的 LIKE
-- 判定（鉴权头名、多 Key 覆盖地址指向旧网关等）看不见密文内部，
-- 旧账号令牌可能残留。启动侧 SecretEncryptionMigrator 会解密后判定
-- 并整行清理，本条是 SQL 侧 fail-closed 兜底（迁移先于启动清理跑）：
-- 1) 旧登录 id 或主地址指向旧网关双入口的行：无论令牌列是明文还是
--    密文，一律改写为免费预设并清全部秘密列（与 73/74 第一条同口径，
--    不再要求先判定带令牌——这类行本身就是存量账号条目）。
-- 2) 免费主机 + 免费模型且无 Key 的条目：清 customHeaders/userAgent
--    等附带秘密列（75 号第二条漏了这两列）。
-- 注意：已在 v1.22.3-rc.24/rc.25（73/74）被误清的 aiapi 付费 Key
-- 无法由本条或任何后续迁移找回，只能重新填写；未升级到该版本的
-- 设备由 PaidProviderRescue 快照 + 76 号恢复保住。
UPDATE `ai_providers` SET
  `name` = '免费模型',
  `type` = 'OPENAI',
  `apiKey` = '',
  `multiKeyEnabled` = 0,
  `apiKeys` = '',
  `keySwitchStatusCodes` = '',
  `maxConcurrentRequests` = 2,
  `baseUrl` = 'https://aiapi.huliaiya.icu',
  `defaultModel` = 'huli-free',
  `models` = '["huli-free"]',
  `selectedModel` = 'huli-free',
  `useFullUrl` = 0,
  `useResponseApi` = 0,
  `useResponseWebSocket` = 0,
  `balanceScriptPath` = '',
  `userAgent` = '',
  `customHeaders` = '',
  `proxyEnabled` = 0,
  `proxyHost` = '',
  `proxyPort` = 0,
  `proxyUsername` = '',
  `proxyPassword` = '',
  `scriptParams` = '',
  `vendor_profile_id` = 'hulicode'
WHERE `id` = 'huli-gateway'
  OR lower(`baseUrl`) = 'https://gateway.huliaiya.icu'
  OR lower(`baseUrl`) LIKE 'https://gateway.huliaiya.icu/%'
  OR lower(`baseUrl`) LIKE 'https://gateway.huliaiya.icu:%'
  OR lower(`baseUrl`) LIKE 'https://gateway.huliaiya.icu?%'
  OR lower(`baseUrl`) LIKE 'https://gateway.huliaiya.icu#%'
  OR lower(`baseUrl`) LIKE 'https://%@gateway.huliaiya.icu%'
  OR lower(`baseUrl`) = 'http://gateway.huliaiya.icu'
  OR lower(`baseUrl`) LIKE 'http://gateway.huliaiya.icu/%'
  OR lower(`baseUrl`) LIKE 'http://gateway.huliaiya.icu:%'
  OR lower(`baseUrl`) LIKE 'http://%@gateway.huliaiya.icu%'
  OR lower(`baseUrl`) = 'https://huli-gateway.huli-1ec.workers.dev'
  OR lower(`baseUrl`) LIKE 'https://huli-gateway.huli-1ec.workers.dev/%'
  OR lower(`baseUrl`) LIKE 'https://huli-gateway.huli-1ec.workers.dev:%'
  OR lower(`baseUrl`) LIKE 'https://huli-gateway.huli-1ec.workers.dev?%'
  OR lower(`baseUrl`) LIKE 'https://huli-gateway.huli-1ec.workers.dev#%'
  OR lower(`baseUrl`) LIKE 'https://%@huli-gateway.huli-1ec.workers.dev%'
  OR lower(`baseUrl`) = 'http://huli-gateway.huli-1ec.workers.dev'
  OR lower(`baseUrl`) LIKE 'http://huli-gateway.huli-1ec.workers.dev/%'
  OR lower(`baseUrl`) LIKE 'http://huli-gateway.huli-1ec.workers.dev:%'
  OR lower(`baseUrl`) LIKE 'http://%@huli-gateway.huli-1ec.workers.dev%';
UPDATE `ai_providers` SET
  `customHeaders` = '',
  `userAgent` = ''
WHERE `apiKey` = '' AND `apiKeys` = ''
  AND (
    `defaultModel` = 'huli-free'
    OR `selectedModel` = 'huli-free'
    OR (
      trim(`defaultModel`) = '' AND trim(`selectedModel`) = ''
      AND replace(`models`, ' ', '') = '["huli-free"]'
    )
  )
  AND (
    lower(`baseUrl`) = 'https://aiapi.huliaiya.icu'
    OR lower(`baseUrl`) LIKE 'https://aiapi.huliaiya.icu/%'
    OR lower(`baseUrl`) LIKE 'https://aiapi.huliaiya.icu:%'
    OR lower(`baseUrl`) LIKE 'https://aiapi.huliaiya.icu?%'
    OR lower(`baseUrl`) LIKE 'https://aiapi.huliaiya.icu#%'
    OR lower(`baseUrl`) LIKE 'https://%@aiapi.huliaiya.icu%'
  )
  AND (`customHeaders` <> '' OR `userAgent` <> '');
