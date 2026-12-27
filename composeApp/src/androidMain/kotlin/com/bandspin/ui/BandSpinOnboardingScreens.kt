package com.bandspin.ui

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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.bandspin.update.UpdateViewModel
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.GlasmioIconButton

internal enum class ActiveScreen(val order: Int) {
    Login(0),
    Verify(1),
    Token(2),
    Home(3),
}

data class LoginScreenState(
    val account: String,
    val password: String,
    val isLoading: Boolean,
    val errorMessage: String?,
)

data class LoginScreenActions(
    val onAccountChange: (String) -> Unit,
    val onPasswordChange: (String) -> Unit,
    val onSubmit: () -> Unit,
    val onOpenBrowserLogin: () -> Unit,
    val onEnterPreviewMode: () -> Unit,
)

data class VerifyScreenState(
    val isCaptchaMode: Boolean,
    val maskedTarget: String,
    val otpCode: String,
    val captchaCode: String,
    val captchaBytes: ByteArray?,
    val captchaLoading: Boolean,
    val previewCaptchaChars: String?,
    val isLoading: Boolean,
    val errorMessage: String?,
)

data class VerifyScreenActions(
    val onBack: () -> Unit,
    val onOtpCodeChange: (String) -> Unit,
    val onCaptchaCodeChange: (String) -> Unit,
    val onRefreshCaptcha: () -> Unit,
    val onOpenOtpHelp: () -> Unit,
    val onSubmit: () -> Unit,
)

data class TokenScreenState(
    val tokenInput: String,
    val isTokenValid: Boolean,
    val hasClipboardCandidate: Boolean,
    val isSubmitting: Boolean,
    val showBackButton: Boolean,
    val isCustomReceiver: Boolean = false,
)

data class TokenScreenActions(
    val onBack: () -> Unit,
    val onTokenInputChange: (String) -> Unit,
    val onPasteFromClipboard: () -> Unit,
    val onSubmitOrPasteAndStart: () -> Unit,
    val onSkipForLater: () -> Unit,
)

/** 登录页面。 */
@Composable
fun BandSpinLoginScreen(
    state: LoginScreenState,
    actions: LoginScreenActions,
    modifier: Modifier = Modifier,
) {
    val canSubmit = state.account.trim().isNotEmpty() && state.password.isNotEmpty()
    val updates = viewModel<UpdateViewModel>()

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, top = 6.dp, bottom = 28.dp),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().height(46.dp),
            contentAlignment = Alignment.CenterEnd,
        ) {
            Text(
                text = "检查更新",
                style = BandSpinTypography.Callout,
                color = BandSpinColors.Blue,
                modifier = Modifier
                    .clickable(enabled = !state.isLoading, role = Role.Button) { updates.check(manual = true) }
                    .padding(horizontal = 4.dp, vertical = 12.dp),
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp, bottom = 26.dp),
            contentAlignment = Alignment.Center,
        ) {
            OnboardingHaloEmblem(onLongPress = actions.onEnterPreviewMode) {
                HierarchicalWatchWavesIcon(
                    tint = BandSpinColors.Blue,
                    width = 56.dp,
                    height = 38.dp,
                )
            }
        }

        Text(
            text = "小米账号",
            style = BandSpinTypography.Title1,
            color = BandSpinColors.LabelPrimary,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "登录后即可读取你的手环睡眠、心率与活动数据。",
            style = BandSpinTypography.Title3,
            color = BandSpinColors.LabelSecondary,
        )
        Spacer(Modifier.height(28.dp))

        SoftGroupedCredentialsCard(
            account = state.account,
            password = state.password,
            onAccountChange = actions.onAccountChange,
            onPasswordChange = actions.onPasswordChange,
            onSubmit = { if (canSubmit && !state.isLoading) actions.onSubmit() },
            enabled = !state.isLoading,
        )

        if (!state.errorMessage.isNullOrBlank()) {
            Text(
                text = state.errorMessage,
                style = BandSpinTypography.Footnote,
                color = BandSpinColors.Red,
                modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 10.dp),
            )
        }

        Text(
            text = "改用浏览器登录",
            style = BandSpinTypography.Callout,
            color = BandSpinColors.Blue,
            modifier = Modifier
                .padding(top = 14.dp, start = 2.dp, bottom = 4.dp)
                .clickable(
                    enabled = !state.isLoading,
                    role = Role.Button,
                    onClick = actions.onOpenBrowserLogin,
                ),
        )

        Spacer(modifier = Modifier.weight(1f, fill = true))
        Spacer(Modifier.height(24.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp)
                .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HierarchicalPrivacyPeopleIcon(
                tint = BandSpinColors.Blue,
                width = 34.dp,
                height = 24.dp,
            )
            Text(
                text = "你的小米账号仅保存在本机，用于直接拉取手环健康数据，不会上传至其他服务器。",
                style = BandSpinTypography.Caption1,
                color = BandSpinColors.LabelSecondary,
            )
        }

        BandSpinPrimaryCapsuleButton(
            text = if (state.isLoading) "正在验证…" else "继续",
            onClick = actions.onSubmit,
            enabled = canSubmit,
            busy = state.isLoading,
        )
    }
}

