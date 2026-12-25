package com.bandspin.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.bandspin.platform.SystemIntegrationHelper
import com.bandspin.relay.token.ConnectionTokenCodec
import com.mifitness.miclient.auth.OtpChannel
import io.github.neoruaa.glasmio.glass.GlasmioBackdropHost
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 离线 UI 交互预览流（长按第 1 页顶部腕表徽章进入，无需真实小米账号与云端服务即可体验四屏与全部六款 HIG 弹窗）。
 */
@Composable
internal fun BandSpinOfflinePreviewFlow(
    onExitPreview: () -> Unit,
    onSwitchToLegacyUi: () -> Unit,
    toastMessage: String?,
    onShowToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var screen by remember { mutableStateOf(ActiveScreen.Login) }
    // Deliberately obvious, non-credential preview values. This flow never calls Xiaomi.
    var account by remember { mutableStateOf("preview-account") }
    var password by remember { mutableStateOf("preview-password") }
    var isCaptcha by remember { mutableStateOf(false) }
    var otpCode by remember { mutableStateOf("") }
    var captchaCode by remember { mutableStateOf("") }
    var captchaSampleIdx by remember { mutableStateOf(0) }
    var tokenText by remember { mutableStateOf("") }
    var savedToken by remember { mutableStateOf("sync_k9x2p4v7r1n8m4q") }
    var autoSync by remember { mutableStateOf(true) }
    var syncing by remember { mutableStateOf(false) }
    var tileAdded by remember { mutableStateOf(false) }
    var batteryAllowed by remember { mutableStateOf(false) }

    var showOtpSheet by remember { mutableStateOf(false) }
    var showBrowserSheet by remember { mutableStateOf(false) }
    var showLogoutAlert by remember { mutableStateOf(false) }
    var showTileAlert by remember { mutableStateOf(false) }
    var showTokenSheet by remember { mutableStateOf(false) }

    val captchaSamples = remember { listOf("K7M4", "H3R9", "W6P2") }
    val bgColor = if (screen == ActiveScreen.Home) {
        BandSpinColors.GroupedBackground
    } else {
        BandSpinColors.PlainBackground
    }

    BackHandler {
        when (screen) {
            ActiveScreen.Home -> screen = ActiveScreen.Token
            ActiveScreen.Token -> screen = ActiveScreen.Verify
            ActiveScreen.Verify -> screen = ActiveScreen.Login
            ActiveScreen.Login -> onExitPreview()
        }
    }

    GlasmioBackdropHost(sampledColor = bgColor, modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Box(modifier = Modifier.widthIn(max = 520.dp).fillMaxSize()) {
                when (screen) {
                    ActiveScreen.Login -> BandSpinLoginScreen(
                        state = LoginScreenState(
                            account = account,
                            password = password,
                            isLoading = false,
                            errorMessage = null,
                        ),
                        actions = LoginScreenActions(
                            onAccountChange = { account = it },
                            onPasswordChange = { password = it },
                            onSubmit = {
                                otpCode = ""
                                screen = ActiveScreen.Verify
                            },
                            onOpenBrowserLogin = { showBrowserSheet = true },
                            onEnterPreviewMode = onExitPreview,
                        ),
                    )
                    ActiveScreen.Verify -> BandSpinVerifyScreen(
                        state = VerifyScreenState(
                            isCaptchaMode = isCaptcha,
                            maskedTarget = maskAccountDisplay(account),
                            otpCode = otpCode,
                            captchaCode = captchaCode,
                            captchaBytes = null,
                            captchaLoading = false,
                            previewCaptchaChars = captchaSamples[captchaSampleIdx % captchaSamples.size],
                            isLoading = false,
                            errorMessage = null,
                        ),
                        actions = VerifyScreenActions(
                            onBack = { screen = ActiveScreen.Login },
                            onOtpCodeChange = { next ->
                                otpCode = next
                                if (next.length == 6) screen = ActiveScreen.Token
                            },
                            onCaptchaCodeChange = { captchaCode = it },
                            onRefreshCaptcha = { captchaSampleIdx += 1 },
                            onOpenOtpHelp = { showOtpSheet = true },
                            onSubmit = { screen = ActiveScreen.Token },
                        ),
                    )
                    ActiveScreen.Token -> BandSpinTokenScreen(
                        state = TokenScreenState(
                            tokenInput = tokenText,
                            isTokenValid = ConnectionTokenCodec.isValid(tokenText),
                            hasClipboardCandidate = true,
                            isSubmitting = false,
                            showBackButton = true,
                        ),
                        actions = TokenScreenActions(
                            onBack = { screen = ActiveScreen.Verify },
                            onTokenInputChange = { tokenText = it },
                            onPasteFromClipboard = {
                                tokenText = savedToken
                                onShowToast("已粘贴示例连接口令")
                            },
                            onSubmitOrPasteAndStart = {
                                if (tokenText.isBlank()) tokenText = savedToken
                                savedToken = tokenText.trim()
                                autoSync = true
                                screen = ActiveScreen.Home
                                onShowToast("已开启自动同步（预览）")
                            },
                            onSkipForLater = { screen = ActiveScreen.Home },
                        ),
                    )
                    ActiveScreen.Home -> BandSpinHomeScreen(
                        state = HomeScreenState(
                            visualState = when {
                                syncing -> BandSpinHomeVisualState.Syncing
                                !autoSync -> BandSpinHomeVisualState.Paused
                                else -> BandSpinHomeVisualState.Active
                            },
                            autoSyncEnabled = autoSync,
                            lastSyncCaption = if (syncing) "同步中，请稍候" else "上次更新：刚刚（预览模式）",
                            tileAdded = tileAdded,
                            tokenRowStatusText = if (savedToken.isNotBlank()) "已连接" else "未配置",
                            tokenNeedsSetup = savedToken.isBlank(),
                            accountDisplay = maskAccountDisplay(account),
                            batteryUnrestricted = batteryAllowed,
                        ),
                        actions = HomeScreenActions(
                            onAutoSyncChange = {
                                autoSync = it
                                onShowToast(if (it) "已开启后台自动同步" else "已关闭后台自动同步")
                            },
                            onSyncNowClick = {
                                scope.launch {
                                    syncing = true
                                    delay(1_100L)
                                    syncing = false
                                    onShowToast("已同步最新数据（预览）")
                                }
                            },
                            onTileRowClick = { showTileAlert = true },
                            onTokenRowClick = { showTokenSheet = true },
                            onAccountRowClick = { showLogoutAlert = true },
                            onRequestBatteryUnrestricted = {
                                batteryAllowed = !batteryAllowed
                                onShowToast(if (batteryAllowed) "已允许后台无限制运行" else "已恢复默认电池策略")
                            },
                            onSwitchToLegacyUi = onSwitchToLegacyUi,
                            onRequestLogout = { showLogoutAlert = true },
                        ),
                    )
                }
            }
            BandSpinToastHost(message = toastMessage, modifier = Modifier.fillMaxWidth())
        }

        LogoutConfirmAlert(
            visible = showLogoutAlert,
            onDismiss = { showLogoutAlert = false },
            onConfirmLogout = {
                showLogoutAlert = false
                onExitPreview()
            },
        )
        AddControlCenterTileAlert(
            visible = showTileAlert,
            onDismiss = { showTileAlert = false },
            onConfirmAdd = {
                showTileAlert = false
                tileAdded = true
                onShowToast("已添加到控制中心")
            },
        )
        OtpHelpActionSheet(
            visible = showOtpSheet,
            currentChannel = OtpChannel.Phone,
            availableChannels = listOf(OtpChannel.Phone, OtpChannel.Email),
            onDismiss = { showOtpSheet = false },
            onResendOtp = { onShowToast("验证码已重新发送") },
            onSwitchChannel = {
                isCaptcha = !isCaptcha
                onShowToast(if (isCaptcha) "已切换至图形验证码预览" else "已切换至邮箱接收验证码")
            },
            onUseBrowserLogin = { showBrowserSheet = true },
        )
        EditConnectionTokenSheet(
            visible = showTokenSheet,
            initialToken = savedToken,
            onReadClipboard = { "sync_m7q4a9c2w5e1k8p" },
            onDismiss = { showTokenSheet = false },
            onSaveToken = {
                savedToken = it
                showTokenSheet = false
                onShowToast("连接口令已更新")
            },
            onShowToast = onShowToast,
        )
        BrowserLoginPageSheet(
            visible = showBrowserSheet,
            isLoading = false,
            errorMessage = null,
            onReadClipboard = { "https://sts-hlth.io.mi.com/healthapp/sts?d=wb_preview_device_2027" },
            onOpenXiaomiLoginInBrowser = {
                SystemIntegrationHelper.openExternalBrowser(context, "https://account.xiaomi.com")
            },
            onDismiss = { showBrowserSheet = false },
            onConfirmCallbackUrl = {
                showBrowserSheet = false
                screen = ActiveScreen.Token
                onShowToast("浏览器登录验证成功（预览）")
            },
            onShowToast = onShowToast,
        )
    }
}
