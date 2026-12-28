package com.hulicode.core.security

import com.hulicode.core.util.shellQuote

/**
 * 不可信仓库 `.git/config` 命令执行面防护：App 主动发起的每一条 git 命令
 * （Git 页、仓库探测、初始提交、自动绑定校验）都必须经这里拼装。
 *
 * 两层防护：
 * 1. **统一覆盖参数/环境**：命令级 `-c` 与环境变量优先级高于仓库 local
 *    config，逐项钉死所有已知「单值命令键」——hooksPath、fsmonitor、
 *    sshCommand、askPass、gitProxy、pager/editor、external diff、
 *    credential.helper（先空值重置清掉仓库/全局累积的 helper 列表，
 *    再只挂 App 自己的 helper）、gpg program/defaultKeyCommand、
 *    log.showSignature、protocol ext/fd、submodule recurse、
 *    plain http.*（proxy/sslCAInfo/sslCAPath/extraHeader/cookieFile
 *    等无 URL 段的键同样钉死，不只覆盖 http.<url>.*）、
 *    pull.twohead/octopus、merge.default、interactive.diffFilter 等。
 *    打开他人仓库点 pull/push/checkout/merge 也不会执行仓库预置命令，
 *    也不会被仓库预置代理 + 自备 CA 终结 TLS 窃取令牌。
 * 2. **通配族预检**：`filter.<driver>.clean/smudge/process`、
 *    `merge.<driver>.driver`、`diff.<driver>.textconv/command`、
 *    `credential.<url>.helper`、`url.<base>.insteadOf`、
 *    `remote.<name>.proxy/vcs/uploadPack/receivePack`、
 *    `branch.<name>.mergeoptions`、plain 与带 URL 的 `http.*` 危险键、
 *    `core.worktree`、`include.path` 等无法用单个 `-c` 覆盖（或覆盖
 *    语义不可靠）的键，执行前先 `git config --list --show-scope`
 *    扫描（config 读取本身不执行任何命令），命中危险键即拒绝执行并
 *    说明；扫描失败一律 fail-closed（见调用方）。已知安全的 git-lfs
 *    filter 值放行，避免 LFS 仓库被误杀。
 *
 * Agent 自动放行面另有 [agentEnvConfigOverrides]：容器/远程 env 用
 * GIT_CONFIG_* 钉死单值执行键，通配族（filter/textconv 等）靠自动
 * 放行表收紧（status/diff/show 不再自动放行）兜底。
 *
 * 残留：扫描与执行之间 config 被并发改写的 TOCTOU（静态仓库不成立，
 * 同机恶意进程已在容器内时本就不在防护边界内）；`.gitattributes`
 * 选中的 driver 若 config 里无对应命令键则 git 回退默认行为，不执行。
 */
object GitCommandGuard {

    /**
     * 环境前缀：GIT_SSH_COMMAND/GIT_ASKPASS 等环境变量覆盖 config 同名键，
     * 且对子 git 进程（fetch 的 upload-pack 等）同样生效。
     * GIT_TERMINAL_PROMPT=0 防凭据缺失时在无终端环境挂死等待输入。
     * GIT_PAGER=cat 覆盖 pager.<cmd> 通配族（-c core.pager 覆盖不了）。
     */
    const val ENV_PREFIX: String =
        "GIT_TERMINAL_PROMPT=0 GIT_ASKPASS=/bin/false SSH_ASKPASS=/bin/false " +
            "GIT_SSH_COMMAND='ssh -oBatchMode=yes' GIT_PAGER=cat GIT_EXTERNAL_DIFF= " +
            "GIT_EDITOR=true GIT_SEQUENCE_EDITOR=true GIT_MERGE_AUTOEDIT=no "

