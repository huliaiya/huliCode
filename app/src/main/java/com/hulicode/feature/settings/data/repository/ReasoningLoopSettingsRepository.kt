package com.hulicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.Preferences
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
 * 出厂默认不发送；旧版落盘的默认组合（30/20）由 [migrateLegacyPenaltyDefaultOnce] 一次性关闭。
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

        /** 旧出厂默认组合（百分之一精度）：仅供一次性迁移识别，不再作为缺省值下发。 */
        const val LEGACY_DEFAULT_FREQUENCY_PENALTY_HUNDREDTHS = 30
        const val LEGACY_DEFAULT_PRESENCE_PENALTY_HUNDREDTHS = 20

        /**
         * 旧默认 penalty 一次性迁移完成标记。迁移后用户再手动把两值设回 30/20 也不会被清，
         * 以此区分「迁移前落盘的默认组合」与「迁移后用户显式设置的值」。
         */
        val PENALTY_DEFAULT_MIGRATION_DONE_KEY =
            booleanPreferencesKey("penalty_default_migration_v1_done")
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
        val prefs = migrateLegacyPenaltyDefaultOnce()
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
            // 缺省（从未落盘）即不发送；只有用户显式设置过的值才下发。
            frequencyPenalty = decodePenalty(prefs[FREQUENCY_PENALTY_KEY] ?: PENALTY_DISABLED),
            presencePenalty = decodePenalty(prefs[PRESENCE_PENALTY_KEY] ?: PENALTY_DISABLED)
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
        context.reasoningLoopDataStore.edit {
            it[FREQUENCY_PENALTY_KEY] = encodePenalty(penalty)
            // 用户已显式改过 penalty：标记迁移完成，此后手动设回 30/20 不被迁移清除。
            it[PENALTY_DEFAULT_MIGRATION_DONE_KEY] = true
        }
    }

    suspend fun setPresencePenalty(penalty: Float?) {
        context.reasoningLoopDataStore.edit {
            it[PRESENCE_PENALTY_KEY] = encodePenalty(penalty)
            it[PENALTY_DEFAULT_MIGRATION_DONE_KEY] = true
        }
    }

    /**
     * 一次性迁移：旧版出厂默认 frequency/presence penalty=0.3/0.2，新版默认不发送。
     *
     * 区分办法与局限：旧版只落盘两个百分之一整数、没有「用户手动改过」标记，
     * 因此「两键同时存在且恰为 30/20」无法区分是落盘的默认组合还是用户手动恰好设成
     * 同一组合——该组合按默认组合迁移为不发送（用户若确需 0.3/0.2，迁移后在设置里
     * 重新填一次即可，迁移标记会保证不再被清）。任一值不是 30/20、或只落盘了一个键，
     * 都视为用户改过，原样保留。无落盘值（新装/从未打开过该设置）直接按新默认不发送。
     *
     * 迁移在首次读取设置时于 DataStore edit 内原子完成并落标记，后续读取只走普通读，
     * 不再写盘；edit 内复查标记，避免并发首读互相覆盖。
     */
    private suspend fun migrateLegacyPenaltyDefaultOnce(): Preferences {
        val current = context.reasoningLoopDataStore.data.first()
        if (current[PENALTY_DEFAULT_MIGRATION_DONE_KEY] == true) return current
        return context.reasoningLoopDataStore.edit { prefs ->
            if (prefs[PENALTY_DEFAULT_MIGRATION_DONE_KEY] != true) {
                if (prefs[FREQUENCY_PENALTY_KEY] == LEGACY_DEFAULT_FREQUENCY_PENALTY_HUNDREDTHS &&
                    prefs[PRESENCE_PENALTY_KEY] == LEGACY_DEFAULT_PRESENCE_PENALTY_HUNDREDTHS
                ) {
                    prefs[FREQUENCY_PENALTY_KEY] = PENALTY_DISABLED
                    prefs[PRESENCE_PENALTY_KEY] = PENALTY_DISABLED
                }
                prefs[PENALTY_DEFAULT_MIGRATION_DONE_KEY] = true
            }
        }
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
