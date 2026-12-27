# CI 工作流硬化 patch（待手动应用）

`ci-hardening.patch` 是相对补审基线（`e7f8687`）的 `.github/` 全部变更
（双架构 release、docs-deploy、新增 ci.yml 与 dependabot.yml）。
当前推送通道对 workflows 文件返回 403，无法随代码一起推 main，
需要有 workflows 写权限的账号在本地应用后提交：

```bash
git apply docs/ci-patches/ci-hardening.patch
git add .github
git commit -m "ci: 签名与发布拆 job、权限最小化、action pin、测试门禁"
git push
```

若合并提交里已包含新版 workflows，不要再应用本 patch（会冲突）。
应用后先跑一次 preview 双架构验证 unsigned 构建 → sign job
zipalign/apksigner → Artifact，再发正式版；release 前必须先在仓库
Variables 设置 `HULICODE_CERT_SHA256`（见 `.github/workflows/README.md`）。

## 内容

1. **三 job 拆分**：build（`contents: read`、无密钥、构建 unsigned）→
   sign（`contents: read`、无 checkout、只签名并核验证书指纹，
   release 走 `release-signing` environment 可加审批）→
   release（`contents: write`、无密钥、推 tag/发 Release；preview 不跑）。
2. **tag 守卫收紧**：tag 必须指向本次提交，不同提交 APK 不补进旧 tag
   （draft/已发布都不例外）；上传前与发布前复查 tag 指向；
   发布前双架构互验（证书指纹、versionName、versionCode 差 1），
   资产集合多余文件拒绝发布；versionCode 与最新 tag 相等拒绝。
3. **供应链**：所有 action pin commit SHA、runner 固定 ubuntu-24.04、
   checkout `persist-credentials: false`、job 超时与 artifact 保留期、
   R8 mapping 归档、dependabot 每周更新 pin。
4. **测试门禁**：新增 `ci.yml`，PR/push 跑网关+gitee Worker 测试、
   Android 单测与 lint、workflow YAML 与二进制 provenance 核验。
5. **docs 部署拆 job**：build 只读、deploy 才持有 pages/id-token 写权限。
