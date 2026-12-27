package com.hulicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hulicode.core.datastore.preferencesCorruptionHandler
import com.hulicode.feature.agent.domain.preferences.LoopDetectionMode
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopDefaults
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopPreferences
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt
import javax.inject.Inject
import javax.inject.Singleton

private val Context.reasoningLoopDataStore by preferencesDataStore(
    name = "reasoning_loop_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 防循环设置的 DataStore 仓储：单轮思考时长 / token 双上限、工具重复阈值与重复惩罚。
 *
 * 数值在仓储层统一归一化与夹紧：时长 0 表示按档位默认，非 0 夹在 10..1800 秒；
 * token 0 表示按模型默认，非 0 夹在 256..65536；工具重复阈值夹在 2..10。
 * 重复惩罚以百分之一为精度存储，null 用 [PENALTY_DISABLED] 哨兵表示不发送。
 */
@Singleton
class ReasoningLoopSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) : ReasoningLoopPreferences {
    private companion object {
        val DETECTION_ENABLED_KEY = booleanPreferencesKey("detection_enabled")
        val DETECTION_MODE_KEY = stringPreferencesKey("detection_mode")
        val JUDGE_PROVIDER_ID_KEY = stringPreferencesKey("judge_provider_id")
        val JUDGE_MODEL_KEY = stringPreferencesKey("judge_model")
        val MAX_DURATION_SEC_KEY = intPreferencesKey("max_reasoning_duration_sec")
        val MAX_TOKENS_KEY = intPreferencesKey("max_reasoning_tokens")
        val TOOL_LOOP_REPEAT_LIMIT_KEY = intPreferencesKey("tool_loop_repeat_limit")
        val FREQUENCY_PENALTY_KEY = intPreferencesKey("frequency_penalty_hundredths")
        val PRESENCE_PENALTY_KEY = intPreferencesKey("presence_penalty_hundredths")

        const val PENALTY_DISABLED = Int.MIN_VALUE
        const val DEFAULT_FREQUENCY_PENALTY_HUNDREDTHS = 30
        const val DEFAULT_PRESENCE_PENALTY_HUNDREDTHS = 20
    }

    val detectionEnabledFlow: Flow<Boolean> = context.reasoningLoopDataStore.data.map {
        it[DETECTION_ENABLED_KEY] ?: false
    }

    val detectionModeFlow: Flow<LoopDetectionMode> = context.reasoningLoopDataStore.data.map {
        LoopDetectionMode.fromStorage(it[DETECTION_MODE_KEY])
    }

    val judgeProviderIdFlow: Flow<String> = context.reasoningLoopDataStore.data.map {
        it[JUDGE_PROVIDER_ID_KEY].orEmpty()
    }

    val judgeModelFlow: Flow<String> = context.reasoningLoopDataStore.data.map {
        it[JUDGE_MODEL_KEY].orEmpty()
    }

    val maxReasoningDurationSecFlow: Flow<Int> = context.reasoningLoopDataStore.data.map {
        normalizeDurationSec(it[MAX_DURATION_SEC_KEY] ?: 0)
    }

    val maxReasoningTokensFlow: Flow<Int> = context.reasoningLoopDataStore.data.map {
        normalizeTokens(it[MAX_TOKENS_KEY] ?: 0)
    }

    val toolLoopRepeatLimitFlow: Flow<Int> = context.reasoningLoopDataStore.data.map {
        normalizeToolRepeatLimit(
            it[TOOL_LOOP_REPEAT_LIMIT_KEY] ?: ReasoningLoopDefaults.DEFAULT_TOOL_LOOP_REPEAT_LIMIT
        )
    }

