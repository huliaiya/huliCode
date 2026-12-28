package com.hulicode.feature.agent.domain.permission

/**
 * 内置安全白名单：常见且确属「只读、无副作用、无网络、不派生子进程」的命令前缀，自动放行不弹窗。
 *
 * 这是代码内置、不可变的白名单——刻意不落盘到 DataStore、更不进 `~/workspace`，契合授权层
 * 「规则绝不落盘到容器」的安全原则：容器内的 AI 无法读写本表给自己扩权。
 *
 * 设计原则（务必维持）：
 * - 只收录「无论如何传参都只读」的命令。任何能写文件、改状态、联网、或派生执行子进程的命令一律不收。
 * - 派生执行类绝不收：`node`/`python`/`ruby`/`sh -c`/`xargs`/`find -exec`/`env CMD`/`command CMD`/
 *   `source`/`.`/`eval`/`sed -i`/`awk system()`——否则 `env rm -rf /` 之类会被前缀规则误放行。
 * - 可写命令不收：`find`(可 -exec/-delete)、`sed`/`awk`(可 -i/system)、`tee`、`cp`/`mv`/`rm`/`ln`/
 *   `mkdir`/`rmdir`/`chmod`/`chown`/`touch`/`dd`。
 * - 网络类不收：`curl`/`wget`/`ssh`/`scp`/`rsync`。
 * - 泄密/可派生不收：`env`/`printenv`(泄环境变量且 `env CMD` 派生)。
 * - git 仅收「任意参数都只读且不触发仓库 config 命令键」的子命令；
 *   pull/clone/push/commit/add/reset/checkout/branch/tag/merge/rebase 不收，
 *   status/diff/show 也不收（见 GIT_READ_ONLY_PREFIXES 注释）。
 *
 * 匹配走 [ShellCommandParser.matches] 的 token 前缀语义：`git status` 命中 `git status -s`，但不命中 `git push`。
 *
 * 安全兜底：用户可在管理界面加 DENY 规则覆盖本白名单（DENY 在评估中优先于一切 ALLOW，含内置）。
 * 非可静态判定的命令（含命令替换/分组/绝对路径重定向）不走本白名单，仍弹窗。
 */
object BuiltInSafeCommands {

    /**
     * git 中「任意参数都只读且不触发仓库 config 命令键」的子命令前缀；
     * 写操作子命令不在此列，仍需弹窗授权（AUTO 最高权限口径不变）。
     *
     * status/diff/show 不收：不可信仓库 config 的通配族命令键
     * （filter.<driver>.clean 在 status 刷新索引时、diff.<driver>.textconv/
     * command 与 diff.external 在 diff/show --stat 时）无法用 env
     * GIT_CONFIG_* 逐个钉死，自动放行等于无审批执行仓库预置命令。
     * log 只收非 diff 形态（--oneline/--graph 等元数据）；一切隐含
     * diff 的形态（--stat 家族/--compact-summary/--name-only/-m/-c/
     * --remerge-diff/-S/-G pickaxe/-L 等）与 --show-signature 一律
     * 弹窗，见 [isGitConfigExecutableForm]；单值执行键
     * （log.showSignature/log.diffMerges/gpg.*.program 等）另由
     * 容器/远程 env 钉死。
     */
    private val GIT_READ_ONLY_PREFIXES: List<String> = listOf(
        "git log",
        "git rev-parse", "git ls-files", "git describe", "git for-each-ref",
        "git ls-tree", "git config --get",
        "git stash list"
        // 不收 git cat-file（凭 blob 哈希可读任意历史文件内容，含已删除的 .env）、
        // git remote -v（远程 URL 常内嵌访问令牌）、git blame（逐行输出文件内容）。
        // log 内容形态见 isGitHistoryContentForm。
    )

