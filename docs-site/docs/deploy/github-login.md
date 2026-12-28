# GitHub 登录配置

公益站的 GitHub 登录要你自己的 GitHub App（Device Flow）。只用邮箱登录可以跳过这页，但网关 `/health` 会提示 GitHub audience 未配置。网关本身的部署见[复刻部署自己的公益站](/deploy/gateway)，邮箱登录见[邮箱注册与发信配置](/deploy/email-registration)。

## 配置步骤

1. GitHub → Settings → Developer settings → GitHub Apps → New GitHub App，填名称和主页地址，勾选 **Enable Device Flow**。
2. 创建后记下 Client ID，并生成一个 Client Secret。
3. 把 Client ID 填进网关 `wrangler.toml` 的 `GITHUB_OAUTH_CLIENT_ID`（换掉作者的）。
4. Client Secret 用 secret 设置，不要写进仓库：

   ```bash
   npx wrangler secret put GITHUB_OAUTH_CLIENT_SECRET
   ```

5. 把 App 代码里两处 `GITHUB_APP_CLIENT_ID` 常量（`HuliGatewayClient.kt`、`GitHubDeviceFlowClient.kt`）改成同一个 Client ID，否则网关的 audience 校验会拒绝登录。
6. 重新部署网关并重新构建 App，在 App 里走一遍 GitHub 登录：浏览器打开授权页、输入账号页显示的验证码，授权后自动登录成功即配好。

## 注意事项

- Client ID 是公开的可以写进配置，Client Secret 只能放 Worker secret，不要提交进仓库、不要下发到 App。
- 关闭开放注册后（见[管理后台](/deploy/admin)），GitHub 首登不会建号、注册不了，已有账号登录不受影响。
