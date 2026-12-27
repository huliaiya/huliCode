package com.hulicode.feature.agent.domain.memory

import java.io.File

/**
 * 解析后的单个 Memory 模型。
 *
 * @param name 记忆名称（frontmatter 为准，缺省用文件名；已做控制字符归一化）
 * @param description 记忆描述（完整原文，不截断；注入提示词时才做单行截断）
 * @param scope 记忆的作用域（GLOBAL 或 PROJECT）
 * @param file 记忆对应的本地文件
 * @param content 记忆正文（剥离 Frontmatter 后；摘要模式下为空字符串）
 * @param extraFrontmatter frontmatter 中除 name/description 外的原始行，
 *   回写时原样保留，避免手写字段（tags/created 等）在编辑后丢失
 * @param revision 全文解析时为文件原始字节的 SHA-256 十六进制摘要，
 *   供编辑冲突检测；摘要模式/占位条目为空字符串
 * @param duplicateFileNames 同一作用域内同名（sanitize 后）的其它文件名，
 *   列表只展示首选文件，其余在此标出，删除/保存时一并处理避免旧版复活
 * @param issue 文件本身的问题（符号链接/超限/损坏等）；非 null 时正文不可信，
 *   AI 不得覆盖，管理页只能查看提示、删除或（frontmatter 损坏时）修复重写
 */
data class Memory(
    val name: String,
    val description: String,
    val scope: MemoryScope,
    val file: File? = null,
    val content: String,
    val extraFrontmatter: String = "",
    val revision: String = "",
    val duplicateFileNames: List<String> = emptyList(),
    val issue: MemoryIssue? = null
) {
    /** 正文未加载或不可读：编辑器不得拿空正文回写覆盖原文件。 */
    val isContentBlocked: Boolean
        get() = issue != null && issue != MemoryIssue.INVALID_FRONTMATTER
}

enum class MemoryScope {
    GLOBAL, PROJECT
}

/** 单个记忆文件的问题类型。 */
enum class MemoryIssue {
    /** 文件是符号链接：不跟随读取（防仓库/容器预埋链接读到作用域外文件）。 */
    SYMLINK,

    /** 文件超过解析大小上限：不读入内存。 */
    OVERSIZED,

    /** frontmatter 不是合法 YAML 或 name/description 不是标量。 */
    INVALID_FRONTMATTER,

    /** 文件不是合法 UTF-8：不做有损解码回写。 */
    INVALID_ENCODING,

    /** 文件不可读（权限/竞态消失等）。 */
    UNREADABLE
}

/** 整个记忆库目录的问题类型；存在时列表为空且禁止新增（不跟随链接、不复活已删目录）。 */
enum class MemoryStoreIssue {
    /** 库目录或其父级组件（.hulicode/memory/projects/<库>）是符号链接。 */
    ROOT_SYMLINK,

    /** 库目录路径被普通文件占用。 */
    ROOT_NOT_DIRECTORY,

    /** 依托的根目录不存在（工作区已删/App 配置目录缺失），新增不得 mkdirs 复活。 */
    BASE_MISSING
}