    /** 自动放行的安全命令前缀（按 token 前缀匹配）。 */
    val SAFE_PREFIXES: List<String> = listOf(
        // —— 目录/文件元信息查看（只读）——
        // 注意：tree（-o 可写文件）、file（-C -m 可写缓存）不收；less/more（LESSOPEN 可执行命令）不收；
        // sort（-o 可写任意文件）、uniq（第二参数可作输出文件）、date（-s 改系统时间）、hostname（可改主机名）不收。
        "ls", "pwd", "stat", "du", "df",
        "basename", "dirname", "realpath", "readlink",
        // —— 文件内容查看（只读；相对重定向写工作区文件由 ShellCommandParser 既定策略视为可接受）——
        "cat", "head", "tail", "wc", "nl", "tac", "paste", "column",
        // —— 搜索（只读）——
        "grep", "egrep", "fgrep", "rg", "ack", "zgrep",
        // —— 文本处理（只读，输出到 stdout；不含 sed/awk，二者可 -i/ system 改文件）——
        "cut", "tr", "fold", "fmt", "expand", "unexpand", "rev", "comm", "diff", "cmp",
        // —— 信息/查找/系统监视（只读；不含 env/printenv——会泄环境变量且可派生执行）——
        "echo", "printf", "whoami", "id", "uname", "uptime", "nproc", "cal",
        "which", "type", "whereis", "getconf",
        // 不收 ps（命令行常带令牌）、history（历史命令常带密钥）、locate/lsof（枚举敏感路径）。
        "top", "free", "htop", "vmstat", "lscpu", "lsblk", "arch", "clear", "true", "false"
    ) + GIT_READ_ONLY_PREFIXES

    /** 搜索类程序的可执行参数：`rg --pre=cmd` 会对每个文件执行外部命令，必须拒绝自动放行。 */
    private val SEARCH_DANGEROUS_TOKENS = setOf("--pre", "--pre-glob", "--search-zip", "-z", "--hostname-bin", "--type-add")

    /** ack 的可执行参数：--pager=<cmd> 以外部命令分页、--output=<perl 表达式> 直接求值、
     *  --ackrc=<file> 可加载含 pager 的配置、--filter 读 stdin 过滤执行。 */
    private val ACK_DANGEROUS_PREFIXES = listOf("--pager", "--output", "--ackrc", "--filter")

    /** git 只读子命令中能写文件/触发外部程序的选项：
     *  `git log --output=<file>` 写文件、--ext-diff/--textconv 执行
     *  diff 驱动、--show-signature 执行 gpg 程序。 */
    private val GIT_DANGEROUS_TOKENS = setOf(
        "--output", "--ext-diff", "--open-files-in-pager",
        "--show-signature", "--textconv"
    )

    /**
     * git log/stash 中隐含 diff 的长选项全集：只要出现就走 diff 机器
     * （算行数/内容比较/重命名检测），可触发仓库 config 的
     * diff.<driver>.textconv/command 与 diff.external，无审批不得
     * 执行。此前只列了 --stat 等少数几个，--remerge-diff/
     * --compact-summary/--stat-width/--name-only/--dirstat 等形态
     * 仍被自动放行（记忆规则同漏）。含：
     * - 统计/名单类 diff 格式：--stat 家族（含 --stat-width 等
     *   只改宽度的形态，git 对 log 单独给它也开启 stat 输出）、
     *   --compact-summary/--shortstat/--numstat/--name-only/
     *   --name-status/--raw/--summary/--check/--dirstat 家族/
     *   --cumulative；
     * - 补丁类：--patch 家族/--unified/--word-diff/--color-words/
     *   --function-context/--inter-hunk-context/--binary/--text；
     * - 合并 diff 类：--cc/-c/-m 的长形态 --diff-merges/
     *   --remerge-diff/--combined-all-paths；
     * - 内容搜索/重命名检测类：--pickaxe 家族（-S/-G 的长形态）、
     *   --follow/--find-renames/--find-copies(-harder)/
     *   --break-rewrites/--diff-filter。
     * 匹配含 git 长选项缩写（--stat-w/--compact/--remerge/
     * --textc 等无歧义缩写 git 照样执行）与同族变体
     * （--dirstat-by-file），见 [isGitLogDiffToken]；--no-* 否定
     * 形态（--no-patch/--no-textconv 等）是关 diff，不算。
     */
    private val GIT_LOG_DIFF_TOKENS = setOf(
        "--stat", "--stat-width", "--stat-name-width",
        "--stat-graph-width", "--stat-count", "--compact-summary",
        "--shortstat", "--numstat", "--name-only", "--name-status",
        "--raw", "--summary", "--check", "--dirstat",
        "--dirstat-by-file", "--cumulative",
        "--patch", "--patch-with-stat", "--patch-with-raw",
        "--unified", "--word-diff", "--color-words",
        "--function-context", "--inter-hunk-context", "--binary",
        "--text", "--cc", "--combined-all-paths", "--remerge-diff",
        "--diff-merges", "--follow", "--find-renames",
        "--find-copies", "--find-copies-harder", "--break-rewrites",
        "--diff-filter", "--pickaxe-regex", "--pickaxe-all"
    )

