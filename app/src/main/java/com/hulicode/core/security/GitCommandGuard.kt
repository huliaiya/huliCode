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
 *    再只挂 App 自己的 helper）、gpg program、protocol ext/fd、
 *    submodule recurse、http.sslVerify 等。打开他人仓库点
 *    pull/push/checkout/merge 也不会执行仓库预置命令。
 * 2. **通配族预检**：`filter.<driver>.clean/smudge/process`、
 *    `merge.<driver>.driver`、`diff.<driver>.textconv/command`、
 *    `credential.<url>.helper`、`url.<base>.insteadOf`、
 *    `remote.<name>.proxy` 等带任意中间段的键无法用单个 `-c` 覆盖，
 *    执行前先 `git config --list --show-scope` 扫描（config 读取本身
 *    不执行任何命令），命中危险键即拒绝执行并说明。已知安全的
 *    git-lfs filter 值放行，避免 LFS 仓库被误杀。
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
        add("sequence.editor" to "true")
        add("interactive.diffFilter" to "")
        add("diff.external" to "")
        add("diff.tool" to "")
        add("merge.tool" to "")
        add("merge.conflictStyle" to "merge")
        // credential.helper 是多值累积键：空值重置清掉 system/global/local
        // 已累积的全部 helper（含仓库预置的 `!evil`），之后只挂自己的。
        add("credential.helper" to "")
        if (credentialHelper != null) add("credential.helper" to credentialHelper)
        add("protocol.ext.allow" to "never")
        add("protocol.fd.allow" to "never")
        add("submodule.recurse" to "false")
        add("fetch.recurseSubmodules" to "false")
        add("push.recurseSubmodules" to "no")
        add("http.sslVerify" to "true")
        add("transfer.credentialsInUrl" to "die")
        // 签名程序钉回系统默认工具，仓库 gpg.program 预置命令不生效；
        // 是否签名仍由用户全局配置决定，这里只换程序不改开关。
        add("gpg.program" to "gpg")
        add("gpg.openpgp.program" to "gpg")
        add("gpg.ssh.program" to "ssh-keygen")
        add("gpg.x509.program" to "gpgsm")
        add("init.templateDir" to "")
        add("core.multiPackIndex" to "false")
        add("gc.auto" to "0")
        add("maintenance.auto" to "false")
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
            // remote.<name>.proxy：git:// 传输的代理命令，覆盖 core.gitProxy。
            section == "remote" && hasMiddle && leaf == "proxy" && value.isNotBlank() -> true
            // pager.<cmd>：特定子命令的分页程序。
            section == "pager" -> true
            // submodule.<name>.update = !<command>：子模块更新时执行。
            section == "submodule" && leaf == "update" && value.startsWith("!") -> true
            // protocol.<name>.allow = always/user 放行自定义传输（含 ext）。
            section == "protocol" && leaf == "allow" &&
                value.lowercase() in setOf("always", "user") -> true
            // http.<url>.sslVerify=false / sslCAInfo 等：按 URL 关 TLS 校验
            // 或换 CA，-c http.sslVerify 只覆盖无 URL 的键。
            section in setOf("http", "https") && hasMiddle &&
                leaf in setOf("sslverify", "sslcainfo", "sslcapath", "sslcert", "sslkey", "extraheader", "proxy") -> true
            // uploadpack/receive 的 hook 类键：push 到本地路径远程时子进程执行。
            section in setOf("uploadpack", "receive", "transfer") &&
                leaf in setOf("packobjectshook", "hook", "fsckobjects") && value.isNotBlank() &&
                leaf == "packobjectshook" -> true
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
