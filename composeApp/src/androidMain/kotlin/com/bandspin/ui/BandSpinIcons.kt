package com.bandspin.ui

import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.capsule.ContinuousRoundedRectangle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Apple iOS 27 引导页双环点阵光晕徽章（16 外环微点 + 12 内环微点）。
 * 支持可选的静默长按回调（供开发者在无账号时直接进入 UI 交互预览模式）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun OnboardingHaloEmblem(
    modifier: Modifier = Modifier,
    tint: Color = BandSpinColors.Blue,
    onLongPress: (() -> Unit)? = null,
    glyph: @Composable BoxScope.() -> Unit,
) {
    val clickMod = if (onLongPress != null) {
        Modifier.combinedClickable(
            interactionSource = null,
            indication = null,
            onClick = { /* 普通点击无动作 */ },
            onLongClick = onLongPress,
        )
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .size(118.dp)
            .then(clickMod),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(118.dp)) {
            val cx = size.width / 2f
            val cy = size.height / 2f

            val outerRadius = 53.dp.toPx()
            val outerDotRadius = 3.dp.toPx()
            for (i in 0 until 16) {
                val angle = (2.0 * PI * i) / 16.0
                val x = cx + (cos(angle) * outerRadius).toFloat()
                val y = cy + (sin(angle) * outerRadius).toFloat()
                drawCircle(
                    color = tint.copy(alpha = 0.22f),
                    radius = outerDotRadius,
                    center = Offset(x, y),
                )
            }

            val innerRadius = 41.dp.toPx()
            val innerDotRadius = 2.4.dp.toPx()
            for (i in 0 until 12) {
                val angle = (2.0 * PI * i) / 12.0 + (PI / 12.0)
                val x = cx + (cos(angle) * innerRadius).toFloat()
                val y = cy + (sin(angle) * innerRadius).toFloat()
                drawCircle(
                    color = tint.copy(alpha = 0.34f),
                    radius = innerDotRadius,
                    center = Offset(x, y),
                )
            }
        }
        glyph()
    }
}

/**
 * Apple SF Symbol `applewatch.radiowaves.left.and.right` 三阶透明度层次渲染（Hierarchical Rendering）：
 * - 表体与表盘镂空：100% 不透明度（EvenOdd 填充）
 * - 内层近场电波：60% 不透明度
 * - 外层远场电波：32% 不透明度
 */
@Composable
fun HierarchicalWatchWavesIcon(
    tint: Color,
    width: Dp,
    height: Dp,
    modifier: Modifier = Modifier,
) {
    val paths = remember {
        val body = PathParser().parsePathString("$WATCH_OUTER_BODY_D $WATCH_INNER_SCREEN_D").toPath().apply {
            fillType = PathFillType.EvenOdd
        }
        val innerWaves = PathParser().parsePathString("$WATCH_INNER_WAVE_LEFT_D $WATCH_INNER_WAVE_RIGHT_D").toPath()
        val outerWaves = PathParser().parsePathString("$WATCH_OUTER_WAVE_LEFT_D $WATCH_OUTER_WAVE_RIGHT_D").toPath()
        Triple(body, innerWaves, outerWaves)
    }

    Canvas(modifier = modifier.size(width = width, height = height)) {
        val vbX = 179f
        val vbY = -1791f
        val vbW = 3198f
        val vbH = 2141f
        val scale = minOf(size.width / vbW, size.height / vbH)
        val dx = (size.width - vbW * scale) / 2f - vbX * scale
        val dy = (size.height - vbH * scale) / 2f - vbY * scale

        withTransform({
            translate(left = dx, top = dy)
            scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
        }) {
            drawPath(path = paths.first, color = tint)
            drawPath(path = paths.second, color = tint.copy(alpha = 0.60f))
            drawPath(path = paths.third, color = tint.copy(alpha = 0.32f))
        }
    }
}

/**
 * Apple SF Symbol `person.2.fill` 双阶蓝色层次隐私徽标（前景人物 100%，后景人物 45%）。
 */
