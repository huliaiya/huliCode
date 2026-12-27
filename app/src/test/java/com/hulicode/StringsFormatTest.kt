package com.hulicode

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 双语 strings 全仓扫描：格式化字符串里的裸 `%`（未转义为 `%%` 且不是
 * 合法格式说明符）会在 getString 格式化时抛 UnknownFormatConversionException
 * 必崩（如英文 goal 预算 "over 90% used"）。lint 不一定拦，单测兜底。
 */
class StringsFormatTest {

    private val validSpecifier = Regex(
        """%(\d+\$)?[-#+ 0,(<]*\d*(?:\.\d+)?(?:[bBhHsScCdoxXeEfgGaAtT%n]|t[a-zA-Z])"""
    )

    @Test
    fun allStrings_percentEscapedOrValidSpecifier() {
        val resDir = listOf(File("src/main/res"), File("app/src/main/res"))
            .firstOrNull { it.isDirectory }
        assertTrue("找不到 res 目录", resDir != null)
        val problems = mutableListOf<String>()
        resDir!!.listFiles { f -> f.isDirectory && f.name.startsWith("values") }
            ?.forEach { valuesDir ->
                valuesDir.listFiles { f -> f.name.endsWith(".xml") }?.forEach { xml ->
                    val text = xml.readText(Charsets.UTF_8)
                    val stringRegex = Regex(
                        """<string name="([^"]+)"([^>]*)>(.*?)</string>""",
                        RegexOption.DOT_MATCHES_ALL
                    )
                    for (match in stringRegex.findAll(text)) {
                        val (name, attrs, body) = match.destructured
                        if ("formatted=\"false\"" in attrs) continue
                        var i = 0
                        while (i < body.length) {
                            if (body[i] == '%') {
                                val spec = validSpecifier.find(body, i)?.takeIf { it.range.first == i }
                                if (spec != null) {
                                    i = spec.range.last + 1
                                    continue
                                }
                                problems += "${xml.path} $name: 裸 % 于 \"${body.substring(maxOf(0, i - 10), minOf(body.length, i + 10))}\""
                            }
                            i++
                        }
                    }
                }
            }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }
}
