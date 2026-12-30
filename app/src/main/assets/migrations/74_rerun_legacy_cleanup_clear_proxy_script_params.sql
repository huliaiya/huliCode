-- 74 号重跑清理（73 已执行设备上补清 scriptParams 令牌与免费条目代理整组，
-- 并删账号体系孤儿表；语句幂等，新装/73 未跑设备同样适用）。
-- 存量账号供应商清理：旧登录落库的供应商（id=huli-gateway、主地址或多 Key
-- 覆盖地址指向已删除的账号网关双入口）且带账号令牌时，改写为免费模型
-- 预设并清空令牌/面板脚本/代理凭据，避免升级后继续把旧令牌发往旧网关。
-- 令牌形态：apiKey/apiKeys 列、鉴权类自定义头、代理密码、主地址与覆盖
-- 地址的 userinfo/查询令牌。旧 id 不因档案/地址已改免费而豁免（部分迁移
-- 可能只改档案地址却留着旧令牌）。主机按完整域名+分隔符匹配，不误伤
-- 子域名或仿冒后缀；无令牌的同名条目、只有非鉴权头的条目不动。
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
WHERE (
    `apiKey` <> '' OR `apiKeys` <> '' OR `proxyPassword` <> '' OR `scriptParams` <> ''
    OR (`customHeaders` <> '' AND (
      lower(`customHeaders`) LIKE '%authorization%'
      OR lower(`customHeaders`) LIKE '%x-auth-token%'
      OR lower(`customHeaders`) LIKE '%auth-token%'
      OR lower(`customHeaders`) LIKE '%api-key%'
      OR lower(`customHeaders`) LIKE '%apikey%'
      OR lower(`customHeaders`) LIKE '%private-token%'
      OR lower(`customHeaders`) LIKE '%access-token%'
      OR lower(`customHeaders`) LIKE '%cookie%'
      OR `customHeaders` LIKE '%{{API_KEY}}%'
      OR `customHeaders` LIKE '%{{PROVIDER_API_KEY}}%'
      -- 非 JSON 形态（密文/畸形）无法确认是否鉴权头，fail-closed 按带令牌算；
      -- 明文 JSON 且只有非鉴权头（如 User-Agent）不触发，避免误伤。
      OR trim(`customHeaders`) NOT LIKE '{%'
    ))
    OR lower(`baseUrl`) LIKE '%://%@%'
    OR lower(`baseUrl`) LIKE '%?token=%' OR lower(`baseUrl`) LIKE '%&token=%'
    OR lower(`baseUrl`) LIKE '%?access_token=%' OR lower(`baseUrl`) LIKE '%&access_token=%'
    OR lower(`baseUrl`) LIKE '%?api_key=%' OR lower(`baseUrl`) LIKE '%&api_key=%'
    OR lower(`baseUrl`) LIKE '%?apikey=%' OR lower(`baseUrl`) LIKE '%&apikey=%'
    OR lower(`baseUrl`) LIKE '%?key=%' OR lower(`baseUrl`) LIKE '%&key=%'
    OR lower(`baseUrl`) LIKE '%?secret=%' OR lower(`baseUrl`) LIKE '%&secret=%'
    OR lower(`baseUrl`) LIKE '%?password=%' OR lower(`baseUrl`) LIKE '%&password=%'
    OR lower(`baseUrl`) LIKE '%#access_token=%' OR lower(`baseUrl`) LIKE '%#token=%'
  )
  AND (
    `id` = 'huli-gateway'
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
    OR lower(`baseUrl`) LIKE 'http://%@huli-gateway.huli-1ec.workers.dev%'
    -- 多 Key 覆盖地址（存储串 value|weight|baseUrl，明文行）指向旧网关
    OR lower(`apiKeys`) LIKE '%|https://gateway.huliaiya.icu%'
    OR lower(`apiKeys`) LIKE '%|http://gateway.huliaiya.icu%'
    OR lower(`apiKeys`) LIKE '%|https://%@gateway.huliaiya.icu%'
    OR lower(`apiKeys`) LIKE '%|https://huli-gateway.huli-1ec.workers.dev%'
    OR lower(`apiKeys`) LIKE '%|http://huli-gateway.huli-1ec.workers.dev%'
    OR lower(`apiKeys`) LIKE '%|https://%@huli-gateway.huli-1ec.workers.dev%'
  );
-- 免费条目驻留秘密清理：免费主机 + 免费模型 + 空 Key 的条目驻留脚本参数/
-- 面板脚本/代理或地址带 userinfo/查询变体时，清掉并收敛到预设原址。
-- aiapi 同址双通道：填了 Key（SVIP 等付费 Key）是付费通道，哪怕选中
-- huli-free 也一律不清 Key/代理/脚本参数——此前无条件清 Key 导致用户
-- 更新后付费 Key 消失、必须重新填。已跑过旧版迁移的设备不会重跑，
-- 本修正只救尚未升级到本版本的设备（73/74/75 顺序执行，75 救不回）。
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
  AND (`defaultModel` = 'huli-free' OR `selectedModel` = 'huli-free')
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
-- 账号体系删除后孤儿表清理（保守白名单：只删旧账号/头像/排程专属表名，
-- 现有功能无此表；不存在时 IF EXISTS 跳过）。
DROP TABLE IF EXISTS `huli_account`;
DROP TABLE IF EXISTS `huli_gateway_account`;
DROP TABLE IF EXISTS `account_avatar`;
DROP TABLE IF EXISTS `huli_schedule`;
DROP TABLE IF EXISTS `account_schedule`;
