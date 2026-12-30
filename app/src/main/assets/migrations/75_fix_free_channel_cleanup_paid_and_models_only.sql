-- 75 号修正 74 第二条 UPDATE 的两处口径（74 已随 rc.24/rc.25 发布，
-- 历史文件冻结不改；已在 74 上被误清的付费 Key/代理无法由迁移找回，
-- 本条只保证此后升级/存量条目不再被误清，并补上漏清的副本形态）。
-- 1) 付费保留：aiapi 填 Key（apiKey/apiKeys 任一非空）是付费通道，
--    与 AIProviderConfig.sanitized 的付费保留口径一致——选中 huli-free
--    带 Key/代理/脚本参数一律不清；档案仍为 hulicode 时转自定义
--    （vendor_profile_id 置空），与 sanitized 的档案转换一致。
--    旧登录 id（huli-gateway）不享受付费保留：sanitized 对其仍按存量
--    账号供应商改写，故此处也不转档案。
UPDATE `ai_providers` SET
  `vendor_profile_id` = NULL
WHERE `id` <> 'huli-gateway'
  AND `vendor_profile_id` = 'hulicode'
  AND (`apiKey` <> '' OR `apiKeys` <> '')
  AND (
    lower(`baseUrl`) = 'https://aiapi.huliaiya.icu'
    OR lower(`baseUrl`) LIKE 'https://aiapi.huliaiya.icu/%'
    OR lower(`baseUrl`) LIKE 'https://aiapi.huliaiya.icu:%'
    OR lower(`baseUrl`) LIKE 'https://aiapi.huliaiya.icu?%'
    OR lower(`baseUrl`) LIKE 'https://aiapi.huliaiya.icu#%'
    OR lower(`baseUrl`) LIKE 'https://%@aiapi.huliaiya.icu%'
  );
-- 2) 免费条目驻留秘密清理（74 第二条的修正版重跑）：只清无 Key 的
--    免费条目；模型锁定除 default/selected 为 huli-free 外，补上
--    models-only 副本（default/selected 为空、models 恰为 ["huli-free"]），
--    此前这类副本的 scriptParams/面板脚本/代理漏清。
UPDATE `ai_providers` SET
  `multiKeyEnabled` = 0,
  `baseUrl` = 'https://aiapi.huliaiya.icu',
  `balanceScriptPath` = '',
  `scriptParams` = '',
  `proxyEnabled` = 0,
  `proxyHost` = '',
  `proxyPort` = 0,
  `proxyUsername` = '',
  `proxyPassword` = '',
  `vendor_profile_id` = 'hulicode'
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
  AND (
    `scriptParams` <> ''
    OR `balanceScriptPath` <> ''
    OR `proxyEnabled` <> 0 OR `proxyHost` <> '' OR `proxyPort` <> 0
    OR `proxyUsername` <> '' OR `proxyPassword` <> ''
    OR lower(`baseUrl`) <> 'https://aiapi.huliaiya.icu'
  );