@Composable
fun HierarchicalPrivacyPeopleIcon(
    tint: Color = BandSpinColors.Blue,
    width: Dp = 34.dp,
    height: Dp = 24.dp,
    modifier: Modifier = Modifier,
) {
    val paths = remember {
        val backPerson = PathParser().parsePathString("$PEOPLE_BACK_HEAD_D $PEOPLE_BACK_SHOULDER_D").toPath()
        val frontPerson = PathParser().parsePathString("$PEOPLE_FRONT_HEAD_D $PEOPLE_FRONT_SHOULDER_D").toPath()
        backPerson to frontPerson
    }

    Canvas(modifier = modifier.size(width = width, height = height)) {
        val vbX = 255f
        val vbY = -1621f
        val vbW = 2726f
        val vbH = 1798f
        val scale = minOf(size.width / vbW, size.height / vbH)
        val dx = (size.width - vbW * scale) / 2f - vbX * scale
        val dy = (size.height - vbH * scale) / 2f - vbY * scale

        withTransform({
            translate(left = dx, top = dy)
            scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
        }) {
            drawPath(path = paths.first, color = tint.copy(alpha = 0.45f))
            drawPath(path = paths.second, color = tint)
        }
    }
}

enum class RowBadgePalette {
    Blue,
    Teal,
    Gray,
}

/**
 * iOS 设置列表行左侧 `36×36.dp` 连续曲率圆角（`11.5.dp`）渐变底色徽章。
 */
@Composable
fun SquircleRowBadge(
    palette: RowBadgePalette,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val brush = remember(palette) {
        when (palette) {
            RowBadgePalette.Blue -> Brush.linearGradient(
                colors = listOf(BandSpinColors.BadgeBlueTop, BandSpinColors.BadgeBlueBottom),
            )
            RowBadgePalette.Teal -> Brush.linearGradient(
                colors = listOf(BandSpinColors.BadgeTealTop, BandSpinColors.BadgeTealBottom),
            )
            RowBadgePalette.Gray -> Brush.linearGradient(
                colors = listOf(BandSpinColors.BadgeGrayTop, BandSpinColors.BadgeGrayBottom),
            )
        }
    }
    val shape = remember { ContinuousRoundedRectangle(11.5.dp) }
    Box(
        modifier = modifier
            .size(36.dp)
            .clip(shape)
            .background(brush),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/**
 * 原生 iOS 8 辐条菊花加载指示器。
 */
@Composable
fun IosActivitySpinner(
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    tint: Color = BandSpinColors.LabelSecondary,
) {
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "iosSpinner")
    val stepFloat by transition.animateFloat(
        initialValue = 0f,
        targetValue = 8f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            animation = androidx.compose.animation.core.tween(
                durationMillis = 800,
                easing = androidx.compose.animation.core.LinearEasing,
            ),
            repeatMode = androidx.compose.animation.core.RepeatMode.Restart,
        ),
        label = "spinnerStep",
    )
    val activeSpoke = stepFloat.toInt() % 8

    Canvas(modifier = modifier.size(size)) {
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val innerR = this.size.minDimension * 0.24f
        val outerR = this.size.minDimension * 0.46f
        val strokeW = this.size.minDimension * 0.11f
        for (i in 0 until 8) {
            val dist = (activeSpoke - i + 8) % 8
            val alpha = (1f - dist * 0.11f).coerceIn(0.18f, 1f)
            val angle = (2.0 * PI * i) / 8.0 - PI / 2.0
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()
            drawLine(
                color = tint.copy(alpha = alpha),
                start = Offset(cx + cosA * innerR, cy + sinA * innerR),
                end = Offset(cx + cosA * outerR, cy + sinA * outerR),
                strokeWidth = strokeW,
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
            )
        }
    }
}

