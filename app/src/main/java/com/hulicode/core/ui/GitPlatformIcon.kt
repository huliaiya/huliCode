package com.hulicode.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hulicode.R
import compose.icons.FeatherIcons
import compose.icons.feathericons.Github
import compose.icons.feathericons.GitBranch

/**
 * Git 托管平台图标：按平台 id（或主机名）显示对应图形/色块。
 * 放在 core/ui 里避免各 feature 的 presentation 互相引用；只接收字符串标识，不依赖 feature 模型。
 */
@Composable
fun GitPlatformIcon(
    platformId: String?,
    modifier: Modifier = Modifier,
    boxSize: Int = 36,
    host: String? = null
) {
    val id = platformId?.lowercase()?.takeIf { it.isNotBlank() } ?: detectPlatformId(host).orEmpty()
    val color = platformColor(id)
    Box(
        modifier = modifier
            .size(boxSize.dp)
            .background(color.copy(alpha = 0.14f), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center
    ) {
        when (id) {
            "github" -> Icon(
                FeatherIcons.Github,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size((boxSize * 0.62f).dp)
            )
            "gitee" -> PlatformLogo(R.drawable.logo_gitee, color, boxSize)
            "gitlab" -> PlatformLogo(R.drawable.logo_gitlab, color, boxSize)
            "gitcode" -> PlatformLogo(R.drawable.logo_gitcode, color, boxSize)
            "bitbucket" -> PlatformLogo(R.drawable.logo_bitbucket, color, boxSize)
            "coding" -> PlatformLogo(R.drawable.logo_coding, color, boxSize)
            "gitea" -> PlatformLogo(R.drawable.logo_gitea, color, boxSize)
            "generic", "" -> Icon(
                FeatherIcons.GitBranch,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size((boxSize * 0.62f).dp)
            )
            else -> Text(
                text = platformShortLabel(id),
                color = color,
                fontSize = (boxSize * 0.34f).sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun PlatformLogo(resId: Int, color: Color, boxSize: Int) {
    Icon(
        painterResource(resId),
        contentDescription = null,
        tint = color,
        modifier = Modifier.size((boxSize * 0.66f).dp)
    )
}

@Composable
fun gitPlatformTint(platformId: String?): Color = platformColor(platformId.orEmpty().lowercase())

private fun platformColor(id: String): Color = when (id) {
    "github" -> Color(0xFF24292F)
    "gitee" -> Color(0xFFC71D23)
    "gitlab" -> Color(0xFFFC6D26)
    "gitcode" -> Color(0xFF1356C7)
    "bitbucket" -> Color(0xFF0052CC)
    "coding" -> Color(0xFF0D8CE0)
    "gitea" -> Color(0xFF609926)
    "generic" -> Color(0xFFF05033)
    else -> Color(0xFF6B7280)
}

private fun platformShortLabel(id: String): String = when (id) {
    "gitlab" -> "GL"
    "gitcode" -> "GC"
    "bitbucket" -> "BB"
    "coding" -> "COD"
    "gitea" -> "GT"
    "github" -> "GH"
    "gitee" -> "GE"
    else -> "GIT"
}

private fun detectPlatformId(host: String?): String? {
    val clean = host?.trim()?.lowercase()?.substringBefore(':') ?: return null
    if (clean.isBlank()) return null
    return when {
        clean == "github.com" || clean.endsWith(".github.com") -> "github"
        clean == "gitee.com" || clean.endsWith(".gitee.com") -> "gitee"
        clean == "gitlab.com" || clean.endsWith(".gitlab.com") -> "gitlab"
        clean.contains("gitcode") -> "gitcode"
        clean.contains("bitbucket") -> "bitbucket"
        clean.contains("coding.net") -> "coding"
        clean.contains("gitea") || clean.contains("forgejo") -> "gitea"
        else -> null
    }
}
