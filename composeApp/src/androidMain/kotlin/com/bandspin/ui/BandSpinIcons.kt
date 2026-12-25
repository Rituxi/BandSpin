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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.capsule.ContinuousRoundedRectangle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 原版 Apple SF Symbols 光学字重档位。
 * 在保持 SF Pro 圆润笔端（Round Cap / Round Join）几何特征的前提下，
 * 通过原生 Skia `FILL_AND_STROKE` 单次通道融合生成与 iOS 27 工具栏一致的 Semibold / Bold 饱满笔画。
 */
enum class SfGlyphWeight(val extraUnits: Float) {
    Regular(0f),
    Medium(36f),
    Semibold(76f),
    Bold(108f),
}

/**
 * 提取自 SF Symbols 官方矢量轮廓（`sfsymbols.rakibulism.space`）的核心符号库。
 * 同步即时渲染，彻底消除异步加载闪烁、Material 图标回退以及默认 Regular 字重过细问题。
 */
enum class BandSpinSfSymbol(
    val vbX: Float,
    val vbY: Float,
    val vbW: Float,
    val vbH: Float,
    val pathData: String,
    val mirrorHorizontally: Boolean = false,
    val isCircleCutout: Boolean = false,
) {
    /** `xmark` (U+100184) */
    Xmark(
        vbX = 255f,
        vbY = -1514f,
        vbW = 1586f,
        vbH = 1586f,
        pathData = SF_XMARK_D,
    ),

    /** `checkmark` (U+100185) */
    Checkmark(
        vbX = 255f,
        vbY = -1548f,
        vbW = 1723f,
        vbH = 1709f,
        pathData = SF_CHECKMARK_D,
    ),

    /** `xmark.circle.fill` —— 实心圆底 + 原版 SF `xmark` 镂空 */
    XmarkCircleFill(
        vbX = 255f,
        vbY = -1514f,
        vbW = 1586f,
        vbH = 1586f,
        pathData = SF_XMARK_D,
        isCircleCutout = true,
    ),

    /** `checkmark.circle.fill` —— 实心圆底 + 原版 SF `checkmark` 镂空 */
    CheckmarkCircleFill(
        vbX = 255f,
        vbY = -1548f,
        vbW = 1723f,
        vbH = 1709f,
        pathData = SF_CHECKMARK_D,
        isCircleCutout = true,
    ),

    /** `ellipsis` (U+100360) */
    Ellipsis(
        vbX = 179f,
        vbY = -912f,
        vbW = 1866f,
        vbH = 379f,
        pathData = SF_ELLIPSIS_D,
    ),

    /** `chevron.right` (U+10018A) */
    ChevronRight(
        vbX = 383f,
        vbY = -1590f,
        vbW = 978f,
        vbH = 1736f,
        pathData = SF_CHEVRON_RIGHT_D,
    ),

    /** `chevron.left`（由原版 `chevron.right` 水平镜像） */
    ChevronLeft(
        vbX = 383f,
        vbY = -1590f,
        vbW = 978f,
        vbH = 1736f,
        pathData = SF_CHEVRON_RIGHT_D,
        mirrorHorizontally = true,
    ),

    /** `arrow.clockwise` (U+100148) */
    ArrowClockwise(
        vbX = 179f,
        vbY = -1913f,
        vbW = 1766f,
        vbH = 2148f,
        pathData = SF_ARROW_CLOCKWISE_D,
    ),

    /** `link` (U+100263) */
    Link(
        vbX = 230f,
        vbY = -1793f,
        vbW = 2121f,
        vbH = 2126f,
        pathData = SF_LINK_D,
    ),

    /** `bolt.fill` (U+1002E6) */
    BoltFill(
        vbX = 280f,
        vbY = -1847f,
        vbW = 1409f,
        vbH = 2234f,
        pathData = SF_BOLT_FILL_D,
    ),

    /** `switch.2` (U+10070A) */
    Switch2(
        vbX = 255f,
        vbY = -1667f,
        vbW = 1907f,
        vbH = 1888f,
        pathData = SF_SWITCH_2_D,
    ),

    /** `person.fill` (U+10026A) */
    PersonFill(
        vbX = 255f,
        vbY = -1621f,
        vbW = 1683f,
        vbH = 1798f,
        pathData = SF_PERSON_FILL_D,
    ),

    /** `globe` (U+1001AA) */
    Globe(
        vbX = 179f,
        vbY = -1742f,
        vbW = 2040f,
        vbH = 2040f,
        pathData = SF_GLOBE_D,
    ),
}

