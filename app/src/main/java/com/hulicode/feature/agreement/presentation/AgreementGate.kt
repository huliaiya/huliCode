package com.hulicode.feature.agreement.presentation

import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.feature.agreement.data.AgreementRepository
import kotlinx.coroutines.launch

@Composable
fun AgreementGate(repository: AgreementRepository, content: @Composable (Boolean) -> Unit) {
    val accepted by repository.acceptedFlow.collectAsStateWithLifecycle(initialValue = null)
    val mustReadAcknowledged by repository.mustReadAcknowledgedFlow
        .collectAsStateWithLifecycle(initialValue = null)
    val ready = accepted == true && mustReadAcknowledged == true
    // 同意前不组合应用内容：避免弹窗之下后台初始化/网络照常跑。
    if (ready) content(true)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    when {
        accepted == false -> AgreementDialog(
            onAccept = { scope.launch { repository.accept() } },
            onDecline = { (context as? Activity)?.finish() }
        )
        accepted == true && mustReadAcknowledged == false -> MustReadDialog(
            onAcknowledge = { scope.launch { repository.acknowledgeMustRead() } }
        )
    }
}
