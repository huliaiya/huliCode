# 复刻部署自己的公益站

公益站网关是仓库里的 Cloudflare Worker（`cloudflare/huli-gateway`），任何人都可以复刻一套自己的。完整变量与接口说明见仓库 `cloudflare/huli-gateway/README.md`，下面是照着做就能跑起来的最短路径。邮箱发信与 GitHub 登录的细节分别见[邮箱注册与发信配置](/deploy/email-registration)和 [GitHub 登录配置](/deploy/github-login)。

**准备**：Cloudflare 账号、本机 Node.js、一个 OpenAI 兼容上游（地址 + API Key，如自部署的 new-api）、可选自有域名（邮箱发信和自定义入口要用）。

## 1. 克隆并登录 Cloudflare

```bash
git clone https://github.com/huliaiya/huliCode.git
cd huliCode/cloudflare/huli-gateway
npx wrangler login
npx wrangler d1 create huli-gateway
```

把输出的 `database_id` 填进 `wrangler.toml` 的 `[[d1_databases]]`（仓库里是作者的库 ID，必须换成你自己的）。

## 2. 改 `wrangler.toml` 里的作者配置

不改会部署到作者的域名/上游或直接失败：

- `routes`：删掉作者的自定义域名，或换成你自己在 Cloudflare 的域名；
- `UPSTREAM_BASE_URL`：你的上游地址（带不带 `/v1` 都可）；
- `ALLOWED_MODELS`：逗号分隔的显式模型清单（只开放便宜模型，通配/留空时接口 503）；也可以先随便填一个上游模型，部署后在后台「模型」页勾选或开启自动同步上游；
- `ADMIN_USERNAME` / `ADMIN_PASSWORD_HASH`：后台账号和密码哈希，**务必换掉作者的**（生成方法见第 5 步）；
- `GITHUB_OAUTH_CLIENT_ID`：换成你自己 GitHub App 的 Client ID（见 [GitHub 登录配置](/deploy/github-login)）；
- 额度、并发、开放注册、模型自动同步等按需调整，都有注释。

## 3. 建表

```bash
npx wrangler d1 execute huli-gateway --remote --file=./schema.sql
```

可重复执行；部署后代码也会在线自动补齐缺失表/列，但先跑一遍更稳。

## 4. 配置登录方式

- **邮箱验证码注册/登录**：按[邮箱注册与发信配置](/deploy/email-registration)配 Resend 发信；
- **GitHub 登录**：按 [GitHub 登录配置](/deploy/github-login)建自己的 GitHub App。只用邮箱登录可以跳过，但 `/health` 会提示 GitHub audience 未配置。

## 5. 设置密钥

不要写进仓库，逐条执行后粘贴值：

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

## 6. 部署并自检

```bash
npx wrangler deploy
curl https://huli-gateway.<你的子域>.workers.dev/health
```

`ok:true` 才算就绪；为 `false` 时按返回的 `configured` / `migrations` 明细补齐（常见是 pepper 未设、模型清单未填显式、GitHub secret 未配）。想绑自定义域名，在 `wrangler.toml` 的 `routes` 里加你的域名后重新部署。

## 7. 接进 App

把 App 里 `HuliGatewayClient.kt` 的 `DEFAULT_HULI_GATEWAY_URL`（及自定义域名常量）改成你的网关地址，重新构建 App。之后打开 `https://<你的网关>/admin` 用后台账号密码登录，在「模型」页勾选开放模型或开启自动同步上游，在「设置」页调整额度与开放注册开关（见[管理后台](/deploy/admin)）；用邮箱在 App 里走一遍发送验证码 → 登录，收到码并登录成功即复刻完成。

::: warning
复刻时作者的 D1 库 ID、自定义域名、上游地址、后台密码哈希、GitHub Client ID 都必须换成你自己的；密钥一律用 `wrangler secret put` 设置，不要提交进仓库。开放注册前先在后台把额度、全站熔断和模型白名单收紧到你能承担的成本。
:::