    /**
     * git log/stash 中隐含 diff 的短选项字符：p/u/U/W 补丁、
     * c 合并 diff、m 合并逐父 diff、S/G pickaxe 内容搜索、
     * M/C/B 重命名/复制/改写检测、L 行级 log（输出补丁）。
     * 组合形态（-mp/-Sfoo/-M90%/-U3）同样算。注意 log 的 -a 是
     * --all（全部引用）不是 diff 的 --text，不在此列。
     * 此前 -m/-S/-G 只在历史内容判定里，记忆规则复用的
     * [isGitConfigExecutableForm] 不含它们，存量 `Bash(git log)`
     * 记忆仍可无审批放行。
     */
    private val GIT_LOG_DIFF_SHORT_FLAGS = setOf(
        'p', 'u', 'U', 'W', 'c', 'm', 'S', 'G', 'M', 'C', 'B', 'L'
    )

    /** 搜索读隐藏/被忽略文件的开关（rg/ack/grep 通用形态）。 */
    private val SEARCH_HIDDEN_FLAGS = setOf(
        "--hidden", "--no-ignore", "--no-ignore-vcs", "--no-ignore-parent",
        "--no-ignore-global", "--no-ignore-dot", "--unrestricted", "--all"
    )

    /** 敏感路径片段：命中即不自动放行（改走弹窗），防 `cat ~/.ssh/id_rsa`、`grep -r . ~/.hulicode`。 */
    private val SENSITIVE_PATH_FRAGMENTS = listOf(
        ".ssh", ".gnupg", ".aws", ".hulicode", ".env", "id_rsa", "id_ed25519",
        "credentials", "permissions.json", ".pem", ".key", "keystore", ".netrc"
    )