private const val WATCH_OUTER_BODY_D =
    "M1075 -316C1075 -161 1136 -47 1250 15C1304 44 1336 81 1357 148L1389 255" +
        "C1407 319 1452 350 1519 350H1981C2051 350 2092 320 2112 255L2144 148" +
        "C2165 81 2196 44 2251 15C2364 -47 2425 -161 2425 -316V-791H2440" +
        "C2491 -791 2525 -826 2525 -883V-1018C2525 -1075 2491 -1110 2440 -1110H2425V-1125" +
        "C2425 -1280 2364 -1393 2251 -1456C2196 -1485 2165 -1522 2144 -1588L2112 -1696" +
        "C2094 -1759 2050 -1791 1981 -1791H1519C1452 -1791 1407 -1760 1389 -1696L1357 -1588" +
        "C1337 -1523 1305 -1484 1250 -1456C1137 -1396 1075 -1282 1075 -1125Z"

private const val WATCH_INNER_SCREEN_D =
    "M1221 -337V-1103C1221 -1252 1308 -1342 1454 -1342H2047" +
        "C2192 -1342 2279 -1252 2279 -1103V-337C2279 -189 2192 -99 2047 -99H1454" +
        "C1308 -99 1221 -189 1221 -337Z"

private const val WATCH_OUTER_WAVE_RIGHT_D =
    "M2991 -38C3023 -1 3079 -1 3118 -43C3284 -224 3377 -463 3377 -722" +
        "C3377 -981 3284 -1221 3118 -1401C3079 -1443 3023 -1444 2991 -1406" +
        "C2959 -1370 2969 -1323 3005 -1282C3139 -1133 3214 -937 3214 -722" +
        "C3214 -507 3139 -311 3005 -162C2969 -121 2959 -74 2991 -38Z"

private const val WATCH_OUTER_WAVE_LEFT_D =
    "M565 -38C597 -74 587 -121 551 -162C417 -311 342 -507 342 -722" +
        "C342 -937 417 -1133 551 -1282C587 -1323 597 -1370 565 -1406" +
        "C533 -1444 477 -1443 439 -1401C273 -1221 179 -981 179 -722" +
        "C179 -463 273 -224 439 -43C477 -1 533 -1 565 -38Z"

private const val WATCH_INNER_WAVE_LEFT_D =
    "M845 -323C877 -359 864 -404 832 -447C772 -522 743 -618 743 -722" +
        "C743 -826 772 -923 832 -997C864 -1040 877 -1085 845 -1121" +
        "C812 -1159 752 -1159 717 -1114C630 -1006 580 -869 580 -722" +
        "C580 -575 630 -438 717 -330C752 -285 812 -286 845 -323Z"

private const val WATCH_INNER_WAVE_RIGHT_D =
    "M2711 -323C2744 -286 2804 -285 2839 -330C2926 -438 2977 -575 2977 -722" +
        "C2977 -869 2926 -1006 2839 -1114C2804 -1159 2744 -1159 2711 -1121" +
        "C2679 -1085 2693 -1040 2724 -997C2784 -923 2814 -826 2814 -722" +
        "C2814 -618 2784 -522 2724 -447C2693 -404 2679 -359 2711 -323Z"

private const val PEOPLE_FRONT_HEAD_D =
    "M2140 -749C2354 -749 2539 -941 2539 -1191C2539 -1438 2353 -1621 2140 -1621" +
        "C1926 -1621 1740 -1434 1740 -1189C1740 -941 1925 -749 2140 -749Z"

private const val PEOPLE_BACK_HEAD_D =
    "M988 -726C1175 -726 1336 -894 1336 -1111C1336 -1327 1174 -1485 988 -1485" +
        "C803 -1485 640 -1323 640 -1109C640 -894 802 -726 988 -726Z"

private const val PEOPLE_BACK_SHOULDER_D =
    "M431 177H1190C1086 26 1213 -278 1429 -444C1317 -518 1174 -573 988 -573" +
        "C537 -573 255 -240 255 36C255 127 304 177 431 177Z"

private const val PEOPLE_FRONT_SHOULDER_D =
    "M1511 177H2767C2925 177 2981 132 2981 44C2981 -214 2658 -570 2139 -570" +
        "C1621 -570 1298 -214 1298 44C1298 132 1354 177 1511 177Z"
