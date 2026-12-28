# CI 工作流硬化 patch（待手动应用）

`ci-hardening.patch` 是相对当前 `main`（`ee4490a8`）的 `.github/` 全部变更
（双架构 release、docs-deploy、新增 ci.yml、dependabot.yml 注释修正；
dependabot.yml 本身已在 main 上，patch 只改其误导注释，不再新建）。
当前推送通道（连接器）对 workflows 文件返回 403，无法随代码一起推 main，
需要有 workflows 写权限的账号应用后提交。

## 应用步骤

任选其一：

**A. 本地 git（推荐，一次到位）**

```bash
git checkout main && git pull
git apply --check docs/ci-patches/ci-hardening.patch
git apply docs/ci-patches/ci-hardening.patch
git add .github
git commit -m "ci: 签名与发布拆 job、权限最小化、action pin、测试门禁"
git push   # 推送账号/token 需带 workflow 权限
```

**B. GitHub 网页编辑（连接器推不了 workflows 时）**

在本地先 `git apply` 后，逐个把以下 6 个文件的最终内容粘贴到
github.com 网页编辑器提交（ci.yml 为新建文件）：
`.github/dependabot.yml`、`.github/workflows/README.md`、
`.github/workflows/android-release-arm64.yml`、
`.github/workflows/android-release-x86_64.yml`、
`.github/workflows/ci.yml`、`.github/workflows/docs-deploy.yml`。
双架构两个 yml 只差架构名/flavor/versionCode 尾数，勿互相覆盖。

**应用后必做配置**

1. 仓库 `Settings → Secrets and variables → Actions → Variables` 新增
   `HULICODE_CERT_SHA256`，值为当前签名证书 SHA-256 指纹（2026-12-28
   实测 v1.22.2 与 v1.22.3-rc.1 双架构四包一致，冒号可有可无）：

   ```
   f6cb776fe25edc5b36cd34b647cc2ec576f2bc63cc9b8c7afd0d6924e5e309ca
   ```

   未设置时 release 的 sign job 直接失败（preview 只警告）。
2. 可选：`Settings → Environments` 给 `release-signing` 加
   required reviewers，release 签名前人工审批（不加不阻塞）。
3. 可选：分支保护把 `CI` workflow 设为 required check，
   让 ci.yml 的测试/lint 真正成为合并门禁。
4. 先跑一次 preview 双架构验证 unsigned 构建 → sign job
   zipalign/apksigner → Artifact，再发正式版。

若 main 已包含新版 workflows，不要再应用本 patch（会冲突）。

## 内容

1. **三 job 拆分（P1-5）**：build（`contents: read`、无密钥、构建 unsigned）→
   sign（`contents: read`、无 checkout、只签名并核验证书指纹，
   release 走 `release-signing` environment 可加审批）→
   release（`contents: write`、无密钥、推 tag/发 Release；preview 不跑）。
   全部 checkout `persist-credentials: false`，所有 action pin commit SHA，
   runner 固定 ubuntu-24.04，job 超时与 artifact 保留期、R8 mapping 归档。
2. **tag 守卫收紧（P1-4）**：tag 必须指向本次提交，不同提交 APK 不补进旧 tag
   （draft/已发布都不例外）；上传前与发布前复查 tag 指向；
   发布前双架构互验（证书指纹、versionName、versionCode 差 1），
   资产集合多余文件拒绝发布；versionCode 与最新 tag 相等拒绝。
3. **测试门禁（P1-6）**：新增 `ci.yml`，PR/push 跑网关+gitee Worker 测试、
   Android 单测与 lint、workflow YAML 与二进制 provenance 核验。
4. **docs 部署拆 job（P1-6）**：build 只读（`contents: read` + `pages: read`）、
   deploy 才持有 `pages: write`/`id-token: write` 且不执行仓库代码。
5. **dependabot**：已在 main，每周更新 action pin 与 Gradle/npm 依赖；
   patch 仅修正其注释（应用前 action 仍是浮动标签，并非已 pin）。
