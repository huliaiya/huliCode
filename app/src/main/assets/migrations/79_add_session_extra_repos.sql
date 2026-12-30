-- 一个对话可绑定多个仓库：主仓库仍是 repoPath，附加绑定仓库以 JSON 数组文本存本列。
ALTER TABLE chat_sessions ADD COLUMN extraRepoPaths TEXT;
