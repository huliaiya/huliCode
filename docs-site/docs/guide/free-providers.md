# 免费供应商

## Huli公益站

Huli公益站是 HuliCode 提供的免费模型服务，已内置为 AI 供应商预设，固定排在添加供应商面板最上方（自定义供应商之上）。

### 账号登录（推荐，无需填 Key）

设置页最顶部、首页顶部和添加供应商面板的「Huli公益站」卡片下方都有登录入口，几处状态互通。点「登录账号」后二选一：

- **GitHub 登录**：在浏览器打开的 GitHub 授权页输入弹层显示的验证码，授权后自动继续；登录后默认显示 GitHub 头像。
- **邮箱验证码登录**：填邮箱点「发送验证码」，输入邮箱收到的验证码即可；可上传本地头像，本地头像优先于 GitHub 头像显示，只保存在本机。

登录成功后自动拉取可用模型并配置好公益站供应商，不用手动填写 Key。退出登录会清除本机令牌但保留供应商配置；账号登录状态、令牌与本地头像都不进备份，导入备份后需重新登录。完整说明见[AI 供应商与模型](/guide/providers#huli-公益站账号登录)。

### 每日额度与重置通知

- 每日额度 **500 次请求 / 500 万 token**，任一先用完即限流，北京时间午夜（UTC+8 自然日）重置。
- 账号弹层显示次数与 token 的已用 / 上限 / 剩余和重置时间，可手动刷新。
- 「额度重置通知」开关默认关闭；打开后额度重置时发一条本地通知，同一天只通知一次，错过午夜后 12 小时内打开账号页或刷新额度会补发一次。

### 绑定与合并账号

账号弹层显示 GitHub 与邮箱的绑定状态。邮箱账号可绑定 GitHub，GitHub 账号可绑定邮箱，均为两步确认：先预览两个账号的用量与合并后用量，有既有账号时选择保留哪个（也可取消、保持独立），确认后才合并。合并后今日用量相加并封顶每日额度，被合并账号的令牌被撤销，两种登录方式共用同一账号与额度；普通登录不会自动合并。不提供解绑/换绑。

### 进群获取 Key（备用）

也可以加入 HuliCode QQ 交流群（群号：992913382）在群内获取 API Key：[点击加入 HuliCode QQ 群](https://qun.qq.com/universal-share/share?ac=1&authKey=M5HjDjdEAbqly5Ky3sY%2Ft0kQStMjiuniYVWM723bcEOOK%2F1ySBTK7Hd2ITlNm9l5&busi_data=eyJncm91cENvZGUiOiI5OTI5MTMzODIiLCJ0b2tlbiI6IlF0WlU4Q25VVHR0MHFqckVabk9rbzZNRUFGUlE1SWl3TjQrR242ZFczQlBuNFk0YWNEcjl4S0o4U2daZXBhUDEiLCJ1aW4iOiIyMjA5MTc2NjY2In0%3D&data=6l_qgnYScnyy8G7QvfyFpn_tR3r5fhUJuJCTNL75dIMhJMZNn_N3UcLsGK66WNtMGemG4AAhfPkQb5YNub017g&svctype=4&tempid=h5_group_info)。打开「设置 → AI 配置 → AI 供应商」，选择「Huli公益站」预设，填入 Key 后拉取模型即可。

::: tip
可用模型以账号弹层拉取结果和群内公告为准，请勿将 API Key 分享给他人。
:::

## 公益站限制细则

- 账号令牌默认 30 天有效，默认只保留 1 个有效令牌，多设备登录会互相踢下线。
- 每账号默认 20 次/分钟、3 个并发请求；单次输出默认钳制到 16384 token；模型受白名单限制，音频输出、联网搜索等未计价能力会被拒绝。
- 邮箱验证码 10 分钟有效、60 秒冷却、同邮箱每小时最多发 3 次、每码最多尝试 5 次；一次性邮箱域名会被拒绝。
- 个人额度未用完也可能被全站日预算熔断拦截。请求先预扣再按 usage 结算，超额可能记入次日；429 扣次数，超时/5xx/断开可能扣次数及输入估算，明确 4xx 才全额退还。
- 登录入口：首页顶部、设置顶部、添加供应商面板三处均可。
