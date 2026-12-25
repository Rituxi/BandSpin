package com.bandspin.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bandspin.relay.token.ConnectionTokenCodec
import com.bandspin.relay.token.ParsedConnectionToken
import com.bettermifitness.sync.ui.login.LoginViewModel
import com.kyant.capsule.ContinuousRoundedRectangle
import com.kyant.shapes.Capsule
import com.mifitness.miclient.auth.OtpChannel
import io.github.neoruaa.glasmio.glass.GlassEmphasis
import io.github.neoruaa.glasmio.glass.LocalBlurBackdrop
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonLayout
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonRole
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonSpec
import io.github.neoruaa.glasmio.ui.GlasmioAlertDialog
import io.github.neoruaa.glasmio.ui.GlasmioBottomSheet
import io.github.neoruaa.glasmio.ui.GlasmioGroupedList
import io.github.neoruaa.glasmio.ui.GlasmioIconButton
import io.github.neoruaa.glasmio.ui.GlasmioListRow
import io.github.neoruaa.glasmio.ui.GlasmioModalSheetShape
import io.github.neoruaa.glasmio.ui.GlasmioSheetSurface
import io.github.neoruaa.glasmio.ui.GlasmioSheetValue
import io.github.neoruaa.glasmio.ui.rememberGlasmioSheetState

/**
 * 弹窗规范 2A：iOS 27 居中液态玻璃 Alert —— 退出小米账号确认（左右并排双胶囊）。
 */
@Composable
fun LogoutConfirmAlert(
    visible: Boolean,
    onDismiss: () -> Unit,
    onConfirmLogout: () -> Unit,
) {
    GlasmioAlertDialog(
        visible = visible,
        onDismissRequest = onDismiss,
        title = "退出小米账号？",
        message = "退出后将暂停同步，已填写的连接口令仍会保留。",
        buttonLayout = GlasmioAlertButtonLayout.SideBySide,
        buttons = listOf(
            GlasmioAlertButtonSpec(
                label = "取消",
                onClick = onDismiss,
                role = GlasmioAlertButtonRole.Cancel,
            ),
            GlasmioAlertButtonSpec(
                label = "退出",
                onClick = onConfirmLogout,
                role = GlasmioAlertButtonRole.Destructive,
            ),
        ),
    )
}

/**
 * 弹窗规范 2B：iOS 27 居中液态玻璃 Alert —— 添加到控制中心（带双磁贴微缩视觉预览 + 左右并排双胶囊）。
 */