/**
 * 原版 Apple SF Symbols 矢量图标组件（零异步闪烁、支持 iOS 27 HIG Semibold/Bold 光学笔画加粗）。
 */
@Composable
fun BandSpinSfIcon(
    symbol: BandSpinSfSymbol,
    contentDescription: String?,
    size: Dp,
    tint: Color,
    modifier: Modifier = Modifier,
    weight: SfGlyphWeight = SfGlyphWeight.Semibold,
) {
    val semanticsModifier = if (!contentDescription.isNullOrBlank()) {
        Modifier.semantics {
            this.contentDescription = contentDescription
            this.role = Role.Image
        }
    } else {
        Modifier
    }

    if (symbol.isCircleCutout) {
        CircleCutoutSfIcon(
            symbol = symbol,
            size = size,
            tint = tint,
            modifier = modifier.then(semanticsModifier),
        )
        return
    }

    val composePath = remember(symbol) {
        PathParser().parsePathString(symbol.pathData).toPath()
    }
    val nativePaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
    }

    Canvas(
        modifier = modifier
            .size(size)
            .then(semanticsModifier),
    ) {
        val extra = weight.extraUnits
        val effX = symbol.vbX - extra * 0.5f
        val effY = symbol.vbY - extra * 0.5f
        val effW = symbol.vbW + extra
        val effH = symbol.vbH + extra

        val scale = minOf(this.size.width / effW, this.size.height / effH)
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val glyphCenterX = effX + effW / 2f
        val glyphCenterY = effY + effH / 2f

        nativePaint.color = tint.toArgb()
        if (extra > 0f) {
            nativePaint.style = android.graphics.Paint.Style.FILL_AND_STROKE
            nativePaint.strokeWidth = extra
        } else {
            nativePaint.style = android.graphics.Paint.Style.FILL
            nativePaint.strokeWidth = 0f
        }

        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            val saveCount = native.save()
            native.translate(cx, cy)
            native.scale(
                if (symbol.mirrorHorizontally) -scale else scale,
                scale,
            )
            native.translate(-glyphCenterX, -glyphCenterY)
            native.drawPath(composePath.asAndroidPath(), nativePaint)
            native.restoreToCount(saveCount)
        }
    }
}

@Composable
private fun CircleCutoutSfIcon(
    symbol: BandSpinSfSymbol,
    size: Dp,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val cutoutPath = remember(symbol) {
        val innerGlyph = PathParser().parsePathString(symbol.pathData).toPath()
        val circleDiameter = maxOf(symbol.vbW, symbol.vbH) * 2.04f
        val glyphCx = symbol.vbX + symbol.vbW / 2f
        val glyphCy = symbol.vbY + symbol.vbH / 2f
        val outerRect = Rect(
            left = glyphCx - circleDiameter / 2f,
            top = glyphCy - circleDiameter / 2f,
            right = glyphCx + circleDiameter / 2f,
            bottom = glyphCy + circleDiameter / 2f,
        )
        Path().apply {
            fillType = PathFillType.EvenOdd
            addOval(outerRect)
            addPath(innerGlyph)
        }
    }

    Canvas(modifier = modifier.size(size)) {
        val circleDiameter = maxOf(symbol.vbW, symbol.vbH) * 2.04f
        val glyphCx = symbol.vbX + symbol.vbW / 2f
        val glyphCy = symbol.vbY + symbol.vbH / 2f
        val scale = minOf(this.size.width / circleDiameter, this.size.height / circleDiameter)

        withTransform({
            translate(left = this.size.width / 2f, top = this.size.height / 2f)
            scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
            translate(left = -glyphCx, top = -glyphCy)
        }) {
            drawPath(path = cutoutPath, color = tint)
        }
    }
}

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

private const val SF_XMARK_D =
    "M1815 -80L1175 -721L1815 -1361C1849 -1395 1850 -1453 1815 -1487" +
        "C1780 -1522 1723 -1523 1688 -1487L1048 -847L408 -1487" +
        "C374 -1522 315 -1523 281 -1487C247 -1452 247 -1395 281 -1361" +
        "L921 -721L281 -80C247 -46 246 12 281 46C316 80 374 80 408 46" +
        "L1048 -594L1688 46C1722 80 1781 81 1815 46C1849 11 1849 -46 1815 -80Z"

