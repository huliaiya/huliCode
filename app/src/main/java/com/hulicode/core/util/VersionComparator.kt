package com.hulicode.core.util

private val VERSION_TAG_REGEX = Regex(
    """^v?(\d+(?:\.\d+)*(?:-[0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?)(?:\+[0-9A-Za-z.-]+)?$""",
    RegexOption.IGNORE_CASE
)

/**
 * GitHub tag 形如 v1.7.0 / 1.7.0 / v1.7.0-rc.1，提取出纯版本号。
 * 非版本 tag（如 nightly、release-foo）返回 null，避免更新检查把它们误当新版本。
 */
internal fun parseVersionTag(tag: String): String? {
    val seg = tag.trim().substringBefore(' ')
    val match = VERSION_TAG_REGEX.matchEntire(seg) ?: return null
    return match.groupValues[1]
}

/** 版本号是否带预发布后缀（-rc.112 / -beta / -dev.2 等）；正式版无后缀。 */
internal fun hasPrereleaseSuffix(version: String): Boolean =
    splitVersion(version).second.isNotEmpty()

/**
 * 语义化版本号比较器（SemVer 兼容）：
 * 返回 >0 表示 v1 > v2，<0 表示 v1 < v2，0 表示相等。
 * 规则：
 * 1. 优先比较主.次.修（如 1.7.0 > 1.6.9），容忍 v 前缀与构建哈希（+g04bc2fa）
 * 2. 主次修相同时，正式版 > 预发布版（1.7.0 > 1.7.0-rc.999），
 *    预发布序号再大也不能越过同号正式版
 * 3. 均为预发布版时逐段比较：数字段按数值（rc.112 > rc.99），
 *    标识段按字典序（alpha < beta < dev < rc），rc112 与 rc.112 视为等价
 */
internal fun compareVersions(v1: String, v2: String): Int {
    val (base1, pre1) = splitVersion(v1)
    val (base2, pre2) = splitVersion(v2)

    // 数字段按任意精度比较：超大段（如 99999999999999999999）用 toIntOrNull
    // 会被丢弃，导致后续段整体错位误判。非数字段按 0 处理但保留位置。
    val parts1 = base1.split('.')
    val parts2 = base2.split('.')

    val maxLen = maxOf(parts1.size, parts2.size)
    for (i in 0 until maxLen) {
        val diff = compareNumericSegment(parts1.getOrElse(i) { "0" }, parts2.getOrElse(i) { "0" })
        if (diff != 0) return diff
    }

    if (pre1.isEmpty() && pre2.isNotEmpty()) return 1
    if (pre1.isNotEmpty() && pre2.isEmpty()) return -1
    if (pre1.isEmpty() && pre2.isEmpty()) return 0

    return comparePreRelease(pre1, pre2)
}

/** 预发布段拆成标识/数字交替的段序列：「rc.112」与「rc112」都拆成 [rc, 112]。 */
private fun preReleaseSegments(pre: String): List<String> =
    Regex("""[A-Za-z]+|\d+""").findAll(pre).map { it.value }.toList()

private fun comparePreRelease(a: String, b: String): Int {
    val segA = preReleaseSegments(a)
    val segB = preReleaseSegments(b)
    for (i in 0 until maxOf(segA.size, segB.size)) {
        val x = segA.getOrElse(i) { "" }
        val y = segB.getOrElse(i) { "" }
        if (x == y) continue
        val xNumeric = x.isNotEmpty() && x.all { it.isDigit() }
        val yNumeric = y.isNotEmpty() && y.all { it.isDigit() }
        val diff = when {
            xNumeric && yNumeric -> compareNumericSegment(x, y)
            // SemVer：数字段小于标识段；缺段（更短的预发布链）小于更长者
            x.isEmpty() -> -1
            y.isEmpty() -> 1
            xNumeric -> -1
            yNumeric -> 1
            else -> x.compareTo(y, ignoreCase = true)
        }
        if (diff != 0) return diff
    }
    return 0
}

/**
 * 任意精度数字段比较：去前导零后先比长度、再字典序，避免超大段溢出或被丢弃错位。
 * 非纯数字段按 0 处理。
 */
private fun compareNumericSegment(a: String, b: String): Int {
    fun normalize(s: String): String =
        if (s.isNotEmpty() && s.all { it.isDigit() }) s.trimStart('0').ifEmpty { "0" } else "0"
    val na = normalize(a)
    val nb = normalize(b)
    if (na.length != nb.length) return na.length.compareTo(nb.length)
    return na.compareTo(nb)
}

internal fun splitVersion(v: String): Pair<String, String> {
    val clean = v.trim().removePrefix("v").removePrefix("V").substringBefore('+')
    val base = clean.substringBefore('-')
    val pre = if (clean.contains('-')) clean.substringAfter('-') else ""
    return base to pre
}