/** 验证页面。 */
@Composable
fun BandSpinVerifyScreen(
    state: VerifyScreenState,
    actions: VerifyScreenActions,
    modifier: Modifier = Modifier,
) {
    val canSubmit = if (state.isCaptchaMode) {
        state.captchaCode.trim().length >= 3
    } else {
        state.otpCode.length == 6
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, top = 6.dp, bottom = 28.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlasmioIconButton(
                onClick = actions.onBack,
                size = 44.dp,
            ) {
                BandSpinSfIcon(
                    symbol = BandSpinSfSymbol.ChevronLeft,
                    contentDescription = "返回",
                    size = 17.dp,
                    weight = SfGlyphWeight.Semibold,
                    tint = BandSpinColors.LabelPrimary,
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp, bottom = 26.dp),
            contentAlignment = Alignment.Center,
        ) {
            OnboardingHaloEmblem {
                SfIcon(
                    systemName = "lock.shield.fill",
                    contentDescription = null,
                    size = 44.dp,
                    weight = FontWeight.Medium,
                    tint = BandSpinColors.Blue,
                )
            }
        }

        Text(
            text = if (state.isCaptchaMode) "图形验证" else "安全验证",
            style = BandSpinTypography.Title1,
            color = BandSpinColors.LabelPrimary,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = if (state.isCaptchaMode) {
                "请输入下方图片中的字符以继续登录。"
            } else {
                val target = state.maskedTarget.ifBlank { "你的绑定手机或邮箱" }
                "验证码已发送至 $target。"
            },
            style = BandSpinTypography.Title3,
            color = BandSpinColors.LabelSecondary,
        )
        Spacer(Modifier.height(28.dp))

        if (state.isCaptchaMode) {
            SoftCaptchaCard(
                captchaBytes = state.captchaBytes,
                captchaLoading = state.captchaLoading,
                previewFallbackChars = state.previewCaptchaChars,
                code = state.captchaCode,
                onCodeChange = actions.onCaptchaCodeChange,
                onRefresh = actions.onRefreshCaptcha,
                onSubmit = { if (canSubmit && !state.isLoading) actions.onSubmit() },
                enabled = !state.isLoading,
            )
        } else {
            BorderlessOtpInput(
                code = state.otpCode,
                onCodeChange = actions.onOtpCodeChange,
                enabled = !state.isLoading,
            )
            Text(
                text = "没有收到验证码？",
                style = BandSpinTypography.Callout,
                color = BandSpinColors.Blue,
                modifier = Modifier
                    .padding(top = 14.dp, start = 2.dp, bottom = 4.dp)
                    .clickable(
                        enabled = !state.isLoading,
                        role = Role.Button,
                        onClick = actions.onOpenOtpHelp,
                    ),
            )
        }

        if (!state.errorMessage.isNullOrBlank()) {
            Text(
                text = state.errorMessage,
                style = BandSpinTypography.Footnote,
                color = BandSpinColors.Red,
                modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 10.dp),
            )
        }

        Spacer(modifier = Modifier.weight(1f, fill = true))
        Spacer(Modifier.height(24.dp))

        BandSpinPrimaryCapsuleButton(
            text = if (state.isLoading) "正在验证…" else "继续",
            onClick = actions.onSubmit,
            enabled = canSubmit,
            busy = state.isLoading,
        )
    }
}