    /** 该段是否命中任一内置安全前缀。 */
    fun isSafe(segmentTokens: List<String>): Boolean {
        // 段首环境变量赋值（LESSOPEN=... / GIT_EXTERNAL_DIFF=... 等）可借白名单程序执行任意命令，不自动放行。
        if (ShellCommandParser.hasLeadingEnvAssignment(segmentTokens)) return false
        val program = segmentTokens.firstOrNull()?.substringAfterLast('/')
        if (program == "rg" || program == "ack" || program == "zgrep") {
            if (segmentTokens.any { t -> t in SEARCH_DANGEROUS_TOKENS || t.startsWith("--pre=") || t.startsWith("--pre-glob=") || t.startsWith("--hostname-bin=") || t.startsWith("--type-add=") }) {
                return false
            }
            // 组合短 flag：rg -nz 的 z 即 --search-zip（解压读压缩包内容）。
            if (program == "rg" && segmentTokens.drop(1).any { t ->
                    t.startsWith("-") && !t.startsWith("--") && t.length > 1 &&
                        t.drop(1).contains('z')
                }
            ) {
                return false
            }
        }
        // ack 组合短 flag：-la 的 a 即 --all、u 即 --unrestricted，读隐藏文件。
        if (program == "ack" && segmentTokens.drop(1).any { t ->
                t.startsWith("-") && !t.startsWith("--") && t.length > 1 &&
                    t.drop(1).any { it == 'a' || it == 'u' }
            }
        ) {
            return false
        }
        // grep -d recurse / --directories=recurse 等价递归读目录（含隐藏文件）。
        if (program in setOf("grep", "egrep", "fgrep", "zgrep")) {
            val args = segmentTokens.drop(1)
            val directoriesRecurse = args.indices.any { i ->
                val t = args[i]
                t == "--directories=recurse" || t == "-drecurse" ||
                    ((t == "-d" || t == "--directories") &&
                        args.getOrNull(i + 1) == "recurse") ||
                    (t.startsWith("-") && !t.startsWith("--") && t.length > 2 &&
                        t.drop(1).contains('d') && t.endsWith("recurse"))
            }
            if (directoriesRecurse) return false
        }
        // git stash list/show -p 输出补丁（含历史敏感内容），不自动放行。
        if (program == "git" && segmentTokens.getOrNull(1) == "stash" &&
            segmentTokens.drop(2).any { t ->
                t == "--patch" || t.startsWith("--patch=") ||
                    (t.startsWith("-") && !t.startsWith("--") && t.length > 1 &&
                        t.drop(1).contains('p'))
            }
        ) {
            return false
        }
        if (program == "ack" && segmentTokens.any { t ->
                ACK_DANGEROUS_PREFIXES.any { p -> t == p || t.startsWith("$p=") }
            }
        ) {
            return false
        }
        // 搜索读隐藏/被忽略文件：rg --hidden/--no-ignore/-uu、ack --all 会把 .env 等
        // 隐藏文件内容读出来，目标路径在工作区内也必须弹窗（与 search 工具同一判定）。
        if (program in setOf("rg", "ack", "grep", "egrep", "fgrep", "zgrep") &&
            segmentTokens.drop(1).any { t ->
                t in SEARCH_HIDDEN_FLAGS || SEARCH_HIDDEN_FLAGS.any { f -> t.startsWith("$f=") } ||
                    (program == "rg" && t.startsWith("-") && !t.startsWith("--") && t.length > 1 &&
                        t.drop(1).all { it == 'u' }) ||
                    (program == "ack" && (t == "--all" || t == "-a"))
            }
        ) {
            return false
        }
        // grep -r/-R 递归读目录：`grep -r .` 会连 .env、.hulicode 一起读，
        // 递归形态一律不自动放行（显式文件参数的 grep 仍安全）。
        if (program in setOf("grep", "egrep", "fgrep", "zgrep") &&
            segmentTokens.drop(1).any { t ->
                t == "--recursive" || t == "--dereference-recursive" ||
                    (t.startsWith("-") && !t.startsWith("--") && t.length > 1 &&
                        t.drop(1).any { it == 'r' || it == 'R' })
            }
        ) {
            return false
        }
        if (program == "git") {
            // --output/--ext-diff/--textconv/--show-signature 等可写盘/
            // 执行外部程序的选项（含 --textc/--ext-d 等长选项缩写）。
            if (segmentTokens.any { isGitDangerousToken(it) }) {
                return false
            }
            // status/diff/show 与 log 的 diff 形态可被仓库 config 通配族
            // 命令键触发执行，env 钉不死通配族，一律弹窗（记忆规则同）。
            if (isGitConfigExecutableForm(segmentTokens)) return false
        }
        // 搜索跟随符号链接（rg -L/--follow、ack --follow、grep --dereference-recursive）：
        // 工作区内预置 link→~/.ssh 后递归搜索可读工作区外文件，不自动放行。
        // 组合短 flag 同样算（rg -nu 的 u 即 unrestricted，此前只认全 u 形态被绕过）。
        if (program in setOf("rg", "ack", "grep", "egrep", "fgrep", "zgrep") &&
            segmentTokens.drop(1).any { t ->
                t == "--follow" || t.startsWith("--follow=") ||
                    (program == "rg" && t.startsWith("-") && !t.startsWith("--") &&
                        t.length > 1 && t.drop(1).any { it == 'L' || it == 'u' })
            }
        ) {
            return false
        }
        // git 历史内容形态（diff 无参/show rev:path/log --patch-with-stat
        // 等）会整段输出历史文件内容（含曾提交又删除的密钥），不自动放行；
        // log 的 diff 格式形态（--stat/--name-only 等）已由上方
        // isGitConfigExecutableForm 拦截，只有纯元数据 log 仍安全。
        if (program == "git" && isGitHistoryContentForm(segmentTokens)) {
            return false
        }
        // git config --get 读远程 URL/凭据配置：URL 常内嵌令牌，
        // extraHeader/proxy/helper/askPass 等同样可能带凭据或命令。
        if (program == "git" && segmentTokens.drop(1).any { t ->
                val lower = t.lowercase()
                lower.contains("remote.") && lower.endsWith(".url") ||
                    lower.startsWith("credential") || lower.contains("token") ||
                    lower.contains("password") || lower.contains("secret") ||
                    lower.contains("extraheader") || lower.contains("proxy") ||
                    lower.contains("helper") || lower.contains("askpass") ||
                    lower.contains("sshcommand") || lower.contains("insteadof") ||
                    lower.contains("authorization") || lower.contains("cookie")
            }
        ) {
            return false
        }
        // diff -r 递归比较目录：会读 .env 等隐藏文件内容，不自动放行。
        if (program == "diff" && segmentTokens.drop(1).any { t ->
                t == "--recursive" ||
                    (t.startsWith("-") && !t.startsWith("--") && t.length > 1 &&
                        t.drop(1).any { it == 'r' })
            }
        ) {
            return false
        }
        // 参数指向工作区外绝对路径/家目录/上级目录/敏感片段：只读也不自动放行，
        // 否则桥接等非所有者驱动的会话可借 cat/grep 读任意文件。工作区内相对路径与
        // ~/workspace、/root/workspace 前缀仍自动放行。
        if (segmentTokens.drop(1).any { isOutsideOrSensitiveArg(it) }) return false
        return SAFE_PREFIXES.any { ShellCommandParser.matches(it, segmentTokens) }
    }