    /**
     * 命令级 `-c` 覆盖清单（顺序即生效顺序）。[credentialHelper] 为 App
     * 自己的 helper 值（本地容器路径 / 远程带 NO_PROMPT 的 shell 形式）；
     * 为 null 时只重置不清挂（探测类命令不需要凭据）。
     */
    fun configOverrides(credentialHelper: String?): List<Pair<String, String>> = buildList {
        add("core.quotepath" to "false")
        add("core.fsmonitor" to "false")
        add("core.hooksPath" to "/dev/null")
        add("core.sshCommand" to "ssh -oBatchMode=yes")
        add("core.askPass" to "/bin/false")
        add("core.gitProxy" to "")
        add("core.pager" to "cat")
        add("core.editor" to "true")
        add("core.alternateRefsCommand" to "")
        add("core.attributesFile" to "/dev/null")
        // core.worktree 指向工作区外会让 checkout/reset 把文件写到任意
        // 目录；空值覆盖回默认（仓库所在目录）。预检同时拒绝 local 设值。
        add("core.worktree" to "")
        add("sequence.editor" to "true")
        // interactive.diffFilter 在 add -p 时经 shell 执行；钉 cat 只透传
        // diff 文本（空值会被 git 当未设置回退到仓库值，故不能用空值）。
        add("interactive.diffFilter" to "cat")
        add("diff.external" to "")
        add("diff.tool" to "")
        add("diff.guitool" to "")
        add("merge.tool" to "")
        add("merge.guitool" to "")
        // merge.default/pull.twohead 可指定自定义合并策略，git 会执行
        // git-merge-<strategy>；钉回内置策略。
        add("merge.default" to "ort")
        add("pull.twohead" to "ort")
        add("pull.octopus" to "octopus")
        add("merge.conflictStyle" to "merge")
        // log.showSignature=true 会让 log/show 调用 gpg 程序验签；
        // 程序本身下方钉回系统工具，这里再关开关双保险。
        add("log.showSignature" to "false")
        // log.diffMerges=on/first-parent 会让无 diff 选项的 log 对
        // 合并提交自动生成 diff（触发 textconv/external diff）；
        // log.follow=true 让带 pathspec 的 log 走重命名检测。
        // 两者都钉关，仓库 config 不能把纯元数据 log 变成 diff 形态。
        add("log.diffMerges" to "off")
        add("log.follow" to "false")
        // credential.helper 是多值累积键：空值重置清掉 system/global/local
        // 已累积的全部 helper（含仓库预置的 `!evil`），之后只挂自己的。
        add("credential.helper" to "")
        if (credentialHelper != null) add("credential.helper" to credentialHelper)
        add("protocol.ext.allow" to "never")
        add("protocol.fd.allow" to "never")
        add("submodule.recurse" to "false")
        add("fetch.recurseSubmodules" to "false")
        add("push.recurseSubmodules" to "no")
        // plain http.*（无 URL 段）：此前只预检 http.<url>.*，仓库设
        // http.proxy + http.sslCAInfo 自备 CA 即可在 pull/push 时终结
        // TLS 并拿到令牌。逐项钉死：proxy 空值禁用代理、extraHeader
        // 空值重置累积头列表、cookieFile 指向 /dev/null 且不保存 cookie、
        // CA 钉回系统默认 bundle（容器 Alpine 与 Debian/Ubuntu 同路径；
        // 预检同时拒绝 local 设这些键，钉死是第二层）。
        add("http.sslVerify" to "true")
        add("https.sslVerify" to "true")
        add("http.proxy" to "")
        add("https.proxy" to "")
        add("http.sslCAInfo" to "/etc/ssl/certs/ca-certificates.crt")
        add("http.sslCAPath" to "/etc/ssl/certs")
        add("https.sslCAInfo" to "/etc/ssl/certs/ca-certificates.crt")
        add("https.sslCAPath" to "/etc/ssl/certs")
        add("http.extraHeader" to "")
        add("https.extraHeader" to "")
        add("http.cookieFile" to "/dev/null")
        add("http.saveCookies" to "false")
        add("http.pinnedPubkey" to "")
        add("transfer.credentialsInUrl" to "die")
        // 签名程序钉回系统默认工具，仓库 gpg.program 预置命令不生效；
        // 是否签名仍由用户全局配置决定，这里只换程序不改开关。
        // gpg.ssh.defaultKeyCommand 在 SSH 签名且未配 signingkey 时执行，
        // 空值禁用；allowedSignersFile 钉 /dev/null 防仓库自备信任名单。
        add("gpg.program" to "gpg")
        add("gpg.openpgp.program" to "gpg")
        add("gpg.ssh.program" to "ssh-keygen")
        add("gpg.x509.program" to "gpgsm")
        add("gpg.ssh.defaultKeyCommand" to "")
        add("gpg.ssh.allowedSignersFile" to "/dev/null")
        add("init.templateDir" to "")
        add("core.multiPackIndex" to "false")
        add("gc.auto" to "0")
        add("maintenance.auto" to "false")
    }

