package com.hulicode.feature.agent.domain.permission

/**
 * shell 命令的安全静态分析器——授权系统的安全核心。
 *
 * 职责：把一条命令行拆成「顶层段」并分词，同时判断这条命令是否**可被静态判定**。
 * 自动放行只在「可判定 且 每一段都命中 ALLOW 规则」时发生；任何无法静态判定的构造都把命令
 * 降级为「必须弹窗、不可记忆」，避免授权被绕过。
 *
 * 安全约定（务必维持）：
 * - 引号感知：单/双引号内的 `&& || | ;` 等不视为分隔符，不会被错误拆段。
 * - 不可静态判定（[Analysis.analyzable] = false）的触发条件：
 *     · 命令替换 `$(...)`、反引号 `` `...` ``（双引号内仍生效，单引号内不生效）；
 *     · 子shell/分组括号 `(` `)`、进程替换 `<(` `>(`（均以裸 `(` 命中）；
 *     · 输出重定向到**绝对路径**（`> /...`、`>> /...`，含引号包裹的绝对路径）——可绕过 cwd 写到工作区外；
 *       但 `/dev/null`、`/dev/stdout`、`/dev/stderr` 仅丢弃输出或映射回当前进程 stdio，不落盘，视为安全；
 *       `/tmp/` 下不含 `..` 的目标是全局可写临时区，写入不构成越界，同样视为安全；
 *     · 相对输出目标含变量、通配符、家目录展开或越出 cwd 的 `..` 路径；
 *     · 未闭合的引号。
 *   普通相对重定向视为落在工作区内。fd 复制/关闭（`2>&1`、`>&-`）视为安全。输入重定向 `<` 不触发（读取风险较低）。
 *   重定向算子、fd 前缀（`2>`）、重定向目标与 fd 复制目标不计入分段 token，避免污染命令前缀或触发 `rm` 路径误判。
 * - 匹配按**字面首 token**：`/usr/bin/node` 不会被 `node` 规则命中（宁可多问，不误放）。
 * - 段首的环境赋值（`FOO=bar cmd`）在取程序名/匹配时被跳过，使 `FOO=bar git ...` 仍按 `git` 处理。
 */
object ShellCommandParser {

    /**
     * 触发「不可静态判定」的构造标识：解析结果与测试断言依赖这些稳定字符串，
     * 展示时由 ToolPermissionPolicyEngine 映射为当前语言的文案。
     */
    const val BLOCK_REDIRECT_ABSOLUTE_PREFIX = "输出重定向到绝对路径 "
    const val BLOCK_REDIRECT_DYNAMIC_PREFIX = "输出重定向到动态路径 "
    const val BLOCK_REDIRECT_OUTSIDE_PREFIX = "输出重定向可能越出工作区 "
    const val BLOCK_REDIRECT_INPUT_PREFIX = "输入重定向读取敏感或工作区外文件 "
    const val BLOCK_BACKTICK = "反引号命令替换"
    const val BLOCK_COMMAND_SUBSTITUTION = "命令替换 \$(...)"
    const val BLOCK_SUBSHELL_GROUP = "子 shell 或分组括号"
    const val BLOCK_UNCLOSED_QUOTE = "未闭合的引号"

    /**
     * @param segments 顶层每一段的 token 列表（已去引号、按空白分词；重定向算子与目标不入 token）。
     * @param analyzable 是否可静态判定；false 表示永不自动放行/记忆，只能单次放行。
     * @param blockers 触发「不可静态判定」的具体构造（如 `命令替换 $(...)`、`子 shell 括号`）。
     *   供授权弹窗与拦截原因回显：不告诉 AI 是哪一段出的问题，它只能反复整条重试。
     * @param hasUnsafeOutputRedirect 命令是否包含非空设备/非 fd 复制的实际文件输出重定向（含引号外、
     *   命令替换及反引号内部），供非 AUTO 模式的不可静态判定说明使用；AUTO 不据此拦截。
     */
    data class Analysis(
        val segments: List<List<String>>,
        val analyzable: Boolean,
        val blockers: List<String> = emptyList(),
        val hasUnsafeOutputRedirect: Boolean = false,
        /** 输出重定向写工作区内文件（相对目标或 ~/workspace、/root/workspace 前缀）：
         *  这是写操作，不得借内置安全白名单/记忆规则免确认（与 writeFile 的 ASK 对齐）。 */
        val hasWorkspaceOutputRedirect: Boolean = false
    )

    private const val NONE = 0
    private const val SINGLE = 1
    private const val DOUBLE = 2

    private const val REDIRECT_NONE = 0
    private const val REDIRECT_INPUT = 1
    private const val REDIRECT_OUTPUT = 2

    private data class SubstFrame(val outerQuote: Int, var parenDepth: Int = 0)

    /** 全局可写临时区前缀：重定向到这里不构成越界；目标含 `..` 时仍按绝对路径拦截。 */
    private const val SCRATCH_REDIRECT_PREFIX = "/tmp/"

    /** 仅丢弃输出或映射回当前进程 stdio 的安全设备路径：不落盘、不越出工作区。 */
    private val SAFE_ABSOLUTE_REDIRECT_TARGETS = setOf(
        "/dev/null",
        "/dev/stdout",
        "/dev/stderr"
    )

    private val INPUT_SENSITIVE_FRAGMENTS = listOf(
        ".ssh", ".gnupg", ".aws", ".hulicode", ".env", "id_rsa", "id_ed25519",
        "credentials", "permissions.json", ".pem", ".key", "keystore", ".netrc"
    )
    private val OUTPUT_SENSITIVE_FRAGMENTS = listOf(
        ".ssh", ".gnupg", ".aws", ".env", "id_rsa", "id_ed25519",
        "credentials", "permissions.json", ".pem", ".key", "keystore", ".netrc", "authorized_keys"
    )

