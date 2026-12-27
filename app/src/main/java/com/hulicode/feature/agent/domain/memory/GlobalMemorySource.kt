package com.hulicode.feature.agent.domain.memory

import com.hulicode.feature.execution.domain.ContainerInstaller
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 全局记忆数据源：`~/.hulicode/memory/ *.md`。
 * 不在构造/读取时 mkdirs：目录缺失时列表为空，首次保存才在
 * hulicodeDir 存在的前提下逐级创建（见 MemorySource.ensureRoot）。
 */
@Singleton
class GlobalMemorySource @Inject constructor(
    private val containerInstaller: ContainerInstaller
) : MemorySource {

    override val store: MemoryStore
        get() = MemoryStore(
            root = File(containerInstaller.hulicodeDir, "memory"),
            trustedBase = containerInstaller.hulicodeDir,
            scope = MemoryScope.GLOBAL
        )
}