    /**
     * Agent/终端环境层钉死清单（GIT_CONFIG_* 注入，容器与远程 SSH 共用
     * 同一份，避免两处漂移）：覆盖自动放行的只读 git（log 等）可被仓库
     * config 触发的单值执行键。通配族键（filter.<driver>.*、
     * diff.<driver>.textconv、pager.<cmd> 等）env 无法逐个覆盖，靠
     * 自动放行表收紧 + GIT_PAGER=cat 兜底，见 BuiltInSafeCommands。
     *
     * 刻意不钉 hooksPath/sshCommand/http.proxy/diff.external：经审批
     * （或 AUTO 最高权限）执行的 commit/push/diff 仍可用用户自己的
     * hooks、ssh 与代理配置；自动放行面不含会触发它们的子命令。
     * [credentialHelper] 非空时先空值重置再挂 App helper；为空时不碰
     * credential.helper（远程服务器用户自己的 helper 不被清掉）。
     */
    fun agentEnvConfigOverrides(credentialHelper: String?): List<Pair<String, String>> = buildList {
        if (credentialHelper != null) {
            add("credential.helper" to "")
            add("credential.helper" to credentialHelper)
        }
        add("core.fsmonitor" to "false")
        add("protocol.ext.allow" to "never")
        add("protocol.fd.allow" to "never")
        add("log.showSignature" to "false")
        // 仓库 config 的 log.diffMerges/log.follow 能把自动放行的
        // 纯元数据 log 变成 diff 形态触发 textconv，钉关（与
        // configOverrides 同口径）。
        add("log.diffMerges" to "off")
        add("log.follow" to "false")
        add("gpg.program" to "gpg")
        add("gpg.openpgp.program" to "gpg")
        add("gpg.ssh.program" to "ssh-keygen")
        add("gpg.x509.program" to "gpgsm")
        add("gpg.ssh.defaultKeyCommand" to "")
        add("gpg.ssh.allowedSignersFile" to "/dev/null")
        add("interactive.diffFilter" to "cat")
        add("core.alternateRefsCommand" to "")
        add("merge.default" to "ort")
        add("pull.twohead" to "ort")
        add("pull.octopus" to "octopus")
        add("submodule.recurse" to "false")
    }

    /**
     * 拼一条受保护的 git 命令字符串（交给 `/bin/sh -c`）。
     * [dashC] 非空时加 `git -C <路径>`；[args] 逐参数 shellQuote。
     */
    fun command(
        args: List<String>,
        dashC: String? = null,
        credentialHelper: String? = null
    ): String = buildString {
        append(ENV_PREFIX)
        append("git")
        if (!dashC.isNullOrBlank()) append(" -C ").append(shellQuote(dashC))
        for ((key, value) in configOverrides(credentialHelper)) {
            append(" -c ").append(shellQuote("$key=$value"))
        }
        args.forEach { append(' '); append(shellQuote(it)) }
    }

    /** 预检扫描命令：只读 config 列表本身不执行仓库命令。 */
    fun configScanCommand(dashC: String? = null): String =
        command(listOf("config", "--list", "--show-scope"), dashC)

    /**
     * 解析 `git config --list --show-scope` 输出，返回危险键列表（去重）。
     * 只看 local/worktree 作用域（仓库自带 config）；global/system 是
     * 用户/App 管理配置，其单值命令键已被 `-c` 覆盖，credential.helper
     * 已被重置，故不误杀用户全局 LFS/difftool 等合法配置。
     * command 作用域是引擎 env 注入（safe.directory/自有 helper），跳过。
     */
    fun dangerousConfigKeys(scanOutput: String): List<String> {
        val dangerous = linkedSetOf<String>()
        for (rawLine in scanOutput.lineSequence()) {
            val line = rawLine.removeSuffix("\r")
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            val scope = line.substring(0, tab).trim().lowercase()
            if (scope != "local" && scope != "worktree") continue
            val rest = line.substring(tab + 1)
            val eq = rest.indexOf('=')
            val key = (if (eq >= 0) rest.substring(0, eq) else rest).trim().lowercase()
            val value = if (eq >= 0) rest.substring(eq + 1).trim() else ""
            if (isDangerousConfigKey(key, value)) dangerous += key
        }
        return dangerous.toList()
    }

