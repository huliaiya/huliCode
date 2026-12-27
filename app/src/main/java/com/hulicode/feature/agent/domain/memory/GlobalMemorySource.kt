package com.hulicode.feature.agent.domain.memory

import com.hulicode.core.security.HostPrivateDir
import com.hulicode.feature.execution.domain.ContainerInstaller
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 全局记忆数据源：宿主私有目录 host-private/memory 下的 Markdown 文件。
 * 不再放容器绑定目录：容器内任意进程此前可读改全部全局记忆。
 * 旧绑定目录的 memory 目录（含私有项目库）首次访问整体迁入并删除旧副本。
 */
@Singleton
class GlobalMemorySource @Inject constructor(
    private val containerInstaller: ContainerInstaller
) : MemorySource {

    override val store: MemoryStore
        get() {
            val root = HostPrivateDir.migrateDir(containerInstaller.hulicodeDir, "memory")
            val base = HostPrivateDir.fromBoundDir(containerInstaller.hulicodeDir)
                .apply { mkdirs() }
            return MemoryStore(root = root, trustedBase = base, scope = MemoryScope.GLOBAL)
        }
}