    override suspend fun reasoningLoopSettings(): ReasoningLoopSettings {
        val prefs = context.reasoningLoopDataStore.data.first()
        return ReasoningLoopSettings(
            detectionEnabled = prefs[DETECTION_ENABLED_KEY] ?: false,
            detectionMode = LoopDetectionMode.fromStorage(prefs[DETECTION_MODE_KEY]),
            judgeProviderId = prefs[JUDGE_PROVIDER_ID_KEY].orEmpty(),
            judgeModel = prefs[JUDGE_MODEL_KEY].orEmpty(),
            maxReasoningDurationSec = normalizeDurationSec(prefs[MAX_DURATION_SEC_KEY] ?: 0),
            maxReasoningTokens = normalizeTokens(prefs[MAX_TOKENS_KEY] ?: 0),
            toolLoopRepeatLimit = normalizeToolRepeatLimit(
                prefs[TOOL_LOOP_REPEAT_LIMIT_KEY] ?: ReasoningLoopDefaults.DEFAULT_TOOL_LOOP_REPEAT_LIMIT
            ),
            frequencyPenalty = decodePenalty(
                prefs[FREQUENCY_PENALTY_KEY] ?: DEFAULT_FREQUENCY_PENALTY_HUNDREDTHS
            ),
            presencePenalty = decodePenalty(
                prefs[PRESENCE_PENALTY_KEY] ?: DEFAULT_PRESENCE_PENALTY_HUNDREDTHS
            )
        )
    }

    suspend fun setDetectionEnabled(enabled: Boolean) {
        context.reasoningLoopDataStore.edit { it[DETECTION_ENABLED_KEY] = enabled }
    }

    suspend fun setDetectionMode(mode: LoopDetectionMode) {
        context.reasoningLoopDataStore.edit { it[DETECTION_MODE_KEY] = mode.name }
    }

    suspend fun setJudgeModel(providerId: String, model: String) {
        context.reasoningLoopDataStore.edit {
            it[JUDGE_PROVIDER_ID_KEY] = providerId.trim()
            it[JUDGE_MODEL_KEY] = model.trim()
        }
    }

    suspend fun clearJudgeModel() = setJudgeModel("", "")

    suspend fun setMaxReasoningDurationSec(sec: Int) {
        val normalized = normalizeDurationSec(sec)
        context.reasoningLoopDataStore.edit { it[MAX_DURATION_SEC_KEY] = normalized }
    }

    suspend fun setMaxReasoningTokens(tokens: Int) {
        val normalized = normalizeTokens(tokens)
        context.reasoningLoopDataStore.edit { it[MAX_TOKENS_KEY] = normalized }
    }

    suspend fun setToolLoopRepeatLimit(limit: Int) {
        val normalized = normalizeToolRepeatLimit(limit)
        context.reasoningLoopDataStore.edit { it[TOOL_LOOP_REPEAT_LIMIT_KEY] = normalized }
    }

    suspend fun setFrequencyPenalty(penalty: Float?) {
        context.reasoningLoopDataStore.edit { it[FREQUENCY_PENALTY_KEY] = encodePenalty(penalty) }
    }

    suspend fun setPresencePenalty(penalty: Float?) {
        context.reasoningLoopDataStore.edit { it[PRESENCE_PENALTY_KEY] = encodePenalty(penalty) }
    }

    private fun normalizeDurationSec(value: Int): Int =
        if (value <= 0) 0
        else value.coerceIn(
            ReasoningLoopDefaults.MIN_CUSTOM_DURATION_SEC,
            ReasoningLoopDefaults.ABSOLUTE_MAX_DURATION_SEC
        )

    private fun normalizeTokens(value: Int): Int =
        if (value <= 0) 0
        else value.coerceIn(
            ReasoningLoopDefaults.MIN_REASONING_TOKENS,
            ReasoningLoopDefaults.ABSOLUTE_MAX_REASONING_TOKENS
        )

    private fun normalizeToolRepeatLimit(value: Int): Int = value.coerceIn(
        ReasoningLoopDefaults.MIN_TOOL_LOOP_REPEAT_LIMIT,
        ReasoningLoopDefaults.MAX_TOOL_LOOP_REPEAT_LIMIT
    )

    private fun encodePenalty(penalty: Float?): Int =
        // NaN/Infinity 不是合法惩罚值：按未设置处理，roundToInt 对 NaN 会抛异常。
        penalty?.takeIf { it.isFinite() }
            ?.let { (it * 100f).roundToInt().coerceIn(-200, 200) } ?: PENALTY_DISABLED

    private fun decodePenalty(raw: Int): Float? =
        if (raw == PENALTY_DISABLED) null else raw / 100f
}