    /** 段首环境赋值形如 `NAME=value`。 */
    private val ENV_ASSIGN = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*$")

    /** 常见命令包装器：解析危险命令时剥离其自身与选项，找到真正执行的程序。 */
    private val WRAPPER_PROGRAMS = setOf(
        "sudo", "command", "exec", "env", "busybox", "nohup", "timeout",
        "nice", "ionice", "stdbuf", "setsid", "doas", "runuser", "flock",
        "chroot", "nsenter", "unshare", "taskset", "chrt"
    )

    /** 解释器/壳：可执行任意内层命令，命中「始终允许」时不得只记程序名。 */
    private val INTERPRETER_PROGRAMS = setOf(
        "sh", "bash", "dash", "ash", "zsh", "ksh", "fish",
        "python", "python3", "node", "nodejs", "perl", "ruby", "php", "lua", "eval", "source", "."
    )

    /** 选项会带参数值（如 `sudo -u root`、`timeout -s KILL`），剥离包装器时需连同值一起跳过。 */
    private val WRAPPER_FLAGS_WITH_VALUE = setOf(
        "-u", "--user", "-g", "--group", "-C", "-h", "--host", "-p", "--prompt", "-r", "--role",
        "-t", "--type", "-T", "--command-timeout", "-U", "--other-user", "-s", "--signal", "-k", "--kill-after",
        "-n", "--adjustment", "-c", "--class", "--classdata", "-i", "-o", "-e", "--input", "--output", "--error",
        "-w", "--timeout", "-F", "--close", "-d", "--debug", "--root", "--wd", "--pid", "--mount", "--uts",
        "--ipc", "--net", "--user", "--cgroup"
    )

    /** 可派生执行子命令的程序（xargs/find -exec 等）：存量 ALLOW 前缀不得放行。 */
    private val DERIVING_PROGRAMS = setOf("xargs", "find", "parallel", "watch")

    private const val MAX_DEEP_DEPTH = 4

    private fun programName(token: String): String = token.substringAfterLast('/')

    fun analyze(command: String): Analysis {
        val segments = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        val token = StringBuilder()
        var tokenStarted = false
        var tokenHasQuoteOrEscape = false
        // 触发「不可静态判定」的构造清单：去重后随 Analysis 返回，供上层解释拦截原因。
        val blockers = mutableListOf<String>()
        fun block(reason: String) {
            if (reason !in blockers) blockers.add(reason)
        }
        var hasUnsafeOutputRedirect = false
        var hasWorkspaceOutputRedirect = false
        var quote = NONE
        // 命令替换 `$(...)` 嵌套栈：保存外层引号与内层括号深度，既正确配对嵌套引号，也不把配对括号误记为子 shell。
        val substStack = ArrayDeque<SubstFrame>()
        fun inSubst(): Boolean = substStack.isNotEmpty()
        // 顶层重定向状态：待目标 token 判定是否安全/绝对路径，且不把重定向目标放进命令参数 token。
        var redirectMode = REDIRECT_NONE
        // heredoc/herestring 的目标是定界符/字符串值，不是文件路径，不做路径判定。
        var redirectIsHeredoc = false
        // 命令替换 `$(...)` 内部的输出重定向状态：独立跟踪重定向目标，避免受外层 token 累积干扰。
        var subRedirectActive = false
        var subRedirectDepth = 0
        var subRedirectStarted = false
        val subRedirectBuf = StringBuilder()

        var i = 0
        val n = command.length

        // 输入重定向目标判定：`cat < ~/.ssh/id_rsa`、`grep x < .env` 此前目标被直接丢弃，
        // 内置白名单（cat/grep）凭空段自动放行。敏感片段/工作区外/动态目标一律不可静态判定。
        fun recordInputRedirectTarget(target: String) {
            if (target in SAFE_ABSOLUTE_REDIRECT_TARGETS || target == "/dev/stdin") return
            val lower = target.lowercase()
            val sensitive = INPUT_SENSITIVE_FRAGMENTS.any { lower.contains(it) } &&
                !lower.endsWith(".env.example") && !lower.endsWith(".env.sample")
            val outside = when {
                target.startsWith("~/workspace/") || target == "~/workspace" -> target.contains("/../") || target.endsWith("/..")
                target.startsWith("/root/workspace/") || target == "/root/workspace" -> target.contains("/../") || target.endsWith("/..")
                target.startsWith("/") || target.startsWith("~/") || target == "~" ||
                    target.startsWith("~+") || target.startsWith("~-") -> true
                target.contains('$') || target.contains('`') ||
                    target.contains('*') || target.contains('?') || target.contains('[') -> true
                target == ".." || target.startsWith("../") || target.contains("/../") ||
                    target.endsWith("/..") -> true
                else -> false
            }
            if (sensitive || outside) block("$BLOCK_REDIRECT_INPUT_PREFIX$target")
        }

        fun recordOutputRedirectTarget(target: String) {
            if (target in SAFE_ABSOLUTE_REDIRECT_TARGETS) return
            // 输出重定向直写敏感文件（`echo x > .env`、`> ~/.ssh/authorized_keys` 的相对形态）
            // 同样不可静态判定；.hulicode 目录本身不算（tmp/截图等正常写入）。
            val lower = target.lowercase()
            if (OUTPUT_SENSITIVE_FRAGMENTS.any { lower.contains(it) } &&
                !lower.endsWith(".env.example") && !lower.endsWith(".env.sample")
            ) {
                hasUnsafeOutputRedirect = true
                block("$BLOCK_REDIRECT_INPUT_PREFIX$target")
                return
            }
            if (target.startsWith("/")) {
                if (target.startsWith(SCRATCH_REDIRECT_PREFIX) && ".." !in target.split('/')) return
                hasUnsafeOutputRedirect = true
                block("$BLOCK_REDIRECT_ABSOLUTE_PREFIX$target")
                return
            }
            if (target.contains('$') || target.contains('`') || target.startsWith('~') ||
                target.contains('*') || target.contains('?') || target.contains('[')) {
                hasUnsafeOutputRedirect = true
                block("$BLOCK_REDIRECT_DYNAMIC_PREFIX$target")
                return
            }
            var depth = 0
            for (part in target.split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> {
                        depth--
                        if (depth < 0) {
                            hasUnsafeOutputRedirect = true
                            block("$BLOCK_REDIRECT_OUTSIDE_PREFIX$target")
                            return
                        }
                    }
                    else -> depth++
                }
            }
            // 相对目标落在 cwd（工作区）内：是真实写文件，标记后由引擎改走逐次确认，
            // 不得借 echo/cat 等安全白名单或记忆规则免确认写工作区。
            hasWorkspaceOutputRedirect = true
        }

