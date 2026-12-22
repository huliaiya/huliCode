package com.hulicode.feature.agent.domain.permission

/**
 * 面向展示层的危险命令识别：只负责「哪些文本片段应该标红」，不参与授权判定。
 *
 * 复用 [ShellCommandParser] 的分段与包装器展开，避免 `grep "rm -rf"`、`echo rm -rf` 这类
 * 参数/输出文本被误判；同时按行返回字符区间，供 Markdown 代码块与工具命令面板着色。
 */
object DangerousCommandDetector {

    private val COMMAND_KEYS = setOf("command", "cmd", "input", "script", "shell", "run", "执行")

    private val DESTRUCTIVE_PROGRAMS = setOf(
        "dd", "shred", "truncate", "wipefs", "fdisk", "sfdisk", "parted", "mkswap", "blkdiscard"
    )

    private val PRIVILEGE_PROGRAMS = setOf("sudo", "su", "doas")

    fun containsDangerousCommand(command: String): Boolean {
        if (command.isBlank()) return false
        val analysis = ShellCommandParser.analyze(command)
        if (analysis.segments.any { segment -> isPrivilegeInvocation(segment) }) return true
        val deepSegments = ShellCommandParser.expandDeepSegments(analysis.segments)
        return deepSegments.any(::isDangerousSegment)
    }

    /** 按行识别危险命令，返回需要标红的字符区间（end 不含）。 */
    fun dangerousRanges(text: String): List<IntRange> {
        if (text.isBlank()) return emptyList()
        val ranges = mutableListOf<IntRange>()
        var start = 0
        while (start <= text.length) {
            val lineEnd = text.indexOf('\n', start).let { if (it < 0) text.length else it }
            if (lineEnd > start) {
                val line = text.substring(start, lineEnd)
                val command = commandPart(line)
                if (command != null && containsDangerousCommand(command)) {
                    ranges += start until lineEnd
                }
            }
            if (lineEnd >= text.length) break
            start = lineEnd + 1
        }
        return ranges
    }

    private fun commandPart(rawLine: String): String? {
        var line = rawLine.trim()
        if (line.isEmpty()) return null
        line = line.trimStart('-', '*', '>', ' ', '\t')
        if (line.startsWith("\$ ") || line.startsWith("# ") || line.startsWith("> ")) {
            line = line.drop(2).trimStart()
        }
        val colon = line.indexOf(':')
        if (colon in 1..32) {
            val key = line.substring(0, colon).trim().lowercase()
            if (key in COMMAND_KEYS) line = line.substring(colon + 1).trimStart()
        }
        if (line.length > 2 && line.startsWith('`') && line.endsWith('`')) {
            line = line.substring(1, line.length - 1)
        }
        return line.ifBlank { null }
    }

    private fun isPrivilegeInvocation(tokens: List<String>): Boolean {
        val program = effectiveProgram(tokens)
        return program in PRIVILEGE_PROGRAMS
    }

    private fun isDangerousSegment(tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return false
        val programIndex = tokens.indexOfFirst { !(it.contains('=') && !it.startsWith("-")) }
        if (programIndex < 0) return false
        val program = tokens[programIndex].substringAfterLast('/')
        val args = tokens.drop(programIndex + 1)
        return when {
            program == "rm" -> args.any(::isRecursiveRmFlag)
            program == "chmod" -> args.any(::isWorldWritableMode)
            program == "git" -> isDangerousGit(args)
            program == "find" -> args.any { it == "-delete" }
            program in DESTRUCTIVE_PROGRAMS -> true
            program.startsWith("mkfs") -> true
            else -> false
        }
    }

    private fun effectiveProgram(tokens: List<String>): String? {
        val program = tokens.firstOrNull { token -> !(token.contains('=') && !token.startsWith("-")) }
            ?: return null
        return program.substringAfterLast('/')
    }

    private fun isRecursiveRmFlag(arg: String): Boolean {
        if (arg == "--recursive") return true
        if (!arg.startsWith("-") || arg.startsWith("--")) return false
        return arg.any { it == 'r' || it == 'R' }
    }

    private fun isWorldWritableMode(arg: String): Boolean =
        arg == "777" || arg == "0777" || arg == "7777" || arg == "07777"

    private fun isDangerousGit(args: List<String>): Boolean {
        val subcommand = args.firstOrNull { !it.startsWith("-") }?.lowercase() ?: return false
        return when (subcommand) {
            "reset" -> args.any { it == "--hard" }
            "push" -> args.any { it == "-f" || it == "--force" || it.startsWith("--force-with-lease") }
            else -> false
        }
    }
}
