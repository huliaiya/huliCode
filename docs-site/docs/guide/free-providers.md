# 免费供应商

## Huli公益站

Huli公益站是 HuliCode 提供的免费模型服务，已内置为 AI 供应商预设，固定排在添加供应商面板最上方（自定义供应商之上）。

### 账号登录（推荐，无需填 Key）

设置页最顶部、首页顶部和添加供应商面板的「Huli公益站」卡片下方都有登录入口，几处状态互通。点「登录账号」跳转独立账号页面后二选一（登录后可在该页面改头像和名字）：

- **GitHub 登录**：在浏览器打开的 GitHub 授权页输入账号页面显示的验证码，授权后自动继续，换公益站令牌时网络波动会保留授权结果自动重试、不用重新填授权码（绑定 GitHub 时同样）；登录后默认显示 GitHub 头像。
- **邮箱验证码登录**：填邮箱点「发送验证码」，输入邮箱收到的验证码即可；可上传本地头像，本地头像优先于 GitHub 头像显示，只保存在本机。

登录成功后自动拉取可用模型并配置好公益站供应商，不用手动填写 Key。登录走多入口多线路容错：`workers.dev` 主入口、`gateway.huliaiya.icu` 兜底，最多尝试 8 次（已配置代理时只走代理、不静默直连；非幂等请求只在确定未发出时自动换线）；发码提示冷却表示验证码已发送，直接填已收到的码，不要反复点发送。退出登录会清除本机令牌但保留供应商配置；账号登录状态、令牌与本地头像都不进备份，导入备份后需重新登录。完整说明见[AI 供应商与模型](/guide/providers#huli-公益站账号登录)。

### 每日额度与重置通知

- 每日额度 **500 次请求 / 500 万 token**，任一先用完即限流，北京时间午夜（UTC+8 自然日）重置。
- 账号页面显示次数与 token 的已用 / 上限 / 剩余和重置时间，可手动刷新。
- 「额度重置通知」开关默认关闭；打开后额度重置（北京时间午夜，精确闹钟触发、不可用时自动回落后台任务）发一条本地通知，同一天只通知一次。错过午夜后同日任意时刻打开账号页、刷新额度或刚授予通知权限，都会补发最近一次（跨多天也只补最近一次）。点通知直达账号页面看今日额度；退出登录、令牌失效或删除公益站供应商后不再通知。

### 绑定与合并账号

账号页面显示 GitHub 与邮箱的绑定状态。邮箱账号可绑定 GitHub，GitHub 账号可绑定邮箱，均为两步确认：先预览两个账号的用量与合并后用量，有既有账号时选择保留哪个（也可取消、保持独立），确认后才合并。合并后今日（及已记入次日的）用量相加且**不封顶**：超额部分保留，可能使当日已超额无法再发或占用次日额度。被合并账号的令牌被撤销，两种登录方式共用同一账号与额度；绑定确认单 10 分钟过期，合并时被释放的邮箱再注册会种回原当日/次日用量，不能回收额度。普通登录不会自动合并。不提供解绑/换绑。

### 进群获取 Key（备用）

也可以加入 HuliCode QQ 交流群（群号：992913382，在 QQ 里搜群号加入）在群内获取 API Key。打开「设置 → AI 配置 → AI 供应商」，选择「Huli公益站」预设，填入 Key 后拉取模型即可。

::: tip
可用模型以账号页面拉取结果和群内公告为准，请勿将 API Key 分享给他人。
:::

### 运营者：管理后台

公益站运营者可打开网关的 `/admin` 页面，用运营者账号密码登录（也支持管理员令牌/白名单账号令牌），管理模型白名单（可开启自动同步上游：上游新增模型自动开放、上游删除的模型自动移除）、每用户/全站额度与并发、暂停服务、开放/关闭新用户注册（关闭后软件里注册不了，已有账号登录不受影响），查看每个用户的每日用量，并停用、单独限额、重置用量或删除用户。页面外观默认跟随系统深色/浅色模式，可手动切换。配置步骤见仓库 `cloudflare/huli-gateway/README.md`「管理后台」（后台表部署后自动建齐）。后台调整后，上面写的默认额度与可用模型以账号页实际显示为准。

### 复刻部署自己的公益站

公益站网关是仓库里的 Cloudflare Worker（`cloudflare/huli-gateway`），任何人都可以复刻一套自己的：账号体系（GitHub / 邮箱验证码登录）、每日额度、管理后台和 OpenAI 兼容代理都在里面，上游密钥只放在 Worker 里、不下发到 App。完整变量与接口说明见仓库 `cloudflare/huli-gateway/README.md`，下面是照着做就能跑起来的最短路径。

**准备**：Cloudflare 账号、本机 Node.js、一个 OpenAI 兼容上游（地址 + API Key，如自部署的 new-api）、可选自有域名（邮箱发信和自定义入口要用）。

1. **克隆并登录 Cloudflare**

   ```bash
   git clone https://github.com/huliaiya/huliCode.git
   cd huliCode/cloudflare/huli-gateway
   npx wrangler login
   npx wrangler d1 create huli-gateway
   ```

   把输出的 `database_id` 填进 `wrangler.toml` 的 `[[d1_databases]]`（仓库里是作者的库 ID，必须换成你自己的）。

2. **改 `wrangler.toml` 里的作者配置**（不改会部署到作者的域名/上游或直接失败）：
   - `routes`：删掉作者的自定义域名，或换成你自己在 Cloudflare 的域名；
   - `UPSTREAM_BASE_URL`：你的上游地址（带不带 `/v1` 都可）；
   - `ALLOWED_MODELS`：逗号分隔的显式模型清单（只开放便宜模型，通配/留空时接口 503）；也可以先随便填一个上游模型，部署后在后台「模型」页勾选或开启自动同步上游；
   - `ADMIN_USERNAME` / `ADMIN_PASSWORD_HASH`：后台账号和密码哈希，**务必换掉作者的**（生成方法见下）；
   - `GITHUB_OAUTH_CLIENT_ID`：换成你自己 GitHub App 的 Client ID（见第 5 步）；
   - 额度、并发、开放注册、模型自动同步等按需调整，都有注释。
3. **建表**：`npx wrangler d1 execute huli-gateway --remote --file=./schema.sql`（可重复执行；部署后代码也会在线自动补齐缺失表/列，但先跑一遍更稳）。
4. **邮箱注册/登录（Resend 发验证码）**：
   1. 在 [resend.com](https://resend.com) 注册账号（可用 GitHub/Google 登录或邮箱注册）。
   2. **Domains → Add Domain** 添加你的发信域名或二级域名（如 `mail.example.com`，二级域名与根域名要分别添加验证）。
   3. 把 Resend 给出的 DKIM / SPF 记录原样加到 Cloudflare DNS；CNAME 必须选「仅 DNS」（灰色云朵、不开代理），记录值不要截断。
   4. 等 Resend 里该域名状态变成 **Verified**（通常几分钟，DNS 慢时可达数小时）。
   5. **API Keys → Create API Key** 创建一个仅发送权限的 Key。
   6. 在 `wrangler.toml` 填 `MAIL_API_URL = "https://api.resend.com/emails"`、`MAIL_FROM = "hulicode@mail.example.com"`（换成你已验证域名下的地址，可带显示名如 `huli <noreply@mail.example.com>`），Key 用 secret 设置（见第 6 步）。域名未验证通过前不要先改 `MAIL_FROM`，否则发送会被 Resend 拒绝。没有自有域名时只能用 Resend 的测试发件地址给自己账号邮箱发信做联调，正式开放注册必须绑已验证域名。
5. **GitHub 登录（自己的 GitHub App）**：GitHub → Settings → Developer settings → GitHub Apps → New GitHub App，填名称和主页地址，勾选 **Enable Device Flow**，创建后记下 Client ID 并生成一个 Client Secret；把 Client ID 填进 `wrangler.toml` 的 `GITHUB_OAUTH_CLIENT_ID`，Secret 用 secret 设置。同时把 App 代码里两处 `GITHUB_APP_CLIENT_ID` 常量（`HuliGatewayClient.kt`、`GitHubDeviceFlowClient.kt`）改成同一个 Client ID，否则网关的 audience 校验会拒绝登录。只用邮箱登录可以跳过这步，但 `/health` 会提示 GitHub audience 未配置。
6. **设置密钥**（不要写进仓库，逐条执行后粘贴值）：

   ```bash
   npx wrangler secret put UPSTREAM_API_KEY            # 上游 API Key
   npx wrangler secret put MAIL_API_KEY                # Resend API Key
   npx wrangler secret put EMAIL_CODE_PEPPER           # 随机长串，验证码哈希用，必填
   npx wrangler secret put GITHUB_OAUTH_CLIENT_SECRET  # GitHub App 的 Client Secret
   ```

   后台密码哈希这样生成（把 `你的密码` 换成自己的，迭代不要超过 100000）：

   ```bash
   node -e "const c=require('crypto');const s=c.randomBytes(16);const h=c.pbkdf2Sync('你的密码',s,100000,32,'sha256');console.log('pbkdf2-sha256\$100000\$'+s.toString('base64')+'\$'+h.toString('base64'))"
   ```

   输出填进 `wrangler.toml` 的 `ADMIN_PASSWORD_HASH`，或用 `npx wrangler secret put ADMIN_PASSWORD_HASH_OVERRIDE` 设置（哈希不进仓库，优先于 toml 值）。
7. **部署并自检**：

   ```bash
   npx wrangler deploy
   curl https://huli-gateway.<你的子域>.workers.dev/health
   ```

   `ok:true` 才算就绪；为 `false` 时按返回的 `configured` / `migrations` 明细补齐（常见是 pepper 未设、模型清单未填显式、GitHub secret 未配）。想绑自定义域名，在 `wrangler.toml` 的 `routes` 里加你的域名后重新部署。
8. **接进 App**：把 App 里 `HuliGatewayClient.kt` 的 `DEFAULT_HULI_GATEWAY_URL`（及自定义域名常量）改成你的网关地址，重新构建 App。之后打开 `https://<你的网关>/admin` 用后台账号密码登录，在「模型」页勾选开放模型或开启自动同步上游，在「设置」页调整额度与开放注册开关；用邮箱在 App 里走一遍发送验证码 → 登录，收到码并登录成功即复刻完成。

::: warning
复刻时作者的 D1 库 ID、自定义域名、上游地址、后台密码哈希、GitHub Client ID 都必须换成你自己的；密钥一律用 `wrangler secret put` 设置，不要提交进仓库。开放注册前先在后台把额度、全站熔断和模型白名单收紧到你能承担的成本。
:::

## 公益站限制细则

- 账号令牌默认 30 天有效，默认只保留 1 个有效令牌，多设备登录会互相踢下线。
- 每账号默认 20 次/分钟、3 个并发请求；单次输出默认钳制到 16384 token；模型受白名单限制，音频输出、联网搜索等未计价能力会被拒绝。
- 邮箱验证码 10 分钟有效、60 秒冷却、同邮箱每小时最多发 3 次、每码最多尝试 5 次；一次性邮箱域名会被拒绝。
- 个人额度未用完也可能被全站日预算熔断拦截。请求先预扣（图片按实际体积估算，远程图片链接会被拒绝）再按 usage 结算，超额可能逐日记入未来额度；429 扣次数，超时/5xx/断开可能扣次数及输入估算，明确 4xx 才全额退还。流式回复有总时长/总大小上限，超限会截断。
- 登录入口：首页顶部、设置顶部、添加供应商面板三处均可。
