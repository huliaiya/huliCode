package com.hulicode.feature.agent.domain.prompt

import java.security.MessageDigest

/** 只投影带专用标记的记录。USER 行保存正文指纹，移除用排除回放的 TOOL 行，指纹为空。 */
data class SkillEvent(val content: String, val contentHash: String?, val id: String = "") {
    companion object {
        const val MARKER = "__session_skill__"
    }
}

internal data class SkillInvocation(val name: String, val args: String) {
    companion object {
        fun parse(input: String): SkillInvocation? {
            val text = input.trim()
            if (!text.startsWith('/')) return null
            val name = text.drop(1).takeWhile { !it.isWhitespace() }
            if (name.isEmpty() || '/' in name) return null
            return SkillInvocation(name, text.substring(name.length + 1).trimStart())
        }
    }
}

internal class SkillPrompt(
    val base: String,
    val text: String = base,
    val versions: Map<String, String> = emptyMap(),
    val hasEvents: Boolean = false
)

internal object SessionSkills {
    fun hash(instructions: String): String = MessageDigest.getInstance("SHA-256")
        .digest(instructions.toByteArray(Charsets.UTF_8))
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    fun active(events: List<SkillEvent>): Map<String, SkillEvent> = buildMap {
        for (event in events) {
            val key = SkillInvocation.parse(event.content)?.name?.lowercase() ?: continue
            if (event.contentHash == null) remove(key) else put(key, event)
        }
    }

    enum class Activation { ENABLED, ALREADY_ENABLED, UPDATED }

    fun activation(events: List<SkillEvent>, name: String, hash: String): Activation {
        val previous = active(events)[name.lowercase()] ?: return Activation.ENABLED
        return if (previous.contentHash == hash) Activation.ALREADY_ENABLED else Activation.UPDATED
    }

    fun build(
        base: String,
        events: List<SkillEvent>,
        previous: SkillPrompt? = null,
        load: (String) -> String?
    ): SkillPrompt {
        if (events.isEmpty()) return SkillPrompt(base)
        val bodies = active(events).keys.mapNotNull { name ->
            load(name)?.takeIf { it.isNotBlank() }?.let { name to it }
        }.toMap()
        val versions = bodies.mapValues { hash(it.value) }
        if (previous != null && previous.base == base && previous.versions == versions) return previous
        if (bodies.isEmpty()) return SkillPrompt(base, hasEvents = true)
        val sections = bodies.map { (name, instructions) ->
            val escaped = name.replace("&", "&amp;").replace("\"", "&quot;")
                .replace("<", "&lt;").replace(">", "&gt;")
            "<skill name=\"$escaped\">\n$instructions\n</skill>"
        }
        // 参数仍属于 user，不能把用户输入替换进高权限的系统段。
        val text = buildString {
            if (base.isNotEmpty()) append(base).append("\n\n")
            append("Active session skills (already loaded). For each skill, \$ARGUMENTS refers to the text after its latest /name in the user messages.\n")
            append(sections.joinToString("\n\n"))
        }
        return SkillPrompt(base, text, versions, hasEvents = true)
    }
}
