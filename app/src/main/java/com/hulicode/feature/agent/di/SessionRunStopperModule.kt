package com.hulicode.feature.agent.di

import com.hulicode.feature.agent.domain.session.SessionRunStopper
import com.hulicode.feature.agent.presentation.run.SessionRunStopperAdapter
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** 绑定删除会话前的停运行端口（实现在 presentation/run）。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SessionRunStopperModule {

    @Binds
    abstract fun bindSessionRunStopper(impl: SessionRunStopperAdapter): SessionRunStopper
}