/** 连接口令页面。 */
@Composable
fun BandSpinTokenScreen(
    state: TokenScreenState,
    actions: TokenScreenActions,
    modifier: Modifier = Modifier,
) {
    val trimmed = state.tokenInput.trim()
    val canProceed = state.isTokenValid || (trimmed.isEmpty() && state.hasClipboardCandidate)
    val ctaLabel = when {
        state.isSubmitting -> "正在连接…"
        trimmed.isEmpty() && state.hasClipboardCandidate -> "粘贴并连接"
        else -> "连接并同步"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, top = 6.dp, bottom = 28.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.showBackButton) {
                GlasmioIconButton(
                    onClick = actions.onBack,
                    size = 44.dp,
                ) {
                    BandSpinSfIcon(
                        symbol = BandSpinSfSymbol.ChevronLeft,
                        contentDescription = "返回",
                        size = 17.dp,
                        weight = SfGlyphWeight.Semibold,
                        tint = BandSpinColors.LabelPrimary,
                    )
                }
            } else {
                Spacer(Modifier.height(44.dp))
            }

            Text(
                text = "稍后配置",
                style = BandSpinTypography.Callout,
                color = BandSpinColors.Blue,
                modifier = Modifier
                    .padding(horizontal = 4.dp, vertical = 8.dp)
                    .clickable(
                        enabled = !state.isSubmitting,
                        role = Role.Button,
                        onClick = actions.onSkipForLater,
                    ),
            )
        }

        if (!WindowInsets.isImeVisible) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp, bottom = 26.dp),
                contentAlignment = Alignment.Center,
            ) {
                OnboardingHaloEmblem {
                    BandSpinSfIcon(
                        symbol = BandSpinSfSymbol.Link,
                        contentDescription = null,
                        size = 42.dp,
                        weight = SfGlyphWeight.Medium,
                        tint = BandSpinColors.Blue,
                    )
                }
            }
        }

        Text(
            text = "连接口令",
            style = BandSpinTypography.Title1,
            color = BandSpinColors.LabelPrimary,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "输入口令，开启云端同步。",
            style = BandSpinTypography.Title3,
            color = BandSpinColors.LabelSecondary,
        )
        Spacer(Modifier.height(28.dp))

        TokenPillField(
            value = state.tokenInput,
            onValueChange = actions.onTokenInputChange,
            placeholder = "连接口令或同步地址",
            showValidCheck = state.isTokenValid,
            showPastePill = trimmed.isEmpty() && state.hasClipboardCandidate,
            onPasteClick = actions.onPasteFromClipboard,
            pureWhiteSurface = false,
            onDone = { if (canProceed && !state.isSubmitting) actions.onSubmitOrPasteAndStart() },
            enabled = !state.isSubmitting,
        )

        Text(
            text = if (state.isCustomReceiver) {
                "健康数据将发送到自定义接收端，请仅使用可信口令。"
            } else {
                "选择「稍后配置」可仅同步到本机。"
            },
            style = BandSpinTypography.Footnote,
            color = BandSpinColors.LabelSecondary,
            modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 12.dp),
        )

        Spacer(modifier = Modifier.weight(1f, fill = true))
        Spacer(Modifier.height(24.dp))

        BandSpinPrimaryCapsuleButton(
            text = ctaLabel,
            onClick = actions.onSubmitOrPasteAndStart,
            enabled = canProceed,
            busy = state.isSubmitting,
        )
    }
}