private const val SF_CHECKMARK_D =
    "M907 161C950 161 984 142 1008 105L1953 -1383C1971 -1412 1978 -1434 1978 -1457" +
        "C1978 -1512 1942 -1548 1887 -1548C1847 -1548 1825 -1535 1801 -1497" +
        "L903 -66L437 -676C412 -711 387 -725 351 -725C294 -725 255 -686 255 -631" +
        "C255 -608 265 -582 284 -558L803 103C833 142 864 161 907 161Z"

private const val SF_ELLIPSIS_D =
    "M369 -533C474 -533 558 -617 558 -722C558 -827 474 -912 369 -912" +
        "C264 -912 179 -827 179 -722C179 -617 264 -533 369 -533Z" +
        "M1112 -533C1217 -533 1301 -617 1301 -722C1301 -827 1217 -912 1112 -912" +
        "C1007 -912 922 -827 922 -722C922 -617 1007 -533 1112 -533Z" +
        "M1855 -533C1960 -533 2045 -617 2045 -722C2045 -827 1960 -912 1855 -912" +
        "C1750 -912 1665 -827 1665 -722C1665 -617 1750 -533 1855 -533Z"

private const val SF_CHEVRON_RIGHT_D =
    "M1361 -722C1361 -747 1351 -770 1332 -788L540 -1564C522 -1581 500 -1590 474 -1590" +
        "C423 -1590 383 -1551 383 -1499C383 -1474 393 -1451 409 -1434L1137 -722L409 -10" +
        "C393 7 383 29 383 55C383 107 423 146 474 146C500 146 522 137 540 119" +
        "L1332 -656C1351 -675 1361 -697 1361 -722Z"

private const val SF_ARROW_CLOCKWISE_D =
    "M1062 235C1550 235 1945 -160 1945 -649C1945 -693 1909 -729 1865 -729" +
        "C1821 -729 1784 -693 1784 -649C1784 -250 1461 73 1062 73" +
        "C663 73 340 -250 340 -649C340 -1048 663 -1371 1062 -1371" +
        "C1132 -1371 1200 -1361 1264 -1342L970 -1050C953 -1035 947 -1015 947 -994" +
        "C947 -948 981 -913 1025 -913C1050 -913 1068 -922 1083 -936L1495 -1350" +
        "C1513 -1368 1521 -1388 1521 -1410C1521 -1432 1512 -1454 1495 -1470L1084 -1888" +
        "C1068 -1903 1050 -1913 1025 -1913C981 -1913 947 -1876 947 -1831" +
        "C947 -1810 953 -1788 969 -1773L1229 -1515C1175 -1525 1119 -1531 1062 -1531" +
        "C574 -1531 179 -1136 179 -648C179 -160 574 235 1062 235Z"

private const val SF_LINK_D =
    "M1278 -318L1411 -453C1279 -463 1193 -503 1128 -568C953 -743 954 -991 1127 -1164" +
        "L1453 -1490C1628 -1664 1874 -1665 2049 -1490C2224 -1315 2222 -1068 2049 -895" +
        "L1853 -699C1881 -635 1887 -561 1877 -496L2171 -789C2410 -1029 2412 -1368 2170 -1611" +
        "C1927 -1854 1587 -1852 1347 -1612L1006 -1270C766 -1030 764 -690 1007 -448" +
        "C1070 -385 1150 -340 1278 -318Z" +
        "M1303 -1142L1170 -1007C1302 -996 1388 -957 1453 -892C1628 -717 1627 -469 1454 -296" +
        "L1127 30C953 204 707 205 532 31C357 -145 358 -391 532 -565L728 -761" +
        "C700 -824 693 -899 704 -964L410 -671C171 -431 169 -91 411 151" +
        "C654 394 994 392 1233 153L1575 -190C1815 -430 1817 -770 1574 -1012" +
        "C1511 -1075 1431 -1120 1303 -1142Z"

private const val SF_BOLT_FILL_D =
    "M280 -606C280 -567 310 -538 352 -538H917L619 272C580 375 687 430 754 346" +
        "L1663 -790C1680 -811 1689 -831 1689 -854C1689 -892 1659 -922 1617 -922H1052" +
        "L1350 -1732C1389 -1835 1282 -1890 1215 -1805L306 -670C289 -648 280 -628 280 -606Z"

