# CI 工作流硬化 patch（待手动应用）

`ci-hardening.patch` 是 `.github/` 全部变更（双架构 release、docs-deploy、
新增 ci.yml、dependabot.yml 注释修正；dependabot.yml 本身已在 main 上，
patch 只改其误导注释，不再新建）。

**状态：未落地。** 2026-12-29 对 main `6eabcb1` 复核
`git apply --check docs/ci-patches/ci-hardening.patch` 可干净应用，
但当前推送通道（连接器）对 workflows 文件返回 403，无法随代码一起
推 main，main 上的 workflows 仍是旧版（无 ci.yml 测试门禁、无
sign/verify-ci job 拆分、action 未 pin）。不要把本 patch 描述成
已生效的 CI 硬化；需要有 workflows 写权限的账号按下面步骤应用、
配好变量/环境 secrets 并跑通 preview 后才算落地。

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
2. 签名密钥按 environment 分离（必填）：`Settings → Environments`
   建 `release-signing` 与 `preview-signing` 两个环境，分别在环境
   secrets 里建 `HULICODE_RELEASE_KEYSTORE_BASE64` /
   `HULICODE_RELEASE_KEYSTORE_PASSWORD` / `HULICODE_RELEASE_KEY_ALIAS` /
   `HULICODE_RELEASE_KEY_PASSWORD`（正式 keystore）与对应的
   `HULICODE_PREVIEW_*` 四个（独立 preview keystore，不要与正式共用；
   preview 包因此不能覆盖安装正式包）。可选再填变量
   `HULICODE_PREVIEW_CERT_SHA256` 让 preview 也核对证书。
   配好后删除旧仓库级 `HULICODE_KEYSTORE_*` / `HULICODE_KEY_*`
   secret——仓库级 secret 被两个 environment 共同继承，不删分离失效。
   建议给 `release-signing` 加 required reviewers，release 签名前
   人工审批（不加不阻塞）。
3. 可选：分支保护把 `CI` workflow 设为 required check。release 本身
   已有 verify-ci job 校验发版提交的 CI 成功记录（无记录/失败拒绝
   发版），分支保护是合并侧的第二道。
4. 先跑一次 preview 双架构验证 unsigned 构建 → sign job
   zipalign/apksigner → Artifact，再发正式版。

若 main 已包含新版 workflows，不要再应用本 patch（会冲突）。

## 内容

1. **job 拆分（P1-5）**：verify-ci（release 校验本提交 CI 已成功，
   无记录/失败/取消拒绝发版，进行中等待；preview 不跑）→
   build（`contents: read`、无密钥、构建 unsigned）→
   sign（`contents: read`、无 checkout、只签名并核验证书指纹）→
   release（`contents: write`、无密钥、推 tag/发 Release；preview 不跑）。
   签名密钥按环境分离：release 只读 `release-signing` 环境的
   `HULICODE_RELEASE_*` secret，preview 只读 `preview-signing` 环境的
   `HULICODE_PREVIEW_*`（独立 preview keystore），两组步骤按
   build_type 条件执行，preview 拿不到正式 keystore。
   全部 checkout `persist-credentials: false`，所有 action pin commit SHA，
   runner 固定 ubuntu-24.04，job 超时与 artifact 保留期、R8 mapping 归档。
2. **tag 守卫收紧（P1-4）**：tag 必须指向本次提交，不同提交 APK 不补进旧 tag
   （draft/已发布都不例外）；`gh release create --verify-tag` 不从分支头
   造 tag；上传与发布都按 release id 操作（不按 tag 重新解析），上传前、
   发布前最后一刻、发布后都复查 tag 指向，发布后发现 tag 移动退回 draft
   并报错（TOCTOU 窗口压到最小）；发布前双架构互验绑定 tag 提交：
   双 APK 证书指纹都须等于 `HULICODE_CERT_SHA256`、versionName 等于
   目标版本、versionCode 等于 tag 提交数×10+架构尾数（只互比一致/差 1
   证明不了出自 tag 提交），对方 APK 下载 digest 与资产 digest 一致，
   资产集合多余文件拒绝发布；versionCode 与最新 tag 相等拒绝。
3. **测试门禁（P1-6）**：新增 `ci.yml`，PR/push 跑网关+gitee Worker 测试、
   Android 单测与 lint、workflow YAML 与二进制 provenance 核验；
   release 的 verify-ci job 强制校验发版提交已有 CI 成功记录，
   release 不再绕过测试门禁直接发版。
4. **docs 部署拆 job（P1-6）**：build 只读（`contents: read` + `pages: read`）、
   deploy 才持有 `pages: write`/`id-token: write` 且不执行仓库代码。
5. **dependabot**：已在 main，每周更新 action pin 与 Gradle/npm 依赖；
   patch 仅修正其注释（应用前 action 仍是浮动标签，并非已 pin）。