    /** 只输出元数据（文件名/统计/哈希）的 git diff/log/show 选项。 */
    private val GIT_METADATA_FLAGS = setOf(
        "--stat", "--shortstat", "--numstat", "--name-only", "--name-status",
        "--summary", "--raw", "--check", "--oneline", "--graph", "--decorate",
        "--no-decorate", "--abbrev-commit", "--no-abbrev-commit", "--source",
        "--notes", "--no-notes", "--walk-reflogs"
    )

    /**
     * 长选项名是否命中 [blocked] 集合：精确命中、同族变体
     * （--dirstat-by-file 之于 --dirstat）或 git 无歧义缩写
     * （--stat-w/--compact/--remerge/--textc，git parse-options
     * 照样执行）都算。--no-* 否定形态是关 diff/关执行，不算
     * （--no-patch/--no-textconv/--no-renames）；与开启形态同现
     * 时开启形态本身已被拦截，不依赖先后顺序判定。
     */
    private fun isBlockedLongOption(t: String, blocked: Set<String>): Boolean {
        if (!t.startsWith("--") || t.length <= 2) return false
        val name = t.substring(2).substringBefore('=')
        if (name.isEmpty() || name.startsWith("no-")) return false
        return blocked.any { option ->
            val blockedName = option.removePrefix("--")
            name == blockedName ||
                name.startsWith("$blockedName-") ||
                blockedName.startsWith(name)
        }
    }

    /** 可写盘/执行外部程序的 git 选项（含长选项缩写）。 */
    private fun isGitDangerousToken(t: String): Boolean =
        isBlockedLongOption(t, GIT_DANGEROUS_TOKENS)

    /**
     * 短选项串里真正生效的 flag 字符：S/G/M/C/B/U/L/n/O 带值，
     * 其后字符是值不是 flag（-Sfoo 只生效 S、-n5 只生效 n）；
     * 数字是 -<n> 条数简写，不是 flag。
     */
    private fun gitShortFlagChars(t: String): Set<Char> {
        if (!t.startsWith("-") || t.startsWith("--") || t.length <= 1) {
            return emptySet()
        }
        val flags = linkedSetOf<Char>()
        for (c in t.drop(1)) {
            if (c.isDigit()) continue
            flags += c
            if (c in setOf('S', 'G', 'M', 'C', 'B', 'U', 'L', 'n', 'O')) break
        }
        return flags
    }

