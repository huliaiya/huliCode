package com.hulicode.feature.agent.presentation.run

import com.hulicode.feature.agent.domain.session.SessionRunStopper
import javax.inject.Inject
import javax.inject.Singleton

/** 把 [AgentRunManager] 的停运行能力按 domain 端口暴露给 SessionUseCase。 */
@Singleton
class SessionRunStopperAdapter @Inject constructor(
    private val agentRunManager: AgentRunManager
) : SessionRunStopper {
    override suspend fun stopSessionAndJoin(sessionId: String) =
        agentRunManager.cancelSessionAndJoin(sessionId)
}
