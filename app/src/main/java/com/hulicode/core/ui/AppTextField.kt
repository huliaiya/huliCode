package com.hulicode.core.ui

import android.view.View
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.semanticColors

/**
 * 全局统一的 App 输入框颜色规范：
 * - 浅色模式：主题卡片色背景 + 柔和外边框 + 聚焦主色高光；
 * - 暗色模式：深色表面底色（surface/surfaceVariant）+ 描边 + 聚焦主色微光。
 */
@Composable
fun appTextFieldColors(
    isLight: Boolean = MaterialTheme.colorScheme.background.luminance() > 0.5f,
    unfocusedContainerColor: Color = MaterialTheme.semanticColors.cardSurface,
    focusedContainerColor: Color = if (isLight) MaterialTheme.semanticColors.cardSurface
    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f)
): TextFieldColors {
    // 全局玻璃/MIUI 下输入框在玻璃卡/白卡内：实心容器 + 实线描边会成框中框。
    // MIUI 照 miuix 填充式输入（muted 面无描边）；玻璃用半透明面 + 弱描边。
    // 弹窗透明容器口径（dialogTextFieldColors）保持不变。
    val miui = com.hulicode.core.theme.LocalMiuiGlobal.current
    val glass = com.hulicode.core.theme.LocalLiquidGlassGlobal.current
    val transparentContainer = unfocusedContainerColor.alpha == 0f
    val effectiveUnfocusedContainer = when {
        transparentContainer -> unfocusedContainerColor
        // MIUI 输入框此前 alpha=1 实心，有背景图时整块盖住；
        // 0.90 与 MIUI 卡面同口径，背景 faint 透出不透字。
        // MIUI 无壁纸纯色、有壁纸跟卡面映射上限保可读；玻璃跟卡面 alpha。
        miui -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(
            alpha = if (MaterialTheme.colorScheme.background.alpha < 1f) {
                maxOf(0.86f, MaterialTheme.semanticColors.cardSurface.alpha)
            } else 1f
        )
        glass -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(
            alpha = 0.35f + 0.45f * com.hulicode.core.theme.LocalCardAlpha.current
        )
        else -> unfocusedContainerColor
    }
    val effectiveFocusedContainer = when {
        transparentContainer -> focusedContainerColor
        miui -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(
            alpha = if (MaterialTheme.colorScheme.background.alpha < 1f) 0.92f else 1f
        )
        glass -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(
            alpha = 0.50f + 0.40f * com.hulicode.core.theme.LocalCardAlpha.current
        )
        else -> focusedContainerColor
    }
    return OutlinedTextFieldDefaults.colors(
        unfocusedBorderColor = when {
            miui -> Color.Transparent
            glass -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
            isLight -> MaterialTheme.colorScheme.outlineVariant
            else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
        },
        focusedBorderColor = MaterialTheme.colorScheme.primary.copy(
            alpha = if (miui) 0.55f else 1f
        ),
        unfocusedContainerColor = effectiveUnfocusedContainer,
        focusedContainerColor = effectiveFocusedContainer,
        focusedLabelColor = MaterialTheme.colorScheme.primary,
        unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
        cursorColor = MaterialTheme.colorScheme.primary,
        focusedLeadingIconColor = MaterialTheme.colorScheme.primary,
        unfocusedLeadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        focusedTrailingIconColor = MaterialTheme.colorScheme.primary,
        unfocusedTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        // 禁用态沿用未聚焦时的底色：M3 默认把 disabled 容器色置为透明，enabled 一变背景就在有色与透明之间跳一下，
        // 看着就是输入框在闪。禁用语义交给较浅的边框与文字表达。
        disabledContainerColor = effectiveUnfocusedContainer,
        disabledBorderColor = if (miui) Color.Transparent
        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (glass) 0.20f else 0.4f)
    )
}

/**
 * 弹窗（AlertDialog 等自带主题底色的容器）里的输入框配色：容器全透明，底色直接透出弹窗自身的颜色。
 *
 * 弹窗底色随主题变，而普通页面用的卡片白底放到这种弹窗里会像贴上去的一块白纸。
 */
@Composable
fun dialogTextFieldColors(): TextFieldColors = appTextFieldColors(
    unfocusedContainerColor = Color.Transparent,
    focusedContainerColor = Color.Transparent
)

/**
 * 全局统一的基础输入框组件：
 * 采用 12dp 圆角卡片质感，自动适配浅色纯白/深色深蓝背景，支持前缀/后缀图标与完整键盘配置。
 */
