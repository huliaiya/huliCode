# CI 工作流硬化 patch（待手动应用）

`ci-hardening.patch` 修改 `.github/workflows/` 下三个文件并新增一个。
当前推送通道对 workflows 文件返回 403，无法随代码一起推 main，
需要有 workflows 写权限的账号在本地应用后提交：

```bash
git apply docs/ci-patches/ci-hardening.patch
git add .github/workflows
git commit -m "ci: 签名与发布拆 job、权限最小化、单测 CI"
git push
```

应用后建议先跑一次 preview 双架构验证 unsigned 构建 → sign job
zipalign/apksigner → Artifact，再发正式版。

## 内容

1. **签名 job 拆分（P0）**：原 build job 同时持有 `contents: write`、
   签名 keystore secret 并执行仓库 Gradle 代码。拆为三 job：
   - `build`：`contents: read`，无 keystore，产出 unsigned APK；
   - `sign`：`contents: read`，只下载 unsigned 包并用
     zipalign/apksigner 签名，不执行仓库代码；
   - `release`：`contents: write`（仅 release 类型），不接触签名密钥，
     负责打 tag、changelog、draft Release 补传与发布。
   双架构发版幂等协议（draft 补传、digest 校验、双 APK 挂齐才发布）
   原样保留在 release job。
2. **RELEASE_DRAFT 传递修复**：原实现把 `RELEASE_DRAFT` 设在
   Compute version 步骤的 shell 变量里，后续步骤读不到（恒为空），
   tag 指向别处时 Push tag 步骤会误走「同版补传跳过」分支。
   改为 job output `release_draft` 传递。
3. **versionCode 严格单调**：提交数与最新 tag 相等但不是同版补传时
   拒绝构建（原实现只拒绝小于，相等会产出同 versionCode 不同 APK）。
4. **单测 CI**：新增 `unit-tests.yml`，push/PR 时跑网关 node 测试与
   Android JVM 单测；与发版构建分离，不改变发版跳过单测的规矩。
5. **docs 部署拆 job**：build 只读、deploy 才持有 pages/id-token 写权限。

未包含：actions 版本 pin 到 commit SHA（需联网查各 action 当前 SHA，
应用时可顺手用 Dependabot 或 pinact 完成）。
