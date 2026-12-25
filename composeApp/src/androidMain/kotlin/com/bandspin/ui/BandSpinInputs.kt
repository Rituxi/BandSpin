package com.bandspin.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.capsule.ContinuousRoundedRectangle
import com.kyant.shapes.Capsule
import io.github.neoruaa.glasmio.glass.GlassEmphasis
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.GlasmioButton
import io.github.neoruaa.glasmio.ui.GlasmioButtonSize
import io.github.neoruaa.glasmio.ui.GlasmioIconButton

/**
 * 登录页无描边柔灰双行账号密码输入组（`26.dp` 连续曲率圆角）。
 */
@Composable
fun SoftGroupedCredentialsCard(
    account: String,
    password: String,
    onAccountChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onSubmit: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    var passwordVisible by remember { mutableStateOf(false) }
    val passwordFocus = remember { FocusRequester() }
    val groupShape = remember { ContinuousRoundedRectangle(26.dp) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(groupShape)
            .background(BandSpinColors.FieldBackground),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(start = 18.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = account,
                onValueChange = onAccountChange,
                enabled = enabled,
                singleLine = true,
                textStyle = BandSpinTypography.Body.copy(color = BandSpinColors.LabelPrimary),
                cursorBrush = SolidColor(BandSpinColors.Blue),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Email,
                    imeAction = ImeAction.Next,
                ),
                keyboardActions = KeyboardActions(
                    onNext = { passwordFocus.requestFocus() },
                ),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (account.isEmpty()) {
                            Text(
                                text = "手机号、邮箱或小米 ID",
                                style = BandSpinTypography.Body,
                                color = BandSpinColors.LabelTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
            )
            if (account.isNotEmpty() && enabled) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { onAccountChange("") },
                    contentAlignment = Alignment.Center,
                ) {
                    BandSpinSfIcon(
                        symbol = BandSpinSfSymbol.XmarkCircleFill,
                        contentDescription = "清空",
                        size = 19.dp,
                        tint = BandSpinColors.LabelTertiary,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .height(0.5.dp)
                .background(BandSpinColors.Separator),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(start = 18.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = password,
                onValueChange = onPasswordChange,
                enabled = enabled,
                singleLine = true,
                textStyle = BandSpinTypography.Body.copy(color = BandSpinColors.LabelPrimary),
                cursorBrush = SolidColor(BandSpinColors.Blue),
                visualTransformation = if (passwordVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = { onSubmit() },
                ),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(passwordFocus),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (password.isEmpty()) {
                            Text(
                                text = "密码",
                                style = BandSpinTypography.Body,
                                color = BandSpinColors.LabelTertiary,
                            )
                        }
                        inner()
                    }
                },
            )
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(enabled = enabled, role = Role.Button) {
                        passwordVisible = !passwordVisible
                    },
                contentAlignment = Alignment.Center,
            ) {
                SfIcon(
                    systemName = if (passwordVisible) "eye.slash.fill" else "eye.fill",
                    contentDescription = if (passwordVisible) "隐藏密码" else "显示密码",
                    size = 20.dp,
                    weight = FontWeight.Medium,
                    tint = BandSpinColors.LabelTertiary,
                )
            }
        }
    }
}

/**
 * iOS 27 原生 6 位验证码槽位输入（无蓝色外框、无发光阴影，仅轻微灰底提亮 + 内部闪烁细竖光标）。
 */
