package com.hulicode.feature.execution.domain

/**
 * 容器 profile 的安全净化：备份还原的 profile 来自不可信文件，
 * `extraBindings` / `extraArgs` 若原样落盘，恶意备份可把宿主私有目录
 * （`filesDir/credentials-private` 等）以 `-b` 绑进容器，容器内任意进程
 * 即可读走全部 Git token / 通用凭据；`extraArgs` 里的 `-r /`、`-R`、
 * `-q <宿主二进制>` 同理可逃出 rootfs。故还原时逐项净化（见
 * [sanitizeRestoredProfile]），引擎拼 argv 时再按同一规则过滤一遍
 * （纵深防御：存量已落盘的恶意 profile、符号链接源路径在启动时拦截）。
 *
 * 绑定源只放行公共存储与系统只读目录；App 私有目录、`/data`、根目录
 * 一律拒绝。用户在编辑页手动添加的绑定同样受此约束——把凭据私有目录
 * 绑进容器没有正当用途。
 */
object ContainerProfileSafety {

    /** profile id 白名单：id 会拼进 `rootfs_<id>` 目录名，含 `/`/`..` 可穿越到私有目录并被 purge 删除。 */
    private val PROFILE_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

    /** 绑定源允许的宿主前缀（公共存储 + 系统只读目录）。 */
    private val ALLOWED_SOURCE_PREFIXES = listOf(
        "/sdcard", "/storage/", "/mnt/sdcard", "/mnt/media_rw/",
        "/dev", "/sys", "/system", "/apex", "/vendor", "/product"
    )

    /** 绑定目标（容器内）禁止覆盖的路径：覆盖它们可劫持宿主注入的配置/技能或系统目录。 */
    private val FORBIDDEN_GUEST_PREFIXES = listOf(
        "/root/.hulicode", "/root/workspace", "/root/.ssh", "/root/.gnupg",
        "/root/.config", "/root/.local", "/etc", "/usr", "/bin", "/sbin",
        "/lib", "/lib64", "/proc", "/sys", "/dev"
    )