@Composable
fun AppTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    label: String? = null,
    placeholder: String? = null,
    labelComposable: (@Composable () -> Unit)? = null,
    placeholderComposable: (@Composable () -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    readOnly: Boolean = false,
    enabled: Boolean = true,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    shape: Shape? = null,
    colors: TextFieldColors = appTextFieldColors(),
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() }
) {
    // 全应用未接系统自动填充（凭证框也未设 contentType，不依赖系统填充），
    // 但 Compose 语义 autofill 会在文本变化时把全文 notifyValueChanged 进
    // Binder parcel，群聊/编辑消息/提示词等长文本超限会崩（rc.45 聊天页）。
    // 宿主 View 压回关闭，覆盖 Compose 初始化的 IMPORTANT_FOR_AUTOFILL_YES。
    val hostView = LocalView.current
    SideEffect {
        hostView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    }

    val actualLabel: (@Composable () -> Unit)? = labelComposable ?: label?.let { { Text(it) } }
    val actualPlaceholder: (@Composable () -> Unit)? = placeholderComposable ?: placeholder?.let { { Text(it) } }

    // 自持 TextFieldValue 保住 IME 的 composing 区域：String 重载在外部状态回写时会重建
    // 内部值并清掉 composition，输入法语音输入（靠 setComposingText 连续上屏）会被反复打断。
    // 外部值只有在不是自己刚发出的回声、且当前不在 composing 时才同步进来（清空/程序改写仍生效）。
    var fieldValue by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    // 回声判定走未确认队列（见 TextFieldEchoTracker）：已确认过的旧文本
    // 再被外部程序改写成同一字符串时不会被误判回声而吞掉（回声碰撞）。
    val echoTracker = remember { TextFieldEchoTracker(value) }
    LaunchedEffect(value, fieldValue.composition == null) {
        val composing = fieldValue.composition != null
        if (echoTracker.onExternalValue(value, composing) ==
            TextFieldEchoTracker.Decision.SYNC_EXTERNAL &&
            fieldValue.text != value
        ) {
            fieldValue = TextFieldValue(value, TextRange(value.length))
            onValueChange(value)
        }
    }

    OutlinedTextField(
        value = fieldValue,
        onValueChange = { new ->
            echoTracker.onEmit(new.text)
            fieldValue = new
            onValueChange(new.text)
        },
        modifier = modifier,
        enabled = enabled,
        readOnly = readOnly,
        textStyle = textStyle,
        label = actualLabel,
        placeholder = actualPlaceholder,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        supportingText = supportingText,
        isError = isError,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        maxLines = maxLines,
        minLines = minLines,
        interactionSource = interactionSource,
        // A2：MIUI 输入框照 miuix TextFieldDefaults.CornerRadius 16dp，
        // 调用方显式传 shape 时仍以调用方为准。
        shape = shape ?: if (com.hulicode.core.theme.LocalMiuiGlobal.current) {
            RoundedCornerShape(16.dp)
        } else {
            RoundedCornerShape(Radius.mdLarge)
        },
        colors = colors
    )
}

/**
 * 输入框回声判定状态机（纯逻辑，单测覆盖回声碰撞）。
 *
 * 父级状态异步回写时，外部 value 会滞后于本地文本：滞后值是自己刚
 * 发出、父级尚未确认的文本，不能当外部改写覆盖进来（会清 IME
 * composition、打断语音输入）。此前用「composing 期间发出过的全部
 * 文本集合」判定：外部程序后来把值改写成其中任一旧字符串（碰撞），
 * 会被误判回声永久吞掉；且集合在 value 迟迟不等于最终文本时不清，
 * 旧字符串长期被封。
 *
 * 改为未确认队列：发出入队，外部 value 与队中某项相等视为回声并
 * 确认到该项为止（之前的更旧回声一并确认）；已确认过的字符串再
 * 出现不在队中，按真外部改写同步。composing 期间的真外部改写先
 * 挂起（[Decision.DEFER_EXTERNAL]），composition 结束且父级仍是
 * 该值时再同步；期间本地继续发出新文本则以本地为准、挂起作废
 * （父级会被本地回发覆盖）。
 */
internal class TextFieldEchoTracker(initialValue: String) {

    enum class Decision { ECHO, SYNC_EXTERNAL, DEFER_EXTERNAL }

    private var lastEmitted: String = initialValue
    private val unacked = ArrayDeque<String>()
    private var pendingExternal: String? = null

    /** 本地发出新文本（IME/键盘）时登记。 */
    fun onEmit(text: String) {
        if (text == lastEmitted && unacked.isEmpty()) return
        lastEmitted = text
        unacked.addLast(text)
        while (unacked.size > MAX_UNACKED) unacked.removeFirst()
        // 本地继续输入：挂起的外部改写作废，避免结束时覆盖新输入。
        pendingExternal = null
    }

    /**
     * 外部 value 到达时判定。[composing] 为当前是否在 IME composition 中。
     * SYNC_EXTERNAL 时调用方把本地文本同步为 value 并回发确认。
     */
    fun onExternalValue(value: String, composing: Boolean): Decision {
        if (value == lastEmitted) {
            unacked.clear()
            pendingExternal = null
            return Decision.ECHO
        }
        val ackIndex = unacked.indexOf(value)
        if (ackIndex >= 0) {
            repeat(ackIndex + 1) { unacked.removeFirst() }
            return Decision.ECHO
        }
        if (composing) {
            pendingExternal = value
            return Decision.DEFER_EXTERNAL
        }
        // composition 已结束：挂起值与当前外部值一致才同步挂起的那次
        // 改写；外部值已变成别的（本地回发覆盖/新改写）按当前值同步。
        pendingExternal = null
        unacked.clear()
        lastEmitted = value
        return Decision.SYNC_EXTERNAL
    }

    private companion object {
        const val MAX_UNACKED = 64
    }
}