    /** 单个 token 是否为 log/stash 隐含 diff 形态（长/短选项）。 */
    private fun isGitLogDiffToken(t: String): Boolean =
        isBlockedLongOption(t, GIT_LOG_DIFF_TOKENS) ||
            isGitDangerousToken(t) ||
            gitShortFlagChars(t).any { it in GIT_LOG_DIFF_SHORT_FLAGS }

    /** 输出历史文件内容的 git 选项（补丁/词级 diff/上下文展开）。 */
    private fun isGitPatchToken(t: String): Boolean {
        if (isBlockedLongOption(
                t,
                setOf(
                    "--patch", "--patch-with-stat", "--patch-with-raw",
                    "--unified", "--word-diff", "--color-words",
                    "--function-context", "--inter-hunk-context",
                    "--binary", "--cc", "--combined-all-paths",
                    "--textconv", "--ext-diff"
                )
            )
        ) return true
        // 组合短 flag：-p/-u/-U<n>/-W/-c/-L 任一即补丁形态（如 -U3、-pu）。
        return gitShortFlagChars(t).any {
            it == 'p' || it == 'u' || it == 'U' || it == 'W' ||
                it == 'c' || it == 'L'
        }
    }

    /**
     * 该 git 段是否可能被仓库 config 命令键触发执行（纯逻辑，供单测）：
     * status（filter clean/fsmonitor）、diff/show（textconv/diff driver/
     * external diff）整类算；log/stash list 的一切隐含 diff 形态
     * （--stat 家族/--compact-summary/--name-only/-m/-c/
     * --remerge-diff/-S/-G/-L 等，含长选项缩写与组合短 flag）与
     * 验签/写盘形态算，纯元数据 log（--oneline/--graph/--decorate）
     * 不算——其单值执行键已由 env 钉死（log.showSignature/
     * log.diffMerges/log.follow/gpg.*.program）。stash show 无参即
     * 输出补丁，整类算；describe --dirty/--broken 要跑 diff-index
     * 查工作树，同样算。记忆规则放行前复用同一判定，存量
     * `Bash(git log)`/`Bash(git status)` 记忆不再无审批执行
     * textconv 等仓库预置命令。
     */
    fun isGitConfigExecutableForm(segmentTokens: List<String>): Boolean {
        if (segmentTokens.firstOrNull()?.substringAfterLast('/') != "git") return false
        val sub = segmentTokens.getOrNull(1) ?: return false
        if (sub in setOf("status", "diff", "show")) return true
        val args = segmentTokens.drop(2)
        // -- 之后是 pathspec，不是选项（git log -- --stat 是查该路径）。
        val optionArgs = args.takeWhile { it != "--" }
        return when (sub) {
            // stash list 接受 log 选项，同样走 diff 机器；
            // stash show 无参即补丁，整类拦截。
            "log" -> optionArgs.any { isGitLogDiffToken(it) }
            "stash" -> args.firstOrNull() == "show" ||
                optionArgs.any { isGitLogDiffToken(it) }
            "describe" -> optionArgs.any {
                isBlockedLongOption(it, setOf("--dirty", "--broken"))
            }
            else -> false
        }
    }

