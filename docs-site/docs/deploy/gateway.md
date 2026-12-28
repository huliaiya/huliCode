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
- `ADMIN_USERNAME`：后台账号名（密码哈希与会话密钥只走 secret，见第 5 步，绝不写进 `wrangler.toml`）；
- `GITHUB_OAUTH_CLIENT_ID`：换成你自己 GitHub App 的 Client ID（见 [GitHub 登录配置](/deploy/github-login)）；
- 额度、并发、开放注册、模型自动同步等按需调整，都有注释。

## 3. 建表

```bash
npx wrangler d1 execute huli-gateway --remote --file=./schema.sql
```

可重复执行。默认 `ALLOW_AUTO_MIGRATION="false"`，未鉴权请求不会触发建表 DDL，部署前必须先跑这一步；确需在线自愈时临时改 `"true"` 部署、迁移完成后改回。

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
npx wrangler secret put ADMIN_PASSWORD_HASH         # 后台密码 PBKDF2 哈希（见下）
npx wrangler secret put ADMIN_SESSION_SECRET        # 后台会话签名独立随机串（至少 32 位）
```

后台密码哈希这样生成（密码交互输入，不进 shell 历史；迭代不要超过 100000）：

```bash
read -rsp "后台密码: " ADMIN_PW; echo
ADMIN_PW="$ADMIN_PW" node -e "const c=require('crypto');const s=c.randomBytes(16);const h=c.pbkdf2Sync(process.env.ADMIN_PW,s,100000,32,'sha256');console.log('pbkdf2-sha256\$100000\$'+s.toString('base64')+'\$'+h.toString('base64'))"
unset ADMIN_PW
```

输出只用 `npx wrangler secret put ADMIN_PASSWORD_HASH` 粘贴设置，**不要写进 `wrangler.toml` 或任何仓库文件**；会话签名另配独立随机串 `ADMIN_SESSION_SECRET`（至少 32 位），未配时账号密码登录直接拒绝（fail-closed）。升级旧部署时建议同时轮换管理员密码，旧后台会话会全部作废、需重新登录。

## 6. 部署并自检

```bash
npx wrangler deploy
curl https://huli-gateway.<你的子域>.workers.dev/health
```

`ok:true` 才算就绪；为 `false` 时按返回的 `configured` / `migrations` 明细补齐（常见是 pepper 未设、模型清单未填显式、GitHub secret 未配、配了密码哈希却没配 `ADMIN_SESSION_SECRET`）。想绑自定义域名，在 `wrangler.toml` 的 `routes` 里加你的域名后重新部署。

## 7. 接进 App

把 App 里 `HuliGatewayClient.kt` 的 `DEFAULT_HULI_GATEWAY_URL`（及自定义域名常量）改成你的网关地址，重新构建 App。之后打开 `https://<你的网关>/admin` 用后台账号密码登录，在「模型」页勾选开放模型（自动同步只保留已批准∩上游，新增模型待审、勾选保存才批准），在「设置」页调整额度与开放注册开关（见[管理后台](/deploy/admin)）；用邮箱在 App 里走一遍发送验证码 → 登录，收到码并登录成功即复刻完成。

::: warning
复刻时作者的 D1 库 ID、自定义域名、上游地址、GitHub Client ID 都必须换成你自己的，后台密码哈希与会话密钥只走 secret；密钥一律用 `wrangler secret put` 设置，不要提交进仓库。开放注册前先在后台把额度、全站熔断和模型白名单收紧到你能承担的成本。
:::