        fun finishSubRedirect() {
            if (!subRedirectActive) return
            if (subRedirectStarted) {
                recordOutputRedirectTarget(subRedirectBuf.toString())
            } else {
                hasUnsafeOutputRedirect = true
            }
            subRedirectActive = false
            subRedirectStarted = false
            subRedirectBuf.setLength(0)
        }

        fun flushToken() {
            if (tokenStarted) {
                val t = token.toString()
                when (redirectMode) {
                    REDIRECT_NONE -> current.add(t)
                    REDIRECT_INPUT -> if (!redirectIsHeredoc) recordInputRedirectTarget(t)
                    REDIRECT_OUTPUT -> recordOutputRedirectTarget(t)
                }
                redirectMode = REDIRECT_NONE
                redirectIsHeredoc = false
                token.setLength(0)
                tokenStarted = false
                tokenHasQuoteOrEscape = false
            }
        }

        fun flushBeforeRedirectOperator() {
            // 紧邻重定向符的未引用纯数字前缀（如 `2>/dev/null`、`2>&1` 中的 `2`）属于 fd 编号，不是命令参数。
            if (redirectMode == REDIRECT_NONE && tokenStarted && !tokenHasQuoteOrEscape && token.all { it in '0'..'9' }) {
                token.setLength(0)
                tokenStarted = false
                tokenHasQuoteOrEscape = false
            } else {
                flushToken()
            }
        }

        fun flushSegment() {
            flushToken()
            if (redirectMode == REDIRECT_OUTPUT) {
                hasUnsafeOutputRedirect = true
            }
            redirectMode = REDIRECT_NONE
            redirectIsHeredoc = false
            if (current.isNotEmpty()) {
                segments.add(current)
                current = mutableListOf()
            }
        }

        /**
         * 判断 `>&` / `<&` 之后是否为 fd 复制或关闭（如 `2>&1`、`>&2`、`2>&-`），
         * 若是则返回消费后的下标；否则按文件重定向（如 `>& /dev/null`）返回 -1。
         */
        fun consumeFdDupTargetEnd(startAfterAmp: Int): Int {
            var k = startAfterAmp
            while (k < n && (command[k] == ' ' || command[k] == '\t')) k++
            if (k >= n) return -1
            if (command[k] == '-') {
                k++
            } else if (command[k] in '0'..'9') {
                while (k < n && command[k] in '0'..'9') k++
            } else {
                return -1
            }
            val atBoundary = k >= n || command[k].isWhitespace() ||
                command[k] == ';' || command[k] == '&' || command[k] == '|' ||
                command[k] == '>' || command[k] == '<' ||
                command[k] == '(' || command[k] == ')'
            return if (atBoundary) k else -1
        }

        fun consumeBacktick(inDoubleQuote: Boolean) {
            block(BLOCK_BACKTICK)
            token.append('`')
            tokenStarted = true
            if (subRedirectActive) {
                subRedirectBuf.append('`')
                subRedirectStarted = true
            }
            var j = i + 1
            val inner = StringBuilder()
            while (j < n) {
                val bc = command[j]
                if (bc == '`') {
                    token.append('`')
                    if (subRedirectActive) subRedirectBuf.append('`')
                    j++
                    break
                } else if (bc == '\\' && j + 1 < n) {
                    val nx = command[j + 1]
                    token.append(bc).append(nx)
                    if (subRedirectActive) subRedirectBuf.append(bc).append(nx)
                    if (nx == '$' || nx == '`' || nx == '\\' || (inDoubleQuote && nx == '"')) {
                        inner.append(nx)
                    } else if (nx != '\n') {
                        inner.append(bc).append(nx)
                    }
                    j += 2
                } else {
                    token.append(bc)
                    if (subRedirectActive) subRedirectBuf.append(bc)
                    inner.append(bc)
                    j++
                }
            }
            if (inner.isNotEmpty()) {
                val sub = analyze(inner.toString())
                sub.blockers.forEach { block(it) }
                if (sub.hasUnsafeOutputRedirect) hasUnsafeOutputRedirect = true
                if (sub.hasWorkspaceOutputRedirect) hasWorkspaceOutputRedirect = true
            }
            i = j
        }