    /** 环境变量键名白名单形态。 */
    private val ENV_KEY_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]{0,127}$")

    /** 会影响宿主 proot 进程本身的 env 前缀：LD_PRELOAD 等可把公共目录里的 .so 载入 App 进程。 */
    private val FORBIDDEN_ENV_PREFIXES = listOf("LD_", "DYLD_", "PROOT_", "GLIBC_", "MALLOC_", "GIT_CONFIG_")

    /**
     * 不得由 profile / MCP 等外部配置覆写的宿主 env 键：PATH/HOME 决定 proot 与
     * 容器内命令的解析与家目录，SHELL/USER/LOGNAME/TMPDIR 同理只由宿主设定。
     * 大小写不敏感比较（env 键在部分工具链里会被归一化）。
     */
    private val FORBIDDEN_ENV_KEYS = setOf(
        "PATH", "HOME", "SHELL", "USER", "LOGNAME", "TMPDIR",
        // 工具链启动注入：改 credential.helper、ssh 命令或解释器启动代码，
        // 会污染后续所有 git/node/python/java/shell 调用语义。
        "GIT_SSH_COMMAND", "GIT_ASKPASS", "SSH_ASKPASS", "GIT_CONFIG_GLOBAL",
        "GIT_CONFIG_SYSTEM", "GIT_DIR", "GIT_WORK_TREE",
        "NODE_OPTIONS", "PYTHONSTARTUP", "PYTHONPATH", "PYTHONHOME",
        "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS",
        "BASH_ENV", "ENV", "ZDOTDIR", "RUBYOPT", "PERL5OPT", "PERL5LIB",
        // 执行影响型：pager/editor/browser 可在 git/less/man 时执行任意命令，
        // 工具链变量可改编译/运行搜索路径与注入参数。
        "GIT_PAGER", "PAGER", "MANPAGER", "EDITOR", "VISUAL", "BROWSER",
        "LESSOPEN", "LESSCLOSE", "GIT_EDITOR", "GIT_SEQUENCE_EDITOR",
        "GIT_TEMPLATE_DIR", "GIT_EXEC_PATH", "GIT_EXTERNAL_DIFF", "GIT_MERGE_AUTOEDIT",
        "NODE_PATH", "GOFLAGS", "GOROOT", "GOPATH",
        "CC", "CXX", "LD", "AR", "RANLIB", "MAKEFLAGS", "MFLAGS",
        "RUSTC", "RUSTFLAGS", "RUSTDOCFLAGS", "CARGO_HOME",
        "GRADLE_OPTS", "MAVEN_OPTS", "JAVA_OPTS", "CLASSPATH",
        "LUA_PATH", "LUA_CPATH", "RUBYLIB", "GEM_PATH", "GEM_HOME",
        "PYTHONBREAKPOINT", "PYTHONINSPECT", "OPENSSL_CONF",
        "SSL_CERT_FILE", "SSL_CERT_DIR", "CURL_HOME", "WGETRC",
        "HULICODE_IPC_TOKEN", "HULICODE_IPC_SOCKET"
    )

    /** 该 env 键是否被黑名单拦截（供 MCP 等入口在保存/连接前提示被丢弃的键）。 */
    fun isForbiddenEnvKey(key: String): Boolean {
        val upper = key.uppercase()
        return upper in FORBIDDEN_ENV_KEYS ||
            FORBIDDEN_ENV_PREFIXES.any { upper.startsWith(it) } ||
            !ENV_KEY_REGEX.matches(key)
    }

    private val SHELL_PATH_REGEX = Regex("^/(bin|usr/bin|usr/local/bin)/[A-Za-z0-9._+-]{1,64}$")

    fun isSafeProfileId(id: String): Boolean =
        PROFILE_ID_REGEX.matches(id) && id != ContainerProfile.BUILTIN_ID

    /**
     * 单条绑定 `host[:guest]` 是否安全。[privateRoots] 为 App 私有根
     * （dataDir 等，引擎启动时传入真实路径做 canonical 比对）；
     * [canonicalize] 把源路径解析为真实路径（解符号链接），还原时无文件
     * 系统语境传恒等函数做词法校验，引擎传 File.canonicalPath。
     */
    fun isSafeBinding(
        binding: String,
        privateRoots: List<String> = emptyList(),
        canonicalize: (String) -> String = { it }
    ): Boolean {
        val trimmed = binding.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return false
        val hostRaw = trimmed.substringBefore(':')
        val guestRaw = trimmed.substringAfter(':', "")
        if (!isSafeHostSource(hostRaw, privateRoots, canonicalize)) return false
        // 无目标时 proot 以源路径为目标，源已过白名单即可。
        if (guestRaw.isEmpty()) return true
        return isSafeGuestPath(guestRaw)
    }

    private fun isSafeHostSource(
        hostRaw: String,
        privateRoots: List<String>,
        canonicalize: (String) -> String
    ): Boolean {
        if (!hostRaw.startsWith("/")) return false
        if (hostRaw.split('/').any { it == ".." }) return false
        val host = normalizePath(canonicalize(hostRaw))
        if (host == "/" || host == "/data" || host.startsWith("/data/") ||
            host.startsWith("/data_mirror/") || host == "/data_mirror"
        ) return false
        if (host.split('/').any { it == "credentials-private" }) return false
        for (root in privateRoots) {
            val normalizedRoot = normalizePath(canonicalize(root))
            if (normalizedRoot.isEmpty() || normalizedRoot == "/") continue
            // 源是私有根或其子目录、或私有根的祖先（绑父目录同样暴露私有目录）都拒绝。
            if (host == normalizedRoot || host.startsWith("$normalizedRoot/") ||
                normalizedRoot.startsWith("$host/")
            ) return false
        }
        return ALLOWED_SOURCE_PREFIXES.any { prefix ->
            host == prefix.trimEnd('/') || host.startsWith(prefix.trimEnd('/') + "/")
        }
    }

    private fun isSafeGuestPath(guestRaw: String): Boolean {
        if (!guestRaw.startsWith("/")) return false
        if (guestRaw.split('/').any { it == ".." }) return false
        val guest = normalizePath(guestRaw)
        if (guest == "/" || guest == "/root") return false
        return FORBIDDEN_GUEST_PREFIXES.none { guest == it || guest.startsWith("$it/") }
    }

    private fun normalizePath(path: String): String {
        var result = path.trim()
        while (result.contains("//")) result = result.replace("//", "/")
        if (result.length > 1) result = result.trimEnd('/')
        return result
    }

    fun sanitizeBindings(
        bindings: List<String>,
        privateRoots: List<String> = emptyList(),
        canonicalize: (String) -> String = { it }
    ): List<String> = bindings.filter { isSafeBinding(it, privateRoots, canonicalize) }

    /**
     * proot 额外参数白名单过滤。只放行已知安全参数：
     * 无参的 `--link2symlink` / `--kill-on-exit` / `-0` / `--root-id` / `--no-seccomp`，
     * 带值的 `-k`（内核版本）、`-w`/`--cwd`（容器内工作目录）、
     * `-i`/`--change-id`（uid:gid）、`-b`/`--bind`（绑定再过 [isSafeBinding]）。
     * 其余（`-r`/`-R`/`-S` 换根、 `-q` 指定宿主 qemu、未知参数）一律丢弃；
     * 未知参数后跟的非 `-` 开头值一并丢弃，避免残值被 proot 当成客户机命令；
     * `--` 及其后全部丢弃（其后内容会取代 shell 成为命令）。
     */
    fun sanitizeExtraArgs(
        args: List<String>,
        privateRoots: List<String> = emptyList(),
        canonicalize: (String) -> String = { it }
    ): List<String> {
        val result = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg == "--" -> return result
                arg in NO_ARG_FLAGS -> {
                    result += arg
                    i++
                }
                arg in KERNEL_FLAGS || arg in CWD_FLAGS || arg in CHANGE_ID_FLAGS || arg in BIND_FLAGS -> {
                    val value = args.getOrNull(i + 1)
                    if (value != null && isSafeArgValue(arg, value, privateRoots, canonicalize)) {
                        result += arg
                        result += value
                    }
                    i += if (value == null) 1 else 2
                }
                arg.startsWith("--kernel-release=") || arg.startsWith("--cwd=") ||
                    arg.startsWith("--change-id=") || arg.startsWith("--bind=") -> {
                    val flag = arg.substringBefore('=')
                    val value = arg.substringAfter('=')
                    if (isSafeArgValue(flag, value, privateRoots, canonicalize)) result += arg
                    i++
                }
                else -> {
                    // 未知参数：连同其可能的值一起丢弃，残值不得成为位置参数（客户机命令）。
                    val next = args.getOrNull(i + 1)
                    i += if (next != null && !next.startsWith("-")) 2 else 1
                }
            }
        }
        return result
    }

    private val NO_ARG_FLAGS = setOf("--link2symlink", "--kill-on-exit", "-0", "--root-id", "--no-seccomp")
    private val KERNEL_FLAGS = setOf("-k", "--kernel-release")
    private val CWD_FLAGS = setOf("-w", "--cwd")
    private val CHANGE_ID_FLAGS = setOf("-i", "--change-id")
    private val BIND_FLAGS = setOf("-b", "--bind")

    private fun isSafeArgValue(
        flag: String,
        value: String,
        privateRoots: List<String>,
        canonicalize: (String) -> String
    ): Boolean = when (flag) {
        in KERNEL_FLAGS -> value.matches(Regex("^[A-Za-z0-9._+-]{1,64}$"))
        in CWD_FLAGS -> isSafeGuestPath(value) || normalizePath(value) == "/root"
        in CHANGE_ID_FLAGS -> value.matches(Regex("^\\d{1,10}(:\\d{1,10})?$"))
        in BIND_FLAGS -> isSafeBinding(value, privateRoots, canonicalize)
        else -> false
    }

    /** 过滤会劫持宿主进程的 env（LD_、PROOT_ 前缀及 PATH/HOME 等）与非法键名/控制字符。 */
    fun sanitizeEnv(env: Map<String, String>): Map<String, String> =
        env.filterKeys { key -> !isForbiddenEnvKey(key) }
            .filterValues { value -> value.none { it == '\u0000' } }

    /**
     * 还原不可信 profile 的整体净化；返回 null 表示整条丢弃
     * （id 非法/冒充内置、模式与来源不一致、本地镜像 uri 指向私有文件）。
     * 绑定/参数/env 逐项过滤保留可用部分，不因一条恶意绑定丢弃整个容器配置。
     */
    fun sanitizeRestoredProfile(profile: ContainerProfile): ContainerProfile? {
        if (!isSafeProfileId(profile.id)) return null
        if (profile.isBuiltin) return null
        val source = profile.rootfsSource
        val mode = when (source) {
            is RootfsSource.RemoteSsh -> ExecutionMode.REMOTE_SSH
            else -> {
                if (profile.mode == ExecutionMode.REMOTE_SSH) return null
                ExecutionMode.LOCAL_PROOT
            }
        }
        when (source) {
            is RootfsSource.Asset -> {
                // assets 路径只允许简单文件名，防 ../ 穿越读其它资产。
                if (!source.path.matches(Regex("^[A-Za-z0-9._+-]{1,128}$")) ||
                    source.path.contains("..")
                ) return null
            }
            is RootfsSource.LocalFile -> {
                if (!isSafeRestoredImageUri(source.uri)) return null
            }
            is RootfsSource.RemoteSsh -> {
                if (source.connectionId.isBlank() || source.connectionId.length > 128 ||
                    source.remoteWorkspacePath.any { it.isISOControl() }
                ) return null
            }
        }
        return profile.copy(
            name = profile.name.take(128),
            shellPath = profile.shellPath?.takeIf { SHELL_PATH_REGEX.matches(it) },
            extraBindings = sanitizeBindings(profile.extraBindings),
            extraArgs = sanitizeExtraArgs(profile.extraArgs),
            env = sanitizeEnv(profile.env),
            isBuiltin = false,
            mode = mode
        )
    }

    /**
     * 还原的本地镜像 uri：只放行 content://（授权不随备份转移，打开失败
     * 由安装流程报错）与本应用私有镜像副本目录下的 file://；
     * `file:///data/.../credentials-private/...` 等任意宿主文件拒绝，
     * 否则安装流程会把私有文件当 rootfs 读入容器。
     */
    private fun isSafeRestoredImageUri(uri: String): Boolean {
        if (uri.any { it.isISOControl() || it.isWhitespace() }) return false
        if (uri.startsWith("content://")) return true
        if (!uri.startsWith("file://")) return false
        val path = uri.removePrefix("file://")
        if (path.split('/').any { it == ".." || it == "credentials-private" }) return false
        return path.contains("/rootfs_images/")
    }
}
