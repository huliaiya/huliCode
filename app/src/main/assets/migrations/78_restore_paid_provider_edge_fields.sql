-- 78 号恢复无 Key 边角行的附带字段。
-- 背景：aiapi 同址、选中 huli-free、无 Key 但带脚本参数/代理/鉴权头
-- 等附带字段的行，会被已发布冻结的 73/74 第二条 UPDATE 清掉脚本/
-- 代理/地址、被 77 号清掉 customHeaders/userAgent。此前
-- PaidProviderRescue 快照谓词只收带 Key 的付费行，这类行清了不恢复。
-- 现在打开前快照同时把边角行写入 paid_provider_rescue_edge，本条在
-- 73/74/75/76/77 之后按快照恢复附带字段与档案并删快照表。
-- 已在 74/75/76/77 上的设备没有边角快照（附带字段已清、无法找回），
-- 本条空操作；已在 74/75 被误清的付费 Key 同样救不回，只能重新填写。
-- 只恢复仍无 Key 的行：76 号已恢复的付费行、或用户升级后新填 Key
-- 的行不被边角快照覆盖。
CREATE TABLE IF NOT EXISTS `paid_provider_rescue_edge` (
  `id` TEXT PRIMARY KEY,
  `baseUrl` TEXT NOT NULL DEFAULT '',
  `balanceScriptPath` TEXT NOT NULL DEFAULT '',
  `scriptParams` TEXT NOT NULL DEFAULT '',
  `proxyHost` TEXT NOT NULL DEFAULT '',
  `proxyUsername` TEXT NOT NULL DEFAULT '',
  `proxyPassword` TEXT NOT NULL DEFAULT '',
  `customHeaders` TEXT NOT NULL DEFAULT '',
  `userAgent` TEXT NOT NULL DEFAULT '',
  `multiKeyEnabled` INTEGER NOT NULL DEFAULT 0,
  `proxyEnabled` INTEGER NOT NULL DEFAULT 0,
  `proxyPort` INTEGER NOT NULL DEFAULT 0,
  `vendor_profile_id` TEXT
);
UPDATE `ai_providers` SET
  `baseUrl` = (SELECT `baseUrl` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`),
  `balanceScriptPath` = (SELECT `balanceScriptPath` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`),
  `scriptParams` = (SELECT `scriptParams` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`),
  `proxyEnabled` = (SELECT `proxyEnabled` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`),
  `proxyHost` = (SELECT `proxyHost` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`),
  `proxyPort` = (SELECT `proxyPort` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`),
  `proxyUsername` = (SELECT `proxyUsername` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`),
  `proxyPassword` = (SELECT `proxyPassword` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`),
  `customHeaders` = (SELECT `customHeaders` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`),
  `userAgent` = (SELECT `userAgent` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`),
  `multiKeyEnabled` = (SELECT `multiKeyEnabled` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`),
  `vendor_profile_id` = (SELECT `vendor_profile_id` FROM `paid_provider_rescue_edge`
    WHERE `paid_provider_rescue_edge`.`id` = `ai_providers`.`id`)
WHERE `apiKey` = '' AND `apiKeys` = ''
  AND `id` IN (SELECT `id` FROM `paid_provider_rescue_edge`);
DROP TABLE `paid_provider_rescue_edge`;
