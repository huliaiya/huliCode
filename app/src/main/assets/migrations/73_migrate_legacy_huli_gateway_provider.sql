-- 存量账号供应商清理：旧登录落库的供应商（id=huli-gateway 或指向已删除的
-- 账号网关双入口）且带账号令牌时，改写为免费模型预设并清空令牌，
-- 避免升级后继续把旧令牌发往旧网关。主机按完整域名+分隔符匹配，
-- 不误伤子域名或仿冒后缀；无令牌的同名条目不动。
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
  `customHeaders` = '',
  `scriptParams` = '',
  `vendor_profile_id` = 'hulicode'
WHERE (`apiKey` <> '' OR `apiKeys` <> '' OR `customHeaders` <> '')
  AND NOT (`vendor_profile_id` = 'hulicode'
    AND (lower(`baseUrl`) = 'https://aiapi.huliaiya.icu'
      OR lower(`baseUrl`) LIKE 'https://aiapi.huliaiya.icu/%'))
  AND (
    `id` = 'huli-gateway'
    OR lower(`baseUrl`) = 'https://gateway.huliaiya.icu'
    OR lower(`baseUrl`) LIKE 'https://gateway.huliaiya.icu/%'
    OR lower(`baseUrl`) LIKE 'https://gateway.huliaiya.icu:%'
    OR lower(`baseUrl`) LIKE 'https://gateway.huliaiya.icu?%'
    OR lower(`baseUrl`) LIKE 'https://gateway.huliaiya.icu#%'
    OR lower(`baseUrl`) = 'http://gateway.huliaiya.icu'
    OR lower(`baseUrl`) LIKE 'http://gateway.huliaiya.icu/%'
    OR lower(`baseUrl`) LIKE 'http://gateway.huliaiya.icu:%'
    OR lower(`baseUrl`) = 'https://huli-gateway.huli-1ec.workers.dev'
    OR lower(`baseUrl`) LIKE 'https://huli-gateway.huli-1ec.workers.dev/%'
    OR lower(`baseUrl`) LIKE 'https://huli-gateway.huli-1ec.workers.dev:%'
    OR lower(`baseUrl`) LIKE 'https://huli-gateway.huli-1ec.workers.dev?%'
    OR lower(`baseUrl`) LIKE 'https://huli-gateway.huli-1ec.workers.dev#%'
    OR lower(`baseUrl`) = 'http://huli-gateway.huli-1ec.workers.dev'
    OR lower(`baseUrl`) LIKE 'http://huli-gateway.huli-1ec.workers.dev/%'
    OR lower(`baseUrl`) LIKE 'http://huli-gateway.huli-1ec.workers.dev:%'
  );
