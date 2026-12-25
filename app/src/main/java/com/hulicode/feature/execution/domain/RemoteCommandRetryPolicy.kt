package com.hulicode.feature.execution.domain

/**
 * SSH 传输断开后命令重试的判定（纯逻辑，可 JVM 单测）。
 *
 * 原则：只读命令重跑无副作用，可安全重试；写类或无法判断的命令只有确认
 * **尚未下发**到远端时才允许重试，否则视为可能已开始执行——不重试。
 * 判不准时一律按「不可重试」处理，宁可不重试也不重复执行。
 */
internal object RemoteCommandRetryPolicy {

    /**
     * 是否允许重跑该命令。[commandStarted] 表示命令是否已成功下发到远端
     * （exec channel 已打开）：未下发时任何命令都可安全重试；已下发时仅只读命令可重试。
     */
    fun canRetry(command: String, commandStarted: Boolean): Boolean =
        !commandStarted || isReadOnlyCommand(command)

    /**
     * 命令是否只读（重跑无远端副作用）。按命令结构保守判定：
     * 全部管道/串联段的命令头都在只读白名单内、且没有重定向与写类标记才算只读。
     */
    fun isReadOnlyCommand(command: String): Boolean {
        // 重定向（> >> 2> &> < >(...)）一律视为有副作用；以字符判断，避免逐个枚举写法。
        if (command.any { it == '>' || it == '<' }) return false
        return command.split(';').flatMap { it.split('\n') }.flatMap { segment ->
            segment.split(Regex("\\||&|\\$\\(")).flatMap { part ->
                part.split('`')
            }
        }.all { segment -> segmentIsReadOnly(segment) }
    }

    /** 单个串联段是否只读；空段与 cd 段视为中性，其余按命令头白名单判定。 */
    private fun segmentIsReadOnly(segment: String): Boolean {
        var tokens = segment.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        while (tokens.isNotEmpty() && tokens.first().matches(ENV_ASSIGNMENT)) {
            tokens = tokens.drop(1)
        }
        if (tokens.isEmpty()) return true
        var head = tokens.first()
        var rest = tokens.drop(1)
        if (head == "sudo" || head == "nohup" || head == "env") {
            if (rest.isEmpty()) return true
            head = rest.first()
            rest = rest.drop(1)
        }
        if (head == "cd") return true
        if (head == "git") {
            val sub = rest.firstOrNull() ?: return false
            return sub !in GIT_AMBIGUOUS_SUBCOMMANDS
        }
        if (head == "find") {
            return rest.none { it in DANGEROUS_FIND_FLAGS }
        }
        return head in READ_ONLY_HEADS
    }

    /** 只读命令头白名单：重跑均无远端副作用。 */
    private val READ_ONLY_HEADS = setOf(
        "ls", "cat", "head", "tail", "grep", "egrep", "fgrep", "rg", "stat", "wc", "du", "df",
        "file", "pwd", "which", "whereis", "whoami", "id", "hostname", "uname", "date", "env",
        "printenv", "echo", "printf", "test", "[", "true", "false", "readlink", "realpath",
        "basename", "dirname", "nproc", "free", "uptime", "ps", "md5sum", "sha1sum", "sha256sum",
        "sha512sum", "cksum", "cmp", "diff", "comm", "sort", "uniq", "cut", "fold", "nl", "od",
        "xxd", "hexdump", "tac", "rev", "seq", "column", "tree", "less", "more", "strings",
        "iconv", "jq", "yq", "ping", "ss", "netstat", "ifconfig", "dig", "nslookup", "host",
        "lsblk", "lscpu", "lsof", "getent", "locale"
    )

    /** git 子命令里读写两可的（`branch`/`tag`/`config`/`checkout` 等带参即写）不做只读判定。 */
    private val GIT_AMBIGUOUS_SUBCOMMANDS = setOf(
        "branch", "tag", "config", "checkout", "switch", "restore", "clean", "reset", "revert",
        "rebase", "merge", "cherry-pick", "apply", "add", "commit", "push", "pull", "fetch",
        "stash", "worktree", "submodule", "gc", "prune", "filter-branch", "notes", "replace"
    )

    /** find 的写类标志：命中即视为有副作用。 */
    private val DANGEROUS_FIND_FLAGS = setOf(
        "-delete", "-exec", "-execdir", "-ok", "-okdir", "-fprint", "-fprint0", "-fprintf"
    )

    private val ENV_ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*=.*")
    private val WHITESPACE = Regex("\\s+")

    /** 判断异常链上是否为 SSH 传输层断开（Broken transport / Connection reset / socket 关闭等）。 */
    fun isTransportLost(e: Throwable): Boolean {
        var cause: Throwable? = e
        var depth = 0
        while (cause != null && depth < 6) {
            if (cause is java.io.EOFException ||
                cause is net.schmizz.sshj.transport.TransportException ||
                cause is net.schmizz.sshj.connection.ConnectionException
            ) {
                return true
            }
            val msg = cause.message.orEmpty()
            if (msg == SSH_NOT_CONNECTED_MESSAGE) return true
            if (cause is java.io.IOException &&
                TRANSPORT_LOST_MESSAGE_MARKERS.any { msg.contains(it, ignoreCase = true) }
            ) {
                return true
            }
            cause = cause.cause
            depth++
        }
        return false
    }

    private const val SSH_NOT_CONNECTED_MESSAGE = "SSH 未连接"

    private val TRANSPORT_LOST_MESSAGE_MARKERS = listOf(
        "broken transport", "connection reset", "socket closed", "socket is closed",
        "connection was lost"
    )
}
