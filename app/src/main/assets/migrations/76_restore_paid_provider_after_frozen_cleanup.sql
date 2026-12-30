-- 76 号恢复被已发布迁移 73/74 第二条 UPDATE 误清的 aiapi 付费供应商。
-- 73/74 已随 v1.22.3-rc.24/rc.25 发布、内容冻结不改（check_migrations
-- 已发布冻结校验）；Room 打开前 PaidProviderRescue 把会被误清的付费行
-- （aiapi 同址、选中 huli-free、填了付费 Key）快照进 paid_provider_rescue，
-- 本条在 73/74/75 之后按快照恢复 Key/多 Key/地址/脚本/代理并删快照表。
-- 已在 74/75 上的设备没有快照（误清已发生、Key 无法找回），本条空操作；
-- 档案仍为 hulicode 的付费行转自定义，与 75 号付费保留口径一致
-- （75 执行时 Key 已被清、其付费判定不成立，故在此补转）。
CREATE TABLE IF NOT EXISTS `paid_provider_rescue` (
  `id` TEXT PRIMARY KEY,
  `apiKey` TEXT NOT NULL DEFAULT '',
  `apiKeys` TEXT NOT NULL DEFAULT '',
  `baseUrl` TEXT NOT NULL DEFAULT '',
  `balanceScriptPath` TEXT NOT NULL DEFAULT '',
  `scriptParams` TEXT NOT NULL DEFAULT '',
  `proxyHost` TEXT NOT NULL DEFAULT '',
  `proxyUsername` TEXT NOT NULL DEFAULT '',
  `proxyPassword` TEXT NOT NULL DEFAULT '',
  `multiKeyEnabled` INTEGER NOT NULL DEFAULT 0,
  `proxyEnabled` INTEGER NOT NULL DEFAULT 0,
  `proxyPort` INTEGER NOT NULL DEFAULT 0
);
UPDATE `ai_providers` SET
  `apiKey` = (SELECT `apiKey` FROM `paid_provider_rescue`
    WHERE `paid_provider_rescue`.`id` = `ai_providers`.`id`),
  `apiKeys` = (SELECT `apiKeys` FROM `paid_provider_rescue`
    WHERE `paid_provider_rescue`.`id` = `ai_providers`.`id`),
  `multiKeyEnabled` = (SELECT `multiKeyEnabled` FROM `paid_provider_rescue`
    WHERE `paid_provider_rescue`.`id` = `ai_providers`.`id`),
  `baseUrl` = (SELECT `baseUrl` FROM `paid_provider_rescue`
    WHERE `paid_provider_rescue`.`id` = `ai_providers`.`id`),
  `balanceScriptPath` = (SELECT `balanceScriptPath` FROM `paid_provider_rescue`
    WHERE `paid_provider_rescue`.`id` = `ai_providers`.`id`),
  `scriptParams` = (SELECT `scriptParams` FROM `paid_provider_rescue`
    WHERE `paid_provider_rescue`.`id` = `ai_providers`.`id`),
  `proxyEnabled` = (SELECT `proxyEnabled` FROM `paid_provider_rescue`
    WHERE `paid_provider_rescue`.`id` = `ai_providers`.`id`),
  `proxyHost` = (SELECT `proxyHost` FROM `paid_provider_rescue`
    WHERE `paid_provider_rescue`.`id` = `ai_providers`.`id`),
  `proxyPort` = (SELECT `proxyPort` FROM `paid_provider_rescue`
    WHERE `paid_provider_rescue`.`id` = `ai_providers`.`id`),
  `proxyUsername` = (SELECT `proxyUsername` FROM `paid_provider_rescue`
    WHERE `paid_provider_rescue`.`id` = `ai_providers`.`id`),
  `proxyPassword` = (SELECT `proxyPassword` FROM `paid_provider_rescue`
    WHERE `paid_provider_rescue`.`id` = `ai_providers`.`id`),
  `vendor_profile_id` = CASE
    WHEN `vendor_profile_id` = 'hulicode' THEN NULL
    ELSE `vendor_profile_id`
  END
WHERE `id` IN (SELECT `id` FROM `paid_provider_rescue`);
DROP TABLE `paid_provider_rescue`;