    /**
     * git log/diff/show 是否为历史内容形态（纯逻辑，供单测）：
     * - diff/show 无元数据选项即输出补丁/文件内容（diff 无参、diff HEAD、
     *   show、show <rev>、show <rev>:<path> 全部算内容形态）；
     * - log 默认只输出提交元数据，但补丁选项、-S/-G pickaxe 内容搜索、
     *   --grep、--format 带 %b/%B 正文、--notes 展示备注都算内容形态；
     * - for-each-ref --format=%(contents) 输出标签/提交正文。
     */
    fun isGitHistoryContentForm(segmentTokens: List<String>): Boolean {
        val sub = segmentTokens.getOrNull(1) ?: return false
        val args = segmentTokens.drop(2)
        if (args.any { isGitPatchToken(it) }) return true
        // rev:path / :path 形态直接读 blob 内容。
        if (sub in setOf("show", "diff", "log") && args.any { t ->
                !t.startsWith("-") && t.contains(':') &&
                    !t.contains("://") && t.substringBefore(':').none { it == '/' }
            }
        ) return true
        return when (sub) {
            "diff", "show" -> args.none { t ->
                t in GIT_METADATA_FLAGS || GIT_METADATA_FLAGS.any { f -> t.startsWith("$f=") }
            }
            "log" -> args.any { t ->
                // -S/-G pickaxe、-m 合并 diff、-L 行级 log 含组合形态
                // （-mp/-Sfoo）；长形态含缩写（--diff-merges/--remerge）。
                gitShortFlagChars(t).any {
                    it == 'S' || it == 'G' || it == 'm' || it == 'L'
                } ||
                    isBlockedLongOption(
                        t,
                        setOf("--pickaxe-regex", "--pickaxe-all", "--diff-merges", "--remerge-diff")
                    ) ||
                    t.startsWith("--grep") ||
                    (t.contains("%b") || t.contains("%B")) ||
                    t == "--show-notes" || t.startsWith("--show-notes=")
            }
            "for-each-ref" -> args.any { t ->
                t.contains("%(contents") || t.contains("%(body") || t.contains("%(subject")
            }
            else -> false
        }
    }

    /** 段内任一参数指向工作区外/敏感路径（记忆规则放行前复用同一判定）。 */
    fun hasOutsideOrSensitiveArg(segmentTokens: List<String>): Boolean =
        segmentTokens.drop(1).any { isOutsideOrSensitiveArg(it) }

    fun isOutsideOrSensitiveArg(token: String): Boolean {
        val t = token.trim('"', '\'')
        // 动态展开形态无法静态判定目标：变量（$FILE/${FILE}/dir/$FILE、echo $TOKEN）、
        // ANSI-C 转义（$'\x2eenv'）一律按敏感处理改走弹窗。$HOME 前缀另有下方判定。
        if (t.startsWith("$") || t.contains("\${") || t.contains("/$") ||
            t.contains("=$") || t.contains("\\x") || t.contains("\\0")
        ) {
            return true
        }
        // brace 展开任一形态敏感即敏感：cat {.,x}env 展开含 .env，
        // 此前只做去花括号拼接检查被绕过。展开有界，防组合爆炸。
        if (t.contains('{') && t.contains(',')) {
            if (expandBraces(t).any { it != t && isOutsideOrSensitiveArg(it) }) return true
        }
        // --flag=/path、key=/path 形态取等号后的路径部分判定。
        val pathPart = if (t.contains('=') && (t.substringAfter('=').startsWith("/") ||
                t.substringAfter('=').startsWith("~") || t.substringAfter('=').contains('/'))
        ) {
            t.substringAfter('=')
        } else {
            t
        }
        val lower = pathPart.lowercase()
        // 通配形态：`cat .en*`、`cat .s*/id_*`、`cat */.env` 词法不含完整敏感片段，
        // 但展开后能命中敏感文件/目录。任一段 glob 能匹配敏感名即按敏感处理。
        if (pathPart.any { it == '*' || it == '?' || it == '[' } &&
            globCanMatchSensitive(pathPart)
        ) {
            return true
        }
        // brace 展开形态 `cat .{env,txt}`、`cat {a,.ssh}/x`：去掉花括号/逗号后
        // 再查敏感片段，避免拼接绕过。
        val braceStripped = lower.replace("{", "").replace("}", "").replace(",", "")
        if (SENSITIVE_PATH_FRAGMENTS.any { lower.contains(it) || braceStripped.contains(it) }) {
            // .env.example 等模板文件放行，避免误伤常见只读查看。
            if (!lower.endsWith(".env.example") && !lower.endsWith(".env.sample")) return true
        }
        // 先词法归一化再判工作区前缀：~/workspace/../../etc/passwd 此前凭前缀直接放行。
        val normalized = normalizeLexical(pathPart)
        return when {
            pathPart == "/dev/null" || pathPart == "/dev/stdout" || pathPart == "/dev/stderr" -> false
            normalized == "~/workspace" || normalized.startsWith("~/workspace/") -> false
            normalized == "/root/workspace" || normalized.startsWith("/root/workspace/") -> false
            pathPart.startsWith("/") -> true
            pathPart.startsWith("~/") || pathPart == "~" || pathPart.startsWith("~+") || pathPart.startsWith("~-") -> true
            pathPart.startsWith("\$HOME") || pathPart.startsWith("\${HOME}") -> true
            normalized == ".." || normalized.startsWith("../") -> true
            else -> false
        }
    }