@Composable
fun BorderlessOtpInput(
    code: String,
    onCodeChange: (String) -> Unit,
    enabled: Boolean = true,
    autoFocus: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var isFocused by remember { mutableStateOf(false) }

    val blinkTransition = rememberInfiniteTransition(label = "otpCaret")
    val caretAlpha by blinkTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 1_050
                1f at 0
                1f at 520
                0f at 525
                0f at 1_050
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "caretAlpha",
    )

    LaunchedEffect(autoFocus) {
        if (autoFocus) {
            focusRequester.requestFocus()
        }
    }

    val slotShape = remember { ContinuousRoundedRectangle(16.dp) }
    val activeSlotIndex = code.length.coerceAtMost(5)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = null,
                indication = null,
                enabled = enabled,
            ) {
                focusRequester.requestFocus()
                keyboard?.show()
            },
    ) {
        BasicTextField(
            value = code,
            onValueChange = { next ->
                val filtered = next.filter { it.isDigit() }.take(6)
                onCodeChange(filtered)
            },
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.NumberPassword,
                imeAction = ImeAction.Done,
            ),
            modifier = Modifier
                .size(1.dp)
                .alpha(0f)
                .focusRequester(focusRequester)
                .onFocusChanged { isFocused = it.isFocused },
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            for (index in 0 until 6) {
                val digit = code.getOrNull(index)
                val isCurrentActive = isFocused && (index == activeSlotIndex)
                val showCaret = isCurrentActive && digit == null

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(58.dp)
                        .clip(slotShape)
                        .background(
                            if (isCurrentActive) {
                                BandSpinColors.FieldBackgroundActive
                            } else {
                                BandSpinColors.FieldBackground
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (digit != null) {
                        Text(
                            text = digit.toString(),
                            style = BandSpinTypography.OtpDigit,
                            color = BandSpinColors.LabelPrimary,
                        )
                    } else if (showCaret) {
                        Box(
                            modifier = Modifier
                                .width(2.dp)
                                .height(24.dp)
                                .alpha(caretAlpha)
                                .clip(Capsule())
                                .background(BandSpinColors.Blue),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 图形验证码双层柔灰卡片（支持真实小米图片字节渲染 + 液态玻璃刷新按钮）。
 */
@Composable
fun SoftCaptchaCard(
    captchaBytes: ByteArray?,
    captchaLoading: Boolean,
    previewFallbackChars: String?,
    code: String,
    onCodeChange: (String) -> Unit,
    onRefresh: () -> Unit,
    onSubmit: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val groupShape = remember { ContinuousRoundedRectangle(26.dp) }
    val imageShape = remember { ContinuousRoundedRectangle(16.dp) }
    val decodedBitmap = remember(captchaBytes) {
        captchaBytes?.takeIf { it.isNotEmpty() }?.let { bytes ->
            runCatching {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull()
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(groupShape)
            .background(BandSpinColors.FieldBackground),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp)
                    .clip(imageShape)
                    .background(Color.White)
                    .clickable(enabled = enabled && !captchaLoading) { onRefresh() },
                contentAlignment = Alignment.Center,
            ) {
                when {
                    captchaLoading -> IosActivitySpinner(size = 20.dp)
                    decodedBitmap != null -> Image(
                        bitmap = decodedBitmap,
                        contentDescription = "图形验证码",
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        contentScale = ContentScale.Fit,
                    )
                    !previewFallbackChars.isNullOrBlank() -> Text(
                        text = previewFallbackChars.toCharArray().joinToString("  "),
                        style = BandSpinTypography.Title2.copy(
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 2.sp,
                        ),
                        color = BandSpinColors.Blue,
                    )
                    else -> Text(
                        text = "轻点加载验证码",
                        style = BandSpinTypography.Footnote,
                        color = BandSpinColors.LabelSecondary,
                    )
                }
            }

            GlasmioIconButton(
                onClick = onRefresh,
                enabled = enabled && !captchaLoading,
                size = 40.dp,
            ) {
                BandSpinSfIcon(
                    symbol = BandSpinSfSymbol.ArrowClockwise,
                    contentDescription = "刷新验证码",
                    size = 18.dp,
                    weight = SfGlyphWeight.Semibold,
                    tint = BandSpinColors.LabelPrimary,
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .height(0.5.dp)
                .background(BandSpinColors.Separator),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = code,
                onValueChange = { onCodeChange(it.trim().take(8)) },
                enabled = enabled,
                singleLine = true,
                textStyle = BandSpinTypography.Body.copy(color = BandSpinColors.LabelPrimary),
                cursorBrush = SolidColor(BandSpinColors.Blue),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (code.isEmpty()) {
                            Text(
                                text = "输入图片中的字符",
                                style = BandSpinTypography.Body,
                                color = BandSpinColors.LabelTertiary,
                            )
                        }
                        inner()
                    }
                },
            )
        }
    }
}

/**
 * 连接口令与浏览器回调链接共用的 `54.dp` 全圆角胶囊输入框。
 * - 在纯白引导页使用柔灰底色（`pureWhiteSurface = false`）+ 纯白浮起「粘贴」胶囊；
 * - 在 `#F2F2F7` 分组表单中使用纯白底色（`pureWhiteSurface = true`）+ 浅蓝底色「粘贴」胶囊。
 */
@Composable
fun TokenPillField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    showValidCheck: Boolean,
    showPastePill: Boolean,
    onPasteClick: () -> Unit,
    pureWhiteSurface: Boolean = false,
    onDone: (() -> Unit)? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val fill = when {
        pureWhiteSurface -> Color.White
        focused -> BandSpinColors.FieldBackgroundActive
        else -> BandSpinColors.FieldBackground
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(54.dp)
            .clip(Capsule())
            .background(fill)
            .padding(start = 20.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            textStyle = if (value.isNotEmpty()) {
                BandSpinTypography.MonoSubheadline.copy(color = BandSpinColors.LabelPrimary)
            } else {
                BandSpinTypography.Body.copy(color = BandSpinColors.LabelPrimary)
            },
            cursorBrush = SolidColor(BandSpinColors.Blue),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(
                onDone = { onDone?.invoke() },
            ),
            modifier = Modifier
                .weight(1f)
                .onFocusChanged { focused = it.isFocused },
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = BandSpinTypography.Body,
                            color = BandSpinColors.LabelTertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
            },
        )

        if (showValidCheck) {
            Spacer(Modifier.width(6.dp))
            BandSpinSfIcon(
                symbol = BandSpinSfSymbol.CheckmarkCircleFill,
                contentDescription = "格式有效",
                size = 21.dp,
                tint = BandSpinColors.Green,
            )
        }

        if (value.isNotEmpty() && enabled && !pureWhiteSurface) {
            Spacer(Modifier.width(2.dp))
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { onValueChange("") },
                contentAlignment = Alignment.Center,
            ) {
                BandSpinSfIcon(
                    symbol = BandSpinSfSymbol.XmarkCircleFill,
                    contentDescription = "清空",
                    size = 19.dp,
                    tint = BandSpinColors.LabelTertiary,
                )
            }
        }

        if (showPastePill) {
            Spacer(Modifier.width(6.dp))
            InlinePastePill(
                tinted = pureWhiteSurface,
                onClick = onPasteClick,
                enabled = enabled,
            )
        } else {
            Spacer(Modifier.width(10.dp))
        }
    }
}

@Composable
private fun InlinePastePill(
    tinted: Boolean,
    onClick: () -> Unit,
    enabled: Boolean,
) {
    val pillModifier = if (tinted) {
        Modifier
            .height(38.dp)
            .clip(Capsule())
            .background(BandSpinColors.TintedBluePillFill)
    } else {
        Modifier
            .height(38.dp)
            .shadow(elevation = 4.dp, shape = Capsule(), spotColor = Color(0x18000000))
            .clip(Capsule())
            .background(Color.White)
    }

    Row(
        modifier = pillModifier
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SfIcon(
            systemName = "doc.on.clipboard.fill",
            contentDescription = null,
            size = 16.dp,
            weight = FontWeight.Medium,
            tint = BandSpinColors.Blue,
        )
        Text(
            text = "粘贴",
            style = BandSpinTypography.Subheadline.copy(fontWeight = FontWeight.Medium),
            color = BandSpinColors.Blue,
        )
    }
}

/**
 * 底部主行动点液态玻璃胶囊大按钮（启用态采用 Glasmio Prominent `#0088FF` 液态玻璃材质与按压弹性形变；
 * 禁用态采用 iOS 27 标准浅灰无阴影静默态）。
 */
@Composable
fun BandSpinPrimaryCapsuleButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    if (enabled && !busy) {
        GlasmioButton(
            onClick = onClick,
            modifier = modifier.fillMaxWidth(),
            emphasis = GlassEmphasis.Prominent,
            navigationSurfaceColor = BandSpinColors.Blue,
            size = GlasmioButtonSize.Large,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                leadingIcon?.invoke()
                Text(
                    text = text,
                    style = BandSpinTypography.Headline.copy(fontWeight = FontWeight.Medium),
                    color = Color.White,
                )
            }
        }
    } else {
        val bg = if (busy) BandSpinColors.Blue.copy(alpha = 0.72f) else Color(0x29787880)
        val fg = if (busy) Color.White else Color(0x6B3C3C43)
        Row(
            modifier = modifier
                .fillMaxWidth()
                .height(50.dp)
                .clip(Capsule())
                .background(bg)
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (busy && leadingIcon == null) {
                IosActivitySpinner(size = 18.dp, tint = Color.White)
            } else {
                leadingIcon?.invoke()
            }
            Text(
                text = text,
                style = BandSpinTypography.Headline.copy(fontWeight = FontWeight.Medium),
                color = fg,
            )
        }
    }
}
