# 部署

这个板块讲怎么把 HuliCode 的公益站复刻一套自己的：账号体系（GitHub / 邮箱验证码登录）、每日额度、管理后台和 OpenAI 兼容代理都在仓库的 Cloudflare Worker（`cloudflare/huli-gateway`）里，上游密钥只放在 Worker 里、不下发到 App。照着本板块做，就能部署自己的发邮件注册公益站。

只想用现成的免费服务、不用自己部署的，看[免费供应商](/guide/free-providers)。

## 板块内容

| 页面 | 内容 |
| --- | --- |
| [复刻部署自己的公益站](/deploy/gateway) | 克隆、建 D1 数据库、改配置、设置密钥、部署并自检、接进 App 的完整最短路径 |
| [邮箱注册与发信配置](/deploy/email-registration) | 用 Resend 发邮箱验证码：注册 Resend、验证发信域名、创建 API Key、填配置 |
| [GitHub 登录配置](/deploy/github-login) | 自建 GitHub App、开启 Device Flow、Client ID 与 Secret 配置 |
| [Gitee 一键授权配置](/deploy/gitee-auth) | 自建 Gitee 应用与代换 Worker，让用户零填写一键授权 Git 凭据 |
| [管理后台](/deploy/admin) | 运营者后台：模型白名单与自动同步、额度、开放注册开关、用户管理 |

## 准备

- Cloudflare 账号；
- 本机 Node.js；
- 一个 OpenAI 兼容上游（地址 + API Key，如自部署的 new-api）；
- 可选自有域名（邮箱发信和自定义入口要用；没有域名只能用 Resend 测试发件地址联调，正式开放注册必须绑已验证域名）。

## 部署顺序

1. 先按[复刻部署自己的公益站](/deploy/gateway)把网关跑起来；
2. 要邮箱验证码注册，按[邮箱注册与发信配置](/deploy/email-registration)配 Resend；
3. 要 GitHub 登录，按[GitHub 登录配置](/deploy/github-login)建自己的 GitHub App；
4. 要 Gitee 一键授权零填写，按[Gitee 一键授权配置](/deploy/gitee-auth)建自己的 Gitee 应用和代换 Worker；
5. 部署后打开网关的 `/admin`，按[管理后台](/deploy/admin)收紧模型白名单、额度与开放注册开关，再开放给用户。

完整变量与接口说明见仓库 `cloudflare/huli-gateway/README.md`。

::: warning
复刻时作者的 D1 库 ID、自定义域名、上游地址、后台密码哈希、GitHub Client ID 都必须换成你自己的；密钥一律用 `wrangler secret put` 设置，不要提交进仓库。开放注册前先在后台把额度、全站熔断和模型白名单收紧到你能承担的成本。
:::