    /** 单个 local/worktree config 键是否构成命令执行/重定向面（纯逻辑，供单测）。 */
    fun isDangerousConfigKey(key: String, value: String): Boolean {
        val parts = key.split('.')
        if (parts.size < 2) return false
        val section = parts.first()
        val leaf = parts.last()
        val hasMiddle = parts.size >= 3
        val nonBlank = value.isNotBlank()
        return when {
            // credential.<url>.helper：按 URL 匹配的 helper，-c 重置只清
            // 无 URL 的 credential.helper 列表，带 URL 的仍会被调用。
            section == "credential" && leaf == "helper" -> true
            // filter.<driver>.clean/smudge/process：checkout/add 时执行。
            section == "filter" && leaf in setOf("clean", "smudge", "process") ->
                !isKnownSafeFilterValue(parts.getOrNull(1), leaf, value)
            // merge.<driver>.driver：merge/pull 冲突合并时执行。
            section == "merge" && hasMiddle && leaf == "driver" -> true
            // diff.<driver>.command/textconv：diff/log/show 时执行
            // （diff.external 已被 -c 覆盖，这里只管带 driver 名的）。
            section == "diff" && hasMiddle && leaf in setOf("command", "textconv") -> true
            section == "difftool" && leaf == "cmd" -> true
            section == "mergetool" && leaf == "cmd" -> true
            // url.<base>.insteadOf/pushInsteadOf：把远程重定向到攻击者
            // 服务器（可配 ext:: 传输或窃取凭据的 https 端点）。
            section == "url" && leaf in setOf("insteadof", "pushinsteadof") -> true
            // remote.<name>.proxy：git:// 传输的代理命令，覆盖 core.gitProxy；
            // remote.<name>.vcs：fetch/push 时执行 git-remote-<vcs> 助手；
            // remote.<name>.uploadPack/receivePack：ssh 传输时在远端/本地
            // 经 shell 执行的命令；promisor 远程会在读对象时自动联网拉取。
            section == "remote" && hasMiddle && nonBlank &&
                leaf in setOf("proxy", "vcs", "uploadpack", "receivepack", "promisor") -> true
            // pager.<cmd>：特定子命令的分页程序（GIT_PAGER 已覆盖，再拒一层）。
            section == "pager" -> true
            // submodule.<name>.update = !<command>：子模块更新时执行。
            section == "submodule" && leaf == "update" && value.startsWith("!") -> true
            // protocol.<name>.allow = always/user 放行自定义传输（含 ext）。
            section == "protocol" && leaf == "allow" &&
                value.lowercase() in setOf("always", "user") -> true
            // http/https 危险键：plain（http.proxy 等无 URL 段）与
            // http.<url>.* 同等对待——代理终结 TLS、换 CA 关校验、
            // extraHeader 注入凭据头、cookieFile 读/写任意文件。
            // plain 键已 -c 钉死，预检再拒一层（带 URL 的无法钉死）。
            section in setOf("http", "https") && nonBlank &&
                leaf in setOf(
                    "sslverify", "sslcainfo", "sslcapath", "sslcert", "sslkey",
                    "extraheader", "proxy", "cookiefile", "pinnedpubkey",
                    "proxyauthmethod", "sslcertpasswordprotected"
                ) -> true
            section in setOf("http", "https") && leaf == "savecookies" &&
                value.lowercase() in setOf("true", "yes", "on", "1") -> true
            // branch.<name>.mergeoptions：pull/merge 时拼进 merge 参数，
            // 可注入 --strategy 等改变合并行为（自定义策略即执行助手）。
            section == "branch" && hasMiddle && leaf == "mergeoptions" && nonBlank -> true
            // core.worktree：工作树重定向到任意目录，checkout/reset 写出界。
            section == "core" && leaf == "worktree" && nonBlank -> true
            // include.path / includeIf.<cond>.path：引入外部 config 文件，
            // 其内容可绕过本次扫描在执行时生效（且可指向工作区文件）。
            (section == "include" || section == "includeif") && leaf == "path" && nonBlank -> true
            // alias.<name> = !<command>：别名不能遮蔽内置命令，但用户/
            // Agent 误敲别名即执行；local 仓库不该预置 shell 别名。
            section == "alias" && value.startsWith("!") -> true
            // gpg.ssh.defaultKeyCommand：SSH 签名时执行的取钥命令；
            // interactive.diffFilter：add -p 时经 shell 执行。两者已 -c
            // 钉死，预检再拒一层，Git 页不依赖仓库预置的执行命令。
            section == "gpg" && leaf == "defaultkeycommand" && nonBlank -> true
            section == "interactive" && leaf == "difffilter" && nonBlank -> true
            // pull.twohead/octopus、merge.default 指定非内置合并策略时
            // git 执行 git-merge-<strategy>；内置策略名放行（已钉 ort）。
            (section == "pull" && leaf in setOf("twohead", "octopus") ||
                section == "merge" && leaf == "default") && nonBlank &&
                value.lowercase() !in setOf("ort", "recursive", "octopus", "resolve", "subtree") -> true
            // uploadpack/receive 的 hook 类键：push 到本地路径远程时子进程执行。
            section in setOf("uploadpack", "receive") &&
                leaf in setOf("packobjectshook", "hook") && nonBlank -> true
            else -> false
        }
    }

    /** git-lfs 的标准 filter 值是已知安全形态，放行以免 LFS 仓库不可用。 */
    private fun isKnownSafeFilterValue(driver: String?, leaf: String, value: String): Boolean {
        if (driver != "lfs") return false
        val normalized = value.trim().replace(Regex("\\s+"), " ")
        return when (leaf) {
            "clean" -> normalized == "git-lfs clean -- %f"
            "smudge" -> normalized == "git-lfs smudge -- %f"
            "process" -> normalized == "git-lfs filter-process"
            else -> false
        }
    }
}
