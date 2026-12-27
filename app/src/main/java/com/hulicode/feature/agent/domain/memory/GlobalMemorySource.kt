package com.hulicode.feature.agent.domain.memory

import com.hulicode.feature.execution.domain.ContainerInstaller
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GlobalMemorySource @Inject constructor(
    private val containerInstaller: ContainerInstaller
) : MemorySource {

    private val memoryRoot: File by lazy {
        File(containerInstaller.hulicodeDir, "memory").also { it.mkdirs() }
    }

    override fun listMemories(): List<Memory> =
        MemorySource.listFrom(memoryRoot, MemoryScope.GLOBAL)

    override fun loadContent(name: String): String? =
        listMemories().firstOrNull { MemorySource.matchesName(it.name, name) }?.content

    override fun saveMemory(name: String, description: String, content: String): Boolean =
        MemorySource.saveTo(memoryRoot, MemoryScope.GLOBAL, name, description, content)

    override fun deleteMemory(name: String): Boolean =
        MemorySource.deleteFrom(memoryRoot, MemoryScope.GLOBAL, name)
}
