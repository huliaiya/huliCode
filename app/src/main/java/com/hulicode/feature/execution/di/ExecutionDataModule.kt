package com.hulicode.feature.execution.di

import com.hulicode.feature.execution.data.ContainerSettingsRepository
import com.hulicode.feature.execution.data.ExecutionModeRepository
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.execution.domain.ExecutionModeStore
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** 把 execution 的 DataStore 仓储按 domain 契约暴露；消费方只依赖接口。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ExecutionDataModule {

    @Binds
    @Singleton
    abstract fun bindExecutionModeStore(
        executionModeRepository: ExecutionModeRepository
    ): ExecutionModeStore

    @Binds
    @Singleton
    abstract fun bindContainerSettings(
        containerSettingsRepository: ContainerSettingsRepository
    ): ContainerSettings
}