        while (i < n) {
            val c = command[i]
            when (quote) {
                SINGLE -> {
                    if (c == '\'') {
                        quote = NONE
                        tokenStarted = true
                        tokenHasQuoteOrEscape = true
                        if (subRedirectActive) subRedirectStarted = true
                    } else {
                        token.append(c)
                        tokenStarted = true
                        if (subRedirectActive) {
                            subRedirectBuf.append(c)
                            subRedirectStarted = true
                        }
                    }
                    i++
                }
                DOUBLE -> {
                    when {
                        c == '"' -> {
                            quote = NONE
                            tokenStarted = true
                            tokenHasQuoteOrEscape = true
                            if (subRedirectActive) subRedirectStarted = true
                            i++
                        }
                        c == '\\' && i + 1 < n -> {
                            val nx = command[i + 1]
                            tokenHasQuoteOrEscape = true
                            when (nx) {
                                '"', '\\', '$', '`' -> {
                                    token.append(nx)
                                    tokenStarted = true
                                    if (subRedirectActive) {
                                        subRedirectBuf.append(nx)
                                        subRedirectStarted = true
                                    }
                                }
                                '\n' -> Unit
                                else -> {
                                    token.append('\\').append(nx)
                                    tokenStarted = true
                                    if (subRedirectActive) {
                                        subRedirectBuf.append('\\').append(nx)
                                        subRedirectStarted = true
                                    }
                                }
                            }
                            i += 2
                        }
                        // 双引号内命令替换/反引号仍会执行 → 不可静态判定。
                        c == '`' -> {
                            tokenHasQuoteOrEscape = true
                            consumeBacktick(inDoubleQuote = true)
                        }
                        c == '$' && i + 1 < n && command[i + 1] == '(' -> {
                            block(BLOCK_COMMAND_SUBSTITUTION)
                            substStack.addLast(SubstFrame(outerQuote = DOUBLE))
                            quote = NONE
                            token.append('$').append('(')
                            tokenStarted = true
                            if (subRedirectActive) {
                                subRedirectBuf.append('$').append('(')
                                subRedirectStarted = true
                            }
                            i += 2
                        }
                        else -> {
                            token.append(c)
                            tokenStarted = true
                            if (subRedirectActive) {
                                subRedirectBuf.append(c)
                                subRedirectStarted = true
                            }
                            i++
                        }
                    }
                }
                else -> { // 引号外
                    when {
                        c == '\'' -> {
                            quote = SINGLE
                            tokenStarted = true
                            tokenHasQuoteOrEscape = true
                            if (subRedirectActive) subRedirectStarted = true
                            i++
                        }
                        c == '"' -> {
                            quote = DOUBLE
                            tokenStarted = true
                            tokenHasQuoteOrEscape = true
                            if (subRedirectActive) subRedirectStarted = true
                            i++
                        }
                        c == '\\' -> {
                            tokenHasQuoteOrEscape = true
                            // 行末续行 `\<newline>`：整体跳过；其余转义取下一字符字面值。
                            if (i + 1 < n) {
                                val nx = command[i + 1]
                                if (nx != '\n') {
                                    token.append(nx)
                                    tokenStarted = true
                                    if (subRedirectActive) {
                                        subRedirectBuf.append(nx)
                                        subRedirectStarted = true
                                    }
                                }
                                i += 2
                            } else {
                                i++
                            }
                        }
                        c == '$' && i + 1 < n && command[i + 1] == '(' -> {
                            block(BLOCK_COMMAND_SUBSTITUTION)
                            substStack.addLast(SubstFrame(outerQuote = NONE))
                            token.append('$').append('(')
                            tokenStarted = true
                            if (subRedirectActive) {
                                subRedirectBuf.append('$').append('(')
                                subRedirectStarted = true
                            }
                            i += 2
                        }
                        c == '`' -> {
                            tokenHasQuoteOrEscape = true
                            consumeBacktick(inDoubleQuote = false)
                        }
                        // 分组括号 / 子 shell / 进程替换 `<( >(`（均含裸 `(`）→ 不可静态判定。
                        c == '(' -> {
                            if (inSubst()) {
                                substStack.last().parenDepth++
                                token.append(c)
                                tokenStarted = true
                                if (subRedirectActive) {
                                    subRedirectBuf.append(c)
                                    subRedirectStarted = true
                                }
                            } else {
                                flushSegment()
                                block(BLOCK_SUBSHELL_GROUP)
                            }
                            i++
                        }
                        c == ')' -> {
                            if (inSubst()) {
                                val top = substStack.last()
                                if (top.parenDepth > 0) {
                                    top.parenDepth--
                                    token.append(c)
                                    tokenStarted = true
                                    if (subRedirectActive) {
                                        subRedirectBuf.append(c)
                                        subRedirectStarted = true
                                    }
                                } else {
                                    if (subRedirectActive && substStack.size == subRedirectDepth) {
                                        finishSubRedirect()
                                    }
                                    substStack.removeLast()
                                    quote = top.outerQuote
                                    token.append(c)
                                    tokenStarted = true
                                    if (subRedirectActive) {
                                        subRedirectBuf.append(c)
                                        subRedirectStarted = true
                                    }
                                }
                            } else {
                                flushSegment()
                                block(BLOCK_SUBSHELL_GROUP)
                            }
                            i++
                        }
                        // 顶层段分隔符（在 $(...) 内仅作文本保留）。
                        c == '\n' || c == ';' -> {
                            if (inSubst()) {
                                if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                token.append(c)
                                tokenStarted = true
                            } else {
                                flushSegment()
                            }
                            i++
                        }
                        c == '&' -> {
                            if (i + 1 < n && command[i + 1] == '>') {
                                val opLen = if (i + 2 < n && command[i + 2] == '>') 3 else 2
                                if (inSubst()) {
                                    if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                    token.append(command, i, i + opLen)
                                    tokenStarted = true
                                    subRedirectActive = true
                                    subRedirectDepth = substStack.size
                                    subRedirectStarted = false
                                    subRedirectBuf.setLength(0)
                                } else {
                                    flushToken()
                                    redirectMode = REDIRECT_OUTPUT
                                }
                                i += opLen
                            } else {
                                val opLen = if (i + 1 < n && command[i + 1] == '&') 2 else 1
                                if (inSubst()) {
                                    if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                    token.append(command, i, i + opLen)
                                    tokenStarted = true
                                } else {
                                    flushSegment()
                                }
                                i += opLen
                            }
                        }
                        c == '|' -> {
                            val opLen = if (i + 1 < n && command[i + 1] == '|') 2 else 1
                            if (inSubst()) {
                                if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                token.append(command, i, i + opLen)
                                tokenStarted = true
                            } else {
                                flushSegment()
                            }
                            i += opLen
                        }
                        // 输出重定向：处理 `>`、`>>`、`>|`、`>&1`/`>&-`（fd 复制/关闭）及 `>&file`。
                        c == '>' -> {
                            if (i + 1 < n && command[i + 1] == '&') {
                                val dupEnd = consumeFdDupTargetEnd(i + 2)
                                if (dupEnd >= 0) {
                                    if (inSubst()) {
                                        if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                        token.append(command, i, dupEnd)
                                        tokenStarted = true
                                    } else {
                                        flushBeforeRedirectOperator()
                                    }
                                    i = dupEnd
                                } else {
                                    if (inSubst()) {
                                        if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                        token.append(">&")
                                        tokenStarted = true
                                        subRedirectActive = true
                                        subRedirectDepth = substStack.size
                                        subRedirectStarted = false
                                        subRedirectBuf.setLength(0)
                                    } else {
                                        flushBeforeRedirectOperator()
                                        redirectMode = REDIRECT_OUTPUT
                                    }
                                    i += 2
                                }
                            } else {
                                val opLen = if (i + 1 < n && (command[i + 1] == '>' || command[i + 1] == '|')) 2 else 1
                                if (inSubst()) {
                                    if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                    token.append(command, i, i + opLen)
                                    tokenStarted = true
                                    subRedirectActive = true
                                    subRedirectDepth = substStack.size
                                    subRedirectStarted = false
                                    subRedirectBuf.setLength(0)
                                } else {
                                    flushBeforeRedirectOperator()
                                    redirectMode = REDIRECT_OUTPUT
                                }
                                i += opLen
                            }
                        }
                        // 输入重定向：`<>` 按读写输出校验；`<&1`/`<&-` 为 fd 复制/关闭；
                        // `<<EOF`/`<<-EOF`/`<<<word` 的目标是定界符/字符串，不做路径判定。
                        c == '<' -> {
                            if (i + 1 < n && command[i + 1] == '<') {
                                var opLen = 2
                                if (i + 2 < n && (command[i + 2] == '<' || command[i + 2] == '-')) opLen = 3
                                if (inSubst()) {
                                    if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                    token.append(command, i, i + opLen)
                                    tokenStarted = true
                                } else {
                                    flushBeforeRedirectOperator()
                                    redirectMode = REDIRECT_INPUT
                                    redirectIsHeredoc = true
                                }
                                i += opLen
                            } else if (i + 1 < n && command[i + 1] == '>') {
                                if (inSubst()) {
                                    if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                    token.append("<>")
                                    tokenStarted = true
                                    subRedirectActive = true
                                    subRedirectDepth = substStack.size
                                    subRedirectStarted = false
                                    subRedirectBuf.setLength(0)
                                } else {
                                    flushBeforeRedirectOperator()
                                    redirectMode = REDIRECT_OUTPUT
                                }
                                i += 2
                            } else if (i + 1 < n && command[i + 1] == '&') {
                                val dupEnd = consumeFdDupTargetEnd(i + 2)
                                if (dupEnd >= 0) {
                                    if (inSubst()) {
                                        if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                        token.append(command, i, dupEnd)
                                        tokenStarted = true
                                    } else {
                                        flushBeforeRedirectOperator()
                                    }
                                    i = dupEnd
                                } else {
                                    if (inSubst()) {
                                        if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                        token.append("<&")
                                        tokenStarted = true
                                    } else {
                                        flushBeforeRedirectOperator()
                                        redirectMode = REDIRECT_INPUT
                                    }
                                    i += 2
                                }
                            } else {
                                if (inSubst()) {
                                    if (subRedirectActive && substStack.size == subRedirectDepth) finishSubRedirect()
                                    token.append('<')
                                    tokenStarted = true
                                } else {
                                    flushBeforeRedirectOperator()
                                    redirectMode = REDIRECT_INPUT
                                }
                                i++
                            }
                        }
                        c.isWhitespace() -> {
                            if (inSubst()) {
                                if (subRedirectActive && substStack.size == subRedirectDepth && subRedirectStarted) {
                                    finishSubRedirect()
                                }
                                token.append(c)
                                tokenStarted = true
                            } else {
                                flushToken()
                            }
                            i++
                        }
                        else -> {
                            token.append(c)
                            tokenStarted = true
                            if (subRedirectActive) {
                                subRedirectBuf.append(c)
                                subRedirectStarted = true
                            }
                            i++
                        }
                    }
                }
            }
        }
        finishSubRedirect()
        if (quote != NONE) block(BLOCK_UNCLOSED_QUOTE) // 未闭合引号：不可信
        flushSegment()
        return Analysis(segments, blockers.isEmpty(), blockers, hasUnsafeOutputRedirect, hasWorkspaceOutputRedirect)
    }

    /** 段首是否存在环境赋值前缀（`FOO=bar cmd`）：这类段的自动放行易被环境变量注入绕过，内置白名单与记忆规则不直接套用。 */
    fun hasLeadingEnvAssignment(tokens: List<String>): Boolean {
        var idx = 0
        while (idx < tokens.size && ENV_ASSIGN.matches(tokens[idx])) idx++
        return idx > 0
    }

    /**
     * 把顶层段展开成「深度段」：剥离环境赋值与 `sudo/env/command/exec/busybox` 等包装器，
     * 并递归展开 `sh -c '...'`、`eval ...` 等壳的内层命令。仅用于危险命令识别；
     * 授权匹配/展示仍以 [analyze] 的顶层段为准。
     */
    fun expandDeepSegments(segments: List<List<String>>): List<List<String>> {
        val out = mutableListOf<List<String>>()
        fun visit(tokens: List<String>, depth: Int) {
            if (depth > MAX_DEEP_DEPTH) return
            fun visitCode(code: String, codeDepth: Int) {
                analyze(code).segments.forEach { visit(it, codeDepth + 1) }
                // 解释器代码里的字符串字面量常就是内层命令：os.system("rm -rf /")、
                // execSync('curl ...')、awk system("...")。抽取引号内容再按 shell 解析。
                for (m in QUOTED_LITERAL.findAll(code)) {
                    val inner = m.groupValues[1].ifEmpty { m.groupValues[2] }
                    if (inner.isNotBlank() && inner != code) {
                        analyze(inner).segments.forEach { visit(it, codeDepth + 1) }
                    }
                }
            }
            // 命令替换/反引号内层命令：token 形如 $(rm -rf /) 或 `rm x`，此前深度展开
            // 完全看不见，DENY 规则可被 $(...) 包一层绕过。
            for (token in tokens) {
                for (inner in substitutionInners(token)) visitCode(inner, depth)
            }
            val rawProg = effectiveTokens(tokens).firstOrNull()?.let { programName(it) }
            if ((rawProg == "flock" || rawProg == "script") ) {
                val eff = effectiveTokens(tokens)
                val cIndex = eff.indexOf("-c")
                if (cIndex >= 0 && cIndex + 1 < eff.size) {
                    out += eff
                    visitCode(eff[cIndex + 1], depth)
                    return
                }
            }
            val stripped = stripWrappers(tokens)
            if (stripped.isEmpty()) return
            out += stripped
            val prog = programName(stripped[0])
            when {
                prog == "eval" && stripped.size > 1 ->
                    visitCode(stripped.drop(1).joinToString(" "), depth)
                prog in INTERPRETER_PROGRAMS && prog != "source" && prog != "." -> {
                    val codeIndex = stripped.indexOfFirst {
                        it == "-c" || it == "-e" || it == "-r" || it == "--eval" ||
                            (it.startsWith("-") && !it.startsWith("--") && it.length > 1 &&
                                (it.contains('c') || it.contains('e')) && prog in setOf("sh", "bash", "dash", "ash", "zsh", "ksh", "fish"))
                    }
                    if (codeIndex >= 0 && codeIndex + 1 < stripped.size) {
                        visitCode(stripped[codeIndex + 1], depth)
                    }
                    // 附着形态：python3 -c'code'、node --eval=code、perl -ecode。
                    for (token in stripped.drop(1)) {
                        when {
                            token.startsWith("--eval=") -> visitCode(token.removePrefix("--eval="), depth)
                            token.length > 2 && (token.startsWith("-c") || token.startsWith("-e")) &&
                                !token.startsWith("--") -> visitCode(token.drop(2), depth)
                        }
                    }
                }
                prog in setOf("awk", "gawk", "mawk", "sed") ->
                    stripped.drop(1).forEach { visitCode(it, depth) }
                prog == "tar" -> {
                    val idx = stripped.indexOfFirst { it == "--to-command" || it.startsWith("--to-command=") }
                    if (idx >= 0) {
                        val code = stripped[idx].substringAfter('=', "")
                            .ifEmpty { stripped.getOrNull(idx + 1).orEmpty() }
                        if (code.isNotEmpty()) visitCode(code, depth)
                    }
                }
                prog == "xargs" || prog == "parallel" || prog == "watch" -> {
                    innerCommandAfterFlags(stripped)?.let { visit(it, depth + 1) }
                }
                prog == "find" -> {
                    var i = 1
                    while (i < stripped.size) {
                        if (stripped[i] in setOf("-exec", "-execdir", "-ok", "-okdir")) {
                            val inner = stripped.drop(i + 1).takeWhile { it != ";" && it != "+" }
                            if (inner.isNotEmpty()) visit(inner, depth + 1)
                            i += 1 + inner.size
                        } else {
                            i++
                        }
                    }
                }
            }
        }
        segments.forEach { visit(it, 0) }
        return out
    }

    private val QUOTED_LITERAL = Regex("""'([^']*)'|"([^"]*)"""")

    /** 抽取 token 内 $(...) 与反引号的内层命令文本（支持嵌套括号）。 */
    private fun substitutionInners(token: String): List<String> {
        val inners = mutableListOf<String>()
        var i = 0
        while (i < token.length) {
            when {
                token.startsWith("$(", i) -> {
                    var depth = 1
                    var j = i + 2
                    while (j < token.length && depth > 0) {
                        if (token[j] == '(') depth++
                        if (token[j] == ')') depth--
                        j++
                    }
                    if (depth == 0) inners += token.substring(i + 2, j - 1)
                    i = j
                }
                token[i] == '`' -> {
                    val end = token.indexOf('`', i + 1)
                    if (end > i) {
                        inners += token.substring(i + 1, end)
                        i = end + 1
                    } else {
                        i++
                    }
                }
                else -> i++
            }
        }
        return inners
    }

    /** xargs/parallel/watch 的内层命令：跳过自身 flag（带值 flag 连值跳过）后的剩余 token。 */
    private fun innerCommandAfterFlags(tokens: List<String>): List<String>? {
        val flagsWithValue = setOf(
            "-I", "-i", "-n", "-P", "-d", "-a", "-E", "-s", "-L", "-l", "--replace",
            "--max-args", "--max-procs", "--delimiter", "--arg-file", "--eof",
            "--max-chars", "--max-lines", "-j", "--jobs", "--timeout", "-t", "--interval"
        )
        var i = 1
        while (i < tokens.size) {
            val t = tokens[i]
            if (t == "--") {
                i++
                break
            }
            if (!t.startsWith("-") || t == "-") break
            i += if (t in flagsWithValue && i + 1 < tokens.size) 2 else 1
        }
        val inner = tokens.drop(i).takeWhile { it != ":::" && it != ":::+ " .trim() }
        return inner.takeIf { it.isNotEmpty() }
    }

    /** 剥离段首环境赋值与常见包装器（含其选项），返回真正执行的命令 token。 */
    private fun stripWrappers(tokens: List<String>): List<String> {
        var t = effectiveTokens(tokens)
        var guard = 0
        while (t.isNotEmpty() && guard++ < MAX_DEEP_DEPTH) {
            val prog = programName(t[0])
            var next = t
            when (prog) {
                "sudo", "command", "exec", "nohup", "busybox", "nice", "ionice", "stdbuf",
                "setsid", "doas", "runuser", "nsenter", "unshare", "taskset", "chrt" -> {
                    var i = 1
                    while (i < t.size && t[i].startsWith("-")) {
                        i += if (t[i] in WRAPPER_FLAGS_WITH_VALUE && i + 1 < t.size) 2 else 1
                    }
                    // taskset/chrt 的位置参数是掩码/优先级，跳过后才是命令。
                    if ((prog == "taskset" || prog == "chrt") && i < t.size &&
                        t[i].all { it.isDigit() || it == ',' || it == '-' }
                    ) {
                        i++
                    }
                    next = t.drop(i)
                }
                "env" -> {
                    var i = 1
                    while (i < t.size && (t[i].startsWith("-") || ENV_ASSIGN.matches(t[i]))) i++
                    next = t.drop(i)
                }
                "timeout", "chroot", "flock" -> {
                    var i = 1
                    while (i < t.size && t[i].startsWith("-")) {
                        i += if (t[i] in WRAPPER_FLAGS_WITH_VALUE && i + 1 < t.size) 2 else 1
                    }
                    if (i < t.size) i++ // duration / newroot / lockfile
                    next = t.drop(i)
                }
                else -> {}
            }
            if (next == t || next.isEmpty()) return t
            t = next
        }
        return t
    }

    /** 跳过段首环境赋值后的有效 token（用于取程序名与匹配）。 */
    private fun effectiveTokens(tokens: List<String>): List<String> {
        var idx = 0
        while (idx < tokens.size && ENV_ASSIGN.matches(tokens[idx])) idx++
        return if (idx == 0) tokens else tokens.subList(idx, tokens.size)
    }

    /** 该段默认记忆的命令前缀 = 程序名 token；空段返回 null。 */
    fun programPrefix(tokens: List<String>): String? = effectiveTokens(tokens).firstOrNull()

    /**
     * 已知的「子命令分发器」程序：其第一个非 flag 参数是子命令（`git pull`/`npm install`/`cargo build`）。
     * 对这类程序，「始终允许」应连子命令一起记忆，避免仅记 `git` 就把 `git push`/`git reset --hard` 等
     * 一并放行。非分发器程序仍按程序名整体记忆（`cat`/`ls` 等）。
     */
    private val SUBCOMMAND_DISPATCHERS = setOf(
        "git", "gh",
        "npm", "npx", "yarn", "pnpm", "pnpx",
        "cargo", "rustup",
        "go",
        "pip", "pip3", "poetry", "uv", "conda",
        "gradle", "mvn", "sbt",
        "docker", "kubectl", "helm",
        "adb", "fastlane",
        "brew", "apt", "apt-get", "gem", "bundle",
        "az", "aws", "gcloud", "terraform", "ansible"
    )

    data class RmInfo(
        val isRm: Boolean,
        val isRecursive: Boolean,
        val isWildcard: Boolean,
        val targetPaths: List<String>
    )

    /** 解析该命令段是否为 rm 删除操作及其参数信息（是否递归、通配以及操作目标路径）。 */
    fun parseRmInfo(tokens: List<String>): RmInfo {
        val eff = stripWrappers(tokens)
        val program = eff.firstOrNull()
        if (program != "rm" && program?.endsWith("/rm") != true) {
            return RmInfo(isRm = false, isRecursive = false, isWildcard = false, targetPaths = emptyList())
        }
        var isRecursive = false
        var isWildcard = false
        val targetPaths = mutableListOf<String>()
        var hasDoubleDash = false
        for (i in 1 until eff.size) {
            val t = eff[i]
            if (!hasDoubleDash && t == "--") {
                hasDoubleDash = true
                continue
            }
            if (!hasDoubleDash && t.startsWith("-") && t != "-") {
                if (t == "--recursive" || (!t.startsWith("--") && (t.contains('r') || t.contains('R')))) {
                    isRecursive = true
                }
                continue
            }
            if (t.contains('*') || t.contains('?')) {
                isWildcard = true
            }
            targetPaths.add(t)
        }
        return RmInfo(isRm = true, isRecursive = isRecursive, isWildcard = isWildcard, targetPaths = targetPaths)
    }

    /**
     * 「始终允许」可记忆的命令前缀：
     * - rm 命令精细处理：递归/通配符删除不可记忆；普通单文件删除精细记忆为完整命令前缀；
     * - 非分发器程序：仅程序名（`cat`/`ls`），与 [programPrefix] 一致；
     * - 子命令分发器：程序名 + 紧随其后的第一个非 flag 子命令（`git pull`/`git clone`/`npm install`），
     *   程序名后紧跟 flag（如 `git --version`）时退化为仅程序名。空段返回 null。
     *
     * 匹配仍走 [matches] 的 token 前缀语义：`git pull` 命中 `git pull origin main`，但不命中 `git clone`，
     * 故不同子命令各自独立记忆、互不串放。
     */
    /** 段首程序是否为解释器/包装器/xargs/find 等可派生执行任意命令的程序。 */
    fun isInterpreterOrWrapper(tokens: List<String>): Boolean {
        val program = effectiveTokens(tokens).firstOrNull() ?: return false
        return programName(program) in INTERPRETER_PROGRAMS ||
            programName(program) in WRAPPER_PROGRAMS ||
            programName(program) in DERIVING_PROGRAMS
    }

    fun isDispatcherProgram(program: String): Boolean =
        programName(program) in SUBCOMMAND_DISPATCHERS

    fun rememberablePrefix(tokens: List<String>): String? {
        val eff = effectiveTokens(tokens)
        val program = eff.firstOrNull() ?: return null
        // 解释器/包装器可执行任意内层命令：仅记程序名会把任意命令一起放行，故不可记忆。
        if (isInterpreterOrWrapper(tokens)) return null
        val rmInfo = parseRmInfo(tokens)
        if (rmInfo.isRm) {
            if (rmInfo.targetPaths.isEmpty() || rmInfo.isRecursive || rmInfo.isWildcard) {
                return null
            }
            return eff.joinToString(" ")
        }
        if (programName(program) !in SUBCOMMAND_DISPATCHERS) return program
        // 分发器后紧跟全局 flag（git -C <dir> push、npm --prefix x publish）时子命令
        // 不在固定位置：退化为仅记程序名会把全部子命令一起放行，故不可记忆。
        val subcommand = eff.getOrNull(1)?.takeIf { !it.startsWith("-") } ?: return null
        return "$program $subcommand"
    }

    /** token 前缀匹配：规则 [pattern] 的 token 序列是该段有效 token 序列的前缀即命中。 */
    fun matches(pattern: String, segmentTokens: List<String>): Boolean {
        val patternTokens = pattern.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (patternTokens.isEmpty()) return false
        val eff = effectiveTokens(segmentTokens)
        if (eff.size < patternTokens.size) return false
        for (k in patternTokens.indices) if (eff[k] != patternTokens[k]) return false
        return true
    }

    /**
     * DENY 专用匹配（比 ALLOW 宽）：剥离包装器、程序名按 basename 比对
     * （`/bin/rm`、`command rm`、`env rm` 不得绕过 `Bash(rm)` 禁令），
     * rm 按标志语义比对（`rm -rf x` 禁令命中 `rm -r -f x`/`rm --recursive --force x`），
     * 分发器跳过全局 flag 找子命令（`git -C . push` 命中 `git push` 禁令）。
     */
    fun matchesDeny(pattern: String, segmentTokens: List<String>): Boolean {
        val patternTokens = pattern.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (patternTokens.isEmpty()) return false
        val eff = stripWrappers(segmentTokens)
        if (eff.isEmpty()) return false
        val patternProgram = programName(patternTokens[0])
        if (programName(eff[0]) != patternProgram) return false
        if (patternProgram == "rm") return rmDenyMatches(patternTokens, eff)
        if (patternTokens.size == 1) return true
        if (patternProgram in SUBCOMMAND_DISPATCHERS) {
            val patternSub = patternTokens.getOrNull(1)?.takeIf { !it.startsWith("-") }
            if (patternSub != null) {
                val segmentSub = dispatcherSubcommand(eff)
                if (segmentSub != patternSub) return false
                // 子命令之后的参数仍按前缀比对（如 git push origin 的更细禁令）。
                val rest = patternTokens.drop(2)
                if (rest.isEmpty()) return true
                val subIndex = eff.indexOf(patternSub)
                val segmentRest = if (subIndex >= 0) eff.drop(subIndex + 1) else emptyList()
                return segmentRest.size >= rest.size &&
                    rest.indices.all { segmentRest[it] == rest[it] }
            }
        }
        if (eff.size < patternTokens.size) return false
        for (k in 1 until patternTokens.size) if (eff[k] != patternTokens[k]) return false
        return true
    }

    /** 分发器子命令：跳过全局 flag（带值 flag 连值跳过）后的第一个非 flag token。 */
    private fun dispatcherSubcommand(tokens: List<String>): String? {
        var i = 1
        while (i < tokens.size) {
            val t = tokens[i]
            if (!t.startsWith("-")) return t
            i += if (t in DISPATCHER_FLAGS_WITH_VALUE && i + 1 < tokens.size) 2 else 1
        }
        return null
    }

    private val DISPATCHER_FLAGS_WITH_VALUE = setOf(
        "-C", "-c", "--git-dir", "--work-tree", "--namespace", "--prefix", "--registry",
        "--host", "--context", "--kubeconfig", "-n", "--namespace", "--profile", "--region"
    )

    private fun rmDenyMatches(patternTokens: List<String>, segmentTokens: List<String>): Boolean {
        fun flagsAndTargets(tokens: List<String>): Pair<Set<Char>, List<String>> {
            val flags = mutableSetOf<Char>()
            val targets = mutableListOf<String>()
            var doubleDash = false
            for (t in tokens.drop(1)) {
                when {
                    !doubleDash && t == "--" -> doubleDash = true
                    !doubleDash && t == "--recursive" -> flags += 'r'
                    !doubleDash && t == "--force" -> flags += 'f'
                    !doubleDash && t.startsWith("--") -> Unit
                    !doubleDash && t.startsWith("-") && t.length > 1 ->
                        t.drop(1).forEach { flags += it.lowercaseChar() }
                    else -> targets += t.trimEnd('/')
                }
            }
            return flags to targets
        }
        val (patternFlags, patternTargets) = flagsAndTargets(patternTokens)
        val (segmentFlags, segmentTargets) = flagsAndTargets(segmentTokens)
        // 禁令要求的标志（r/f 等）段内必须齐备；无标志禁令（Bash(rm)）命中一切 rm。
        if (!segmentFlags.containsAll(patternFlags)) return false
        if (patternTargets.isEmpty()) return true
        return patternTargets.all { it in segmentTargets }
    }
}
