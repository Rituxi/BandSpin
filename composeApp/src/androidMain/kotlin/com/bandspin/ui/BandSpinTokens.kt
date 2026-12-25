package com.bandspin.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.shapes.Capsule

/**
 * Apple iOS 27 HIG 标准色彩语义令牌（严格对齐定稿设计规范）。
 */
object BandSpinColors {
    val PlainBackground = Color(0xFFFFFFFF)
    val GroupedBackground = Color(0xFFF2F2F7)
    val ElevatedSurface = Color(0xFFFFFFFF)

    val FieldBackground = Color(0x1A767680)
    val FieldBackgroundActive = Color(0x21767680)
    val SubtleButtonFill = Color(0x21767680)
    val TintedBluePillFill = Color(0x1C0088FF)

    val LabelPrimary = Color(0xFF000000)
    val LabelSecondary = Color(0x993C3C43)
    val LabelTertiary = Color(0x4D3C3C43)
    val Separator = Color(0x1F3C3C43)

    val Blue = Color(0xFF0088FF)
    val Green = Color(0xFF34C759)
    val Orange = Color(0xFFFF8D28)
    val Red = Color(0xFFFF383C)
    val Gray = Color(0xFF8E8E93)

    val BadgeBlueTop = Color(0xFF27A4FF)
    val BadgeBlueBottom = Color(0xFF007AFF)
    val BadgeTealTop = Color(0xFF1AC9F2)
    val BadgeTealBottom = Color(0xFF009DE6)
    val BadgeGrayTop = Color(0xFFA3A3A8)
    val BadgeGrayBottom = Color(0xFF838388)
}

/**
 * Apple iOS 27 HIG 标准整数号字阶体系（中文零负字距，强调态统一使用 Semibold 600）。
 */
object BandSpinTypography {
    val Title1 = TextStyle(
        fontSize = 28.sp,
        lineHeight = 34.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp,
    )
    val Title2 = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp,
    )
    val Title3 = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )
    val Headline = TextStyle(
        fontSize = 17.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp,
    )
    val Body = TextStyle(
        fontSize = 17.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )
    val Callout = TextStyle(
        fontSize = 16.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )
    val Subheadline = TextStyle(
        fontSize = 15.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )
    val MonoSubheadline = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )
    val Footnote = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )
    val Caption1 = TextStyle(
        fontSize = 12.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )
    val OtpDigit = TextStyle(
        fontSize = 26.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp,
    )
}

/**
 * 将手机号、邮箱或小米 ID 脱敏展示在主页与副标题中。
 */
fun maskAccountDisplay(raw: String?): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return "已登录"
    val isCnMobile = trimmed.length == 11 && trimmed.startsWith('1') && trimmed.all { it.isDigit() }
    if (isCnMobile) {
        return "${trimmed.take(3)}****${trimmed.takeLast(4)}"
    }
    if ('@' in trimmed) {
        val user = trimmed.substringBefore('@')
        val domain = trimmed.substringAfter('@')
        val head = user.take(2).ifEmpty { "m" }
        return "$head***@$domain"
    }
    return if (trimmed.length > 7) {
        "${trimmed.take(3)}***${trimmed.takeLast(3)}"
    } else {
        trimmed
    }
}

/**
 * 顶部悬浮轻量胶囊提示条（iOS 27 Dynamic Island 风格状态提示）。
 */
@Composable
fun BandSpinToastHost(
    message: String?,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .statusBarsPadding()
            .padding(top = 10.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        AnimatedVisibility(
            visible = !message.isNullOrBlank(),
            enter = fadeIn() + slideInVertically { -it / 2 },
            exit = fadeOut() + slideOutVertically { -it / 2 },
        ) {
            Box(
                modifier = Modifier
                    .shadow(elevation = 12.dp, shape = Capsule(), spotColor = Color(0x45000000))
                    .clip(Capsule())
                    .background(Color(0xE01C1C1E))
                    .padding(horizontal = 16.dp, vertical = 9.dp),
            ) {
                Text(
                    text = message.orEmpty(),
                    style = BandSpinTypography.Footnote.copy(fontWeight = FontWeight.Medium),
                    color = Color.White,
                    maxLines = 1,
                )
            }
        }
    }
}
