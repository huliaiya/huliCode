package com.hulicode.core.ui

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.Spacing
import compose.icons.FeatherIcons
import compose.icons.feathericons.User

/** 登录入口占位：注册/登录暂未开放，点按只提示，不发任何请求。 */
@Composable
fun LoginNotOpenEntry(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val notOpen = stringResource(R.string.login_not_open)
    val shape = RoundedCornerShape(globalCardCornerDp(Radius.lg.value).dp)
    val globalMaterial = com.hulicode.core.theme.LocalLiquidGlassGlobal.current ||
        com.hulicode.core.theme.LocalMiuiGlobal.current
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (globalMaterial) Modifier.globalCardSurface(
                    shape, MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                ) else Modifier
            )
            .semantics(mergeDescendants = true) { role = Role.Button }
            .clickable { Toast.makeText(context, notOpen, Toast.LENGTH_SHORT).show() },
        shape = shape,
        color = if (globalMaterial) androidx.compose.ui.graphics.Color.Transparent
        else MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                FeatherIcons.User,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(Spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.login_entry_title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = notOpen,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