private const val SF_SWITCH_2_D =
    "M727 -755H1690C1951 -755 2162 -939 2162 -1211C2162 -1483 1951 -1667 1690 -1667H727" +
        "C466 -1667 255 -1483 255 -1211C255 -939 466 -755 727 -755Z" +
        "M727 -906C553 -906 412 -1029 412 -1211C412 -1393 553 -1516 727 -1516H1690" +
        "C1864 -1516 2005 -1393 2005 -1211C2005 -1029 1864 -906 1690 -906Z" +
        "M727 -974H1018C1154 -974 1263 -1070 1263 -1211C1263 -1353 1154 -1449 1018 -1449H727" +
        "C591 -1449 482 -1353 482 -1212C482 -1070 591 -974 727 -974Z" +
        "M683 221H1734C1971 221 2162 55 2162 -190C2162 -435 1971 -601 1734 -601H683" +
        "C446 -601 255 -435 255 -190C255 55 446 221 683 221Z" +
        "M1444 68C1296 68 1177 -36 1177 -191C1177 -345 1296 -449 1444 -449H1750" +
        "C1899 -449 2017 -345 2017 -190C2017 -36 1899 68 1750 68Z"

private const val SF_PERSON_FILL_D =
    "M1097 -749C1311 -749 1497 -941 1497 -1191C1497 -1438 1311 -1621 1097 -1621" +
        "C883 -1621 697 -1434 697 -1189C697 -941 882 -749 1097 -749Z" +
        "M426 177H1767C1874 177 1938 127 1938 44C1938 -214 1615 -570 1096 -570" +
        "C578 -570 255 -214 255 44C255 127 319 177 426 177Z"

private const val SF_GLOBE_D =
    "M1199 298C1762 298 2219 -159 2219 -722C2219 -1285 1762 -1742 1199 -1742" +
        "C636 -1742 179 -1285 179 -722C179 -159 636 298 1199 298Z" +
        "M599 -1371C700 -1464 822 -1534 958 -1573C889 -1503 830 -1403 785 -1281" +
        "C713 -1304 651 -1334 599 -1371Z" +
        "M1440 -1573C1576 -1534 1698 -1464 1799 -1371C1747 -1334 1685 -1304 1613 -1281" +
        "C1568 -1403 1509 -1503 1440 -1573Z" +
        "M914 -1248C970 -1401 1048 -1511 1134 -1549V-1225C1055 -1228 982 -1236 914 -1248Z" +
        "M1265 -1549C1350 -1511 1428 -1401 1484 -1248C1416 -1236 1343 -1228 1265 -1225Z" +
        "M317 -788C331 -972 401 -1140 510 -1276C570 -1229 651 -1189 747 -1159" +
        "C718 -1047 700 -922 695 -788Z" +
        "M1703 -788C1698 -922 1680 -1047 1651 -1159C1747 -1189 1828 -1229 1888 -1276" +
        "C1997 -1140 2067 -972 2081 -788Z" +
        "M829 -788C834 -908 851 -1023 877 -1125C957 -1108 1043 -1098 1134 -1094V-788Z" +
        "M1265 -788V-1094C1355 -1098 1442 -1108 1522 -1125C1547 -1023 1564 -908 1569 -788Z" +
        "M317 -657H695C700 -520 718 -393 748 -281C653 -250 573 -211 513 -165" +
        "C402 -301 331 -471 317 -657Z" +
        "M829 -657H1134V-345C1044 -342 957 -331 878 -315C851 -419 833 -535 829 -657Z" +
        "M1265 -345V-657H1569C1565 -535 1547 -419 1520 -315C1441 -331 1355 -342 1265 -345Z" +
        "M1651 -281C1680 -393 1698 -520 1703 -657H2081C2067 -471 1996 -301 1886 -165" +
        "C1826 -211 1745 -250 1651 -281Z" +
        "M1265 -214C1342 -211 1415 -204 1482 -191C1426 -41 1349 68 1265 106Z" +
        "M916 -191C983 -204 1056 -211 1134 -214V106C1049 68 972 -42 916 -191Z" +
        "M1612 -159C1683 -136 1745 -106 1796 -70C1696 21 1575 90 1441 128" +
        "C1509 59 1568 -39 1612 -159Z" +
        "M602 -70C653 -106 715 -136 786 -159C830 -39 889 59 957 128" +
        "C823 90 702 21 602 -70Z"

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