@Composable
fun AddControlCenterTileAlert(
    visible: Boolean,
    onDismiss: () -> Unit,
    onConfirmAdd: () -> Unit,
) {
    val previewBoxShape = remember { ContinuousRoundedRectangle(22.dp) }
    val tileShape = remember { ContinuousRoundedRectangle(16.dp) }

    GlasmioAlertDialog(
        visible = visible,
        onDismissRequest = onDismiss,
        title = "添加到控制中心",
        message = "添加后，下拉屏幕轻点「健康同步」，即可在后台立即同步。",
        buttonLayout = GlasmioAlertButtonLayout.SideBySide,
        buttons = listOf(
            GlasmioAlertButtonSpec(
                label = "暂不",
                onClick = onDismiss,
                role = GlasmioAlertButtonRole.Cancel,
            ),
            GlasmioAlertButtonSpec(
                label = "添加",
                onClick = onConfirmAdd,
                role = GlasmioAlertButtonRole.Default,
            ),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 18.dp)
                .clip(previewBoxShape)
                .background(Color(0x17767680))
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(tileShape)
                    .background(Color.White.copy(alpha = 0.86f))
                    .padding(horizontal = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                SfIcon(
                    systemName = "wifi",
                    contentDescription = null,
                    size = 22.dp,
                    fontSize = 17.sp,
                    weight = FontWeight.SemiBold,
                    tint = BandSpinColors.LabelSecondary,
                )
                Text(
                    text = "无线局域网",
                    style = BandSpinTypography.Footnote.copy(fontWeight = FontWeight.Medium),
                    color = BandSpinColors.LabelSecondary,
                    maxLines = 1,
                )
            }

            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .shadow(elevation = 6.dp, shape = tileShape, spotColor = Color(0x660088FF))
                    .clip(tileShape)
                    .background(BandSpinColors.Blue)
                    .padding(horizontal = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                HierarchicalWatchWavesIcon(
                    tint = Color.White,
                    width = 27.dp,
                    height = 19.dp,
                )
                Text(
                    text = "健康同步",
                    style = BandSpinTypography.Footnote.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * 弹窗规范 3：iOS 27 底部悬浮液态玻璃操作表（Floating Liquid Glass Action Sheet）—— 验证码遇到问题。
 */
@Composable
fun OtpHelpActionSheet(
    visible: Boolean,
    currentChannel: OtpChannel,
    availableChannels: List<OtpChannel>,
    onDismiss: () -> Unit,
    onResendOtp: () -> Unit,
    onSwitchChannel: () -> Unit,
    onUseBrowserLogin: () -> Unit,
) {
    if (!visible) return
    val backdrop = LocalBlurBackdrop.current
    val alternateChannel = availableChannels.firstOrNull { it != currentChannel }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.22f))
                .clickable(interactionSource = null, indication = null, onClick = onDismiss)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 12.dp, vertical = 14.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            GlasmioSheetSurface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(interactionSource = null, indication = null) { /* 消费面板内部点击 */ },
                backdrop = backdrop,
                shape = GlasmioModalSheetShape,
                glassFraction = 1f,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 16.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp)
                            .padding(bottom = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "没有收到验证码？",
                            style = BandSpinTypography.Headline,
                            color = BandSpinColors.LabelPrimary,
                        )
                        Text(
                            text = "重新发送，或改用其他方式验证。",
                            style = BandSpinTypography.Subheadline,
                            color = BandSpinColors.LabelSecondary,
                        )
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        ActionSheetCapsuleButton(
                            text = "重新发送验证码",
                            onClick = {
                                onDismiss()
                                onResendOtp()
                            },
                        )
                        if (alternateChannel != null) {
                            val switchLabel = if (alternateChannel == OtpChannel.Email) {
                                "改用邮箱接收"
                            } else {
                                "改用短信接收"
                            }
                            ActionSheetCapsuleButton(
                                text = switchLabel,
                                onClick = {
                                    onDismiss()
                                    onSwitchChannel()
                                },
                            )
                        }
                        ActionSheetCapsuleButton(
                            text = "改用浏览器登录",
                            onClick = {
                                onDismiss()
                                onUseBrowserLogin()
                            },
                        )
                        ActionSheetCapsuleButton(
                            text = "取消",
                            emphasized = true,
                            onClick = onDismiss,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionSheetCapsuleButton(
    text: String,
    onClick: () -> Unit,
    emphasized: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(Capsule())
            .background(BandSpinColors.SubtleButtonFill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = BandSpinTypography.Headline.copy(
                fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = BandSpinColors.LabelPrimary,
        )
    }
}

/**
 * 弹窗规范 4A：iOS 27 半高模态表单（Half-Detent `#F2F2F7` Form Sheet）—— 编辑连接口令。
 */
@Composable
fun EditConnectionTokenSheet(
    visible: Boolean,
    initialToken: String,
    onReadClipboard: () -> String?,
    onDismiss: () -> Unit,
    onSaveToken: (String) -> Unit,
    onShowToast: (String) -> Unit,
) {
    val sheetState = rememberGlasmioSheetState(
        skipPartiallyExpanded = false,
        initialValue = GlasmioSheetValue.Medium,
    )
    var draft by remember(visible, initialToken) { mutableStateOf(initialToken) }
    LaunchedEffect(visible, initialToken) {
        if (visible) draft = initialToken
    }
    val parsed = ConnectionTokenCodec.parse(draft)
    val clearing = initialToken.isNotBlank() && draft.isBlank()
    val canSave = parsed != null || clearing

    GlasmioBottomSheet(
        visible = visible,
        onDismissRequest = onDismiss,
        skipPartiallyExpanded = false,
        sheetState = sheetState,
        title = "连接口令",
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
        ) {
            SheetHeaderBar(
                title = "连接口令",
                confirmEnabled = canSave,
                onCancel = onDismiss,
                onConfirm = {
                    if (canSave) {
                        onSaveToken(draft.trim())
                    }
                },
            )

            Spacer(Modifier.height(20.dp))

            Text(
                text = "同步口令",
                style = BandSpinTypography.Footnote,
                color = BandSpinColors.LabelSecondary,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            )
            Spacer(Modifier.height(4.dp))

            TokenPillField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = "粘贴连接口令或同步地址",
                showValidCheck = parsed != null,
                showPastePill = true,
                pureWhiteSurface = true,
                onPasteClick = {
                    val clip = onReadClipboard()?.trim()
                    if (!clip.isNullOrEmpty()) {
                        draft = clip
                        onShowToast("已从剪贴板粘贴")
                    } else {
                        onShowToast("剪贴板暂无内容")
                    }
                },
                onDone = {
                    if (canSave) onSaveToken(draft.trim())
                },
            )

            Text(
                text = when {
                    clearing -> "保存后停止投递，保留本机数据。"
                    parsed is ParsedConnectionToken.RemoteEndpoint ->
                        "下次同步将向 ${parsed.maskedLabel} 发送健康数据。清空并保存可停止投递。"
                    else -> "支持短连接口令或标准 HTTPS 同步地址。保存后下次同步立即生效。"
                },
                style = BandSpinTypography.Footnote,
                color = BandSpinColors.LabelSecondary,
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp),
            )
        }
    }
}

/**
 * 弹窗规范 4B：iOS 27 全高分组模态表单（Full-Height `#F2F2F7` Page Sheet）—— 浏览器登录兜底。
 */