    /** glob 路径任一段能否匹配敏感文件/目录名（`.en*`→`.env`、`.s*`→`.ssh`）。 */
    private fun globCanMatchSensitive(path: String): Boolean {
        val candidates = listOf(
            ".env", ".env.local", ".ssh", ".gnupg", ".aws", ".hulicode",
            "id_rsa", "id_ed25519", "credentials", "permissions.json", ".netrc",
            "keystore", "authorized_keys"
        )
        // 末段通配也可能展开为任意文件（含敏感名）：`cat *`、`cat .*`、`cat .e*`
        // 由候选匹配覆盖；纯 `*` 能匹配 .env 以外的敏感名（如 credentials）。
        return path.replace('\\', '/').split('/').any { segment ->
            segment.isNotEmpty() && segment != "." && segment != ".." &&
                candidates.any { globSegmentMatches(segment.lowercase(), it) }
        }
    }

    /** brace 展开（{a,b} 逗号形态，一层），最多 32 条，防组合爆炸。 */
    fun expandBraces(s: String): List<String> {
        val start = s.indexOf('{')
        if (start < 0) return listOf(s)
        var depth = 0
        var end = -1
        for (i in start until s.length) {
            if (s[i] == '{') depth++
            if (s[i] == '}') {
                depth--
                if (depth == 0) {
                    end = i
                    break
                }
            }
        }
        if (end < 0) return listOf(s)
        val inner = s.substring(start + 1, end)
        val alternatives = mutableListOf<String>()
        var innerDepth = 0
        var last = 0
        for (i in inner.indices) {
            when (inner[i]) {
                '{' -> innerDepth++
                '}' -> innerDepth--
                ',' -> if (innerDepth == 0) {
                    alternatives += inner.substring(last, i)
                    last = i + 1
                }
            }
        }
        alternatives += inner.substring(last)
        if (alternatives.size < 2) return listOf(s)
        return alternatives.take(32).map { s.substring(0, start) + it + s.substring(end + 1) }
    }

    fun globSegmentMatches(pattern: String, value: String): Boolean {
        if (pattern == value) return true
        if (!pattern.any { it == '*' || it == '?' || it == '[' }) return false
        val regex = StringBuilder("^")
        var i = 0
        while (i < pattern.length) {
            when (val c = pattern[i]) {
                '*' -> regex.append(".*")
                '?' -> regex.append(".")
                '[' -> {
                    val end = pattern.indexOf(']', i + 1)
                    if (end > i + 1) {
                        var cls = pattern.substring(i + 1, end)
                        if (cls.startsWith("!")) cls = "^" + cls.drop(1)
                        regex.append("[").append(cls.replace("\\", "\\\\")).append("]")
                        i = end
                    } else {
                        regex.append("\\[")
                    }
                }
                else -> regex.append(Regex.escape(c.toString()))
            }
            i++
        }
        regex.append("$")
        return runCatching { Regex(regex.toString()).matches(value) }.getOrDefault(false)
    }

    /** 词法折叠 `.`/`..`（不访问文件系统）；相对路径越出起点保留前导 `..`。 */
    private fun normalizeLexical(raw: String): String {
        val absolute = raw.startsWith("/")
        val parts = ArrayDeque<String>()
        for (part in raw.replace('\\', '/').split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty() && parts.last() != ".." && parts.last() != "~") {
                    parts.removeLast()
                } else if (!absolute) {
                    parts.addLast("..")
                }
                else -> parts.addLast(part)
            }
        }
        val joined = parts.joinToString("/")
        return if (absolute) "/$joined" else joined
    }
}
