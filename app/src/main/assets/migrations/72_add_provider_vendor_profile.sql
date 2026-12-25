-- 厂商档案选择（见 ProviderProfiles）；旧行保持 NULL，不回填。
ALTER TABLE `ai_providers` ADD COLUMN `vendor_profile_id` TEXT;