@Composable
fun BrowserLoginPageSheet(
    visible: Boolean,
    isLoading: Boolean,
    errorMessage: String?,
    onReadClipboard: () -> String?,
    onOpenXiaomiLoginInBrowser: () -> Unit,
    onDismiss: () -> Unit,
    onConfirmCallbackUrl: (String) -> Unit,
    onShowToast: (String) -> Unit,
) {
    val sheetState = rememberGlasmioSheetState(
        skipPartiallyExpanded = true,
        initialValue = GlasmioSheetValue.Large,
    )
    var callbackUrl by remember(visible) { mutableStateOf("") }
    val hasValidStsUrl = remember(callbackUrl) {
        LoginViewModel.extractDeviceId(callbackUrl).isNotBlank()
    }

    GlasmioBottomSheet(
        visible = visible,
        onDismissRequest = onDismiss,
        skipPartiallyExpanded = true,
        sheetState = sheetState,
        title = "浏览器登录",
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
        ) {
            SheetHeaderBar(
                title = "浏览器登录",
                confirmEnabled = hasValidStsUrl && !isLoading,
                onCancel = onDismiss,
                onConfirm = {
                    if (hasValidStsUrl && !isLoading) {
                        onConfirmCallbackUrl(callbackUrl.trim())
                    }
                },
            )

            Spacer(Modifier.height(22.dp))

            Text(
                text = "第 1 步",
                style = BandSpinTypography.Footnote,
                color = BandSpinColors.LabelSecondary,
                modifier = Modifier.padding(horizontal = 14.dp),
            )
            Spacer(Modifier.height(8.dp))

            GlasmioGroupedList {
                GlasmioListRow(
                    title = "打开小米登录页",
                    showTopSeparator = false,
                    showDisclosure = false,
                    onClick = onOpenXiaomiLoginInBrowser,
                    leading = {
                        SquircleRowBadge(palette = RowBadgePalette.Blue) {
                            BandSpinSfIcon(
                                symbol = BandSpinSfSymbol.Globe,
                                contentDescription = null,
                                size = 21.5.dp,
                                weight = SfGlyphWeight.Regular,
                                tint = Color.White,
                            )
                        }
                    },
                    trailing = {
                        SfIcon(
                            systemName = "arrow.up.right",
                            contentDescription = null,
                            size = 15.dp,
                            weight = FontWeight.SemiBold,
                            tint = BandSpinColors.LabelTertiary,
                        )
                    },
                )
            }

            Spacer(Modifier.height(22.dp))

            Text(
                text = "第 2 步",
                style = BandSpinTypography.Footnote,
                color = BandSpinColors.LabelSecondary,
                modifier = Modifier.padding(horizontal = 14.dp),
            )
            Spacer(Modifier.height(8.dp))

            TokenPillField(
                value = callbackUrl,
                onValueChange = { callbackUrl = it },
                placeholder = "粘贴登录完成后的链接",
                showValidCheck = hasValidStsUrl,
                showPastePill = true,
                pureWhiteSurface = true,
                enabled = !isLoading,
                onPasteClick = {
                    val clip = onReadClipboard()?.trim()
                    if (!clip.isNullOrEmpty()) {
                        callbackUrl = clip
                        onShowToast("已粘贴回调链接")
                    } else {
                        onShowToast("剪贴板暂无内容")
                    }
                },
                onDone = {
                    if (hasValidStsUrl && !isLoading) {
                        onConfirmCallbackUrl(callbackUrl.trim())
                    }
                },
            )

            Text(
                text = "在系统浏览器完成登录后，复制跳转页面的完整链接粘贴到此处，轻点右上角「✓」完成登录。",
                style = BandSpinTypography.Footnote,
                color = BandSpinColors.LabelSecondary,
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp),
            )

            if (!errorMessage.isNullOrBlank()) {
                Text(
                    text = errorMessage,
                    style = BandSpinTypography.Footnote,
                    color = BandSpinColors.Red,
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun SheetHeaderBar(
    title: String,
    confirmEnabled: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlasmioIconButton(
            onClick = onCancel,
            size = 44.dp,
        ) {
            BandSpinSfIcon(
                symbol = BandSpinSfSymbol.Xmark,
                contentDescription = "关闭",
                size = 16.5.dp,
                weight = SfGlyphWeight.Semibold,
                tint = BandSpinColors.LabelPrimary,
            )
        }

        Text(
            text = title,
            style = BandSpinTypography.Headline,
            color = BandSpinColors.LabelPrimary,
        )

        if (confirmEnabled) {
            GlasmioIconButton(
                onClick = onConfirm,
                size = 44.dp,
                emphasis = GlassEmphasis.Prominent,
                navigationSurfaceColor = BandSpinColors.Blue,
            ) {
                BandSpinSfIcon(
                    symbol = BandSpinSfSymbol.Checkmark,
                    contentDescription = "完成",
                    size = 17.5.dp,
                    weight = SfGlyphWeight.Semibold,
                    tint = Color.White,
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(Color(0x1F787880)),
                contentAlignment = Alignment.Center,
            ) {
                BandSpinSfIcon(
                    symbol = BandSpinSfSymbol.Checkmark,
                    contentDescription = "完成",
                    size = 17.5.dp,
                    weight = SfGlyphWeight.Semibold,
                    tint = Color(0x573C3C43),
                )
            }
        }
    }
}
