package com.hulicode.feature.onboarding.domain

import com.hulicode.feature.onboarding.data.OnboardingStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// 新手引导协调器：连接 UI 状态机 OnboardingStateHolder 与持久化。
// 持久化按调用顺序链式执行，快速连点/跳过与推进竞态时落盘顺序有保证。
class OnboardingCoordinator(
    private val stateHolder: OnboardingStateHolder,
    private val onPersist: suspend (OnboardingStatus) -> Unit,
    private val scope: CoroutineScope,
    private val onPersistStep: (suspend (OnboardingStatus, OnboardingStep) -> Unit)? = null
) {
    private var persistJob: Job? = null

    private fun persist(status: OnboardingStatus, step: OnboardingStep) {
        val previous = persistJob
        persistJob = scope.launch {
            previous?.join()
            if (onPersistStep != null) onPersistStep.invoke(status, step) else onPersist(status)
        }
    }

    // 启动引导判定：仅当未完成/进行中时激活，回到持久化的步骤。
    fun initialize(status: OnboardingStatus, step: OnboardingStep = OnboardingStep.OPEN_SIDEBAR) {
        if (status == OnboardingStatus.IN_PROGRESS) {
            stateHolder.start(step)
        }
    }

    // 推进到下一步（或完成）。
    fun nextStep() {
        stateHolder.nextStep()
        val current = stateHolder.state.value
        persist(current.status, current.step)
    }

    // 回退或跳转到指定步骤（如关闭弹窗时回退到触发按钮）。
    fun goToStep(targetStep: OnboardingStep) {
        stateHolder.goToStep(targetStep)
        val current = stateHolder.state.value
        persist(current.status, current.step)
    }

    // 用户主动跳过引导。
    fun skip() {
        stateHolder.skip()
        persist(OnboardingStatus.SKIPPED, stateHolder.state.value.step)
    }

    // 用户完成引导。
    fun complete() {
        stateHolder.completeNow()
        persist(OnboardingStatus.COMPLETED, stateHolder.state.value.step)
    }

    // 重置并重新启动引导（设置页触发）。
    fun resetAndStart() {
        stateHolder.start()
        persist(OnboardingStatus.IN_PROGRESS, OnboardingStep.OPEN_SIDEBAR)
    }
}
