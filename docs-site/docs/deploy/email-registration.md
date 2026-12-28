# 邮箱注册与发信配置

公益站的邮箱验证码注册/登录靠 Resend 发信。这页讲怎么从零配好：注册 Resend、验证发信域名、创建 API Key，再填进网关。网关本身的部署见[复刻部署自己的公益站](/deploy/gateway)。

## 配置步骤

1. 在 [resend.com](https://resend.com) 注册账号（可用 GitHub/Google 登录或邮箱注册）。
2. **Domains → Add Domain** 添加你的发信域名或二级域名（如 `mail.example.com`，二级域名与根域名要分别添加验证）。
3. 把 Resend 给出的 DKIM / SPF 记录原样加到 Cloudflare DNS；CNAME 必须选「仅 DNS」（灰色云朵、不开代理），记录值不要截断。
4. 等 Resend 里该域名状态变成 **Verified**（通常几分钟，DNS 慢时可达数小时）。
5. **API Keys → Create API Key** 创建一个仅发送权限的 Key。
6. 在网关 `wrangler.toml` 填：
   - `MAIL_API_URL = "https://api.resend.com/emails"`
   - `MAIL_FROM = "hulicode@mail.example.com"`（换成你已验证域名下的地址，可带显示名如 `huli <noreply@mail.example.com>`）
7. Resend API Key 用 secret 设置，不要写进仓库：

   ```bash
   npx wrangler secret put MAIL_API_KEY
   ```

   验证码哈希用的 pepper 也必填（随机长串）：

   ```bash
   npx wrangler secret put EMAIL_CODE_PEPPER
   ```

8. 重新部署网关（`npx wrangler deploy`），在 App 里用邮箱走一遍发送验证码 → 登录，收到码并登录成功即配好。

## 注意事项

- 域名未验证通过前不要先改 `MAIL_FROM`，否则发送会被 Resend 拒绝。
- 没有自有域名时只能用 Resend 的测试发件地址给自己账号邮箱发信做联调，正式开放注册必须绑已验证域名。
- 开放/关闭新用户注册在[管理后台](/deploy/admin)「设置」页控制：关闭后新邮箱连验证码都发不了、注册不了，已有账号登录不受影响。
