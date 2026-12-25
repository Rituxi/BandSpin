package com.bandspin.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bandspin.platform.SystemIntegrationHelper
import com.bandspin.platform.TileAddOutcome
import com.bandspin.relay.BandSpinRelayCoordinator
import com.bandspin.relay.ledger.DeliveryLedgerStore
import com.bandspin.relay.ledger.PersistedRelayData
import com.bandspin.relay.ledger.RelaySettingsSnapshot
import com.bandspin.relay.model.DailyPacket
import com.bandspin.relay.model.WearableSyncSchema
import com.bandspin.relay.token.ConnectionTokenCodec
import com.bandspin.relay.token.ParsedConnectionToken
import com.bettermifitness.sync.App
import com.bettermifitness.sync.AutoSyncPlatform
import com.bettermifitness.sync.AutoSyncSchedule
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.preferences.SyncPreferences
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.navigation.AuthBootstrap
import com.bettermifitness.sync.navigation.AuthBootstrapGate
import com.bettermifitness.sync.navigation.restoreAuth
import com.bettermifitness.sync.notifications.AppNotificationKind
import com.bettermifitness.sync.notifications.NotificationNavigation
import com.bettermifitness.sync.sync.SyncCoordinator
import com.bettermifitness.sync.sync.SyncOutcome
import com.bettermifitness.sync.ui.login.LoginStep
import com.bettermifitness.sync.ui.login.LoginViewModel
import com.bettermifitness.sync.util.RelativeTime
import com.kyant.shapes.Capsule
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.defaultGlassColors
import io.github.neoruaa.glasmio.core.glasmioColorScheme
import io.github.neoruaa.glasmio.glass.GlasmioBackdropHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel

private data class LiveScaffoldContext(
    val activeScreen: ActiveScreen,
    val bgColor: Color,
    val prefsAutoSync: Boolean,
    val lastSyncIso: String?,
    val lastSyncStatus: String?,
    val busySyncing: Boolean,
    val accountLabel: String,
    val clipboardText: String?,
    val batteryUnrestricted: Boolean,
    val toastMessage: String?,
)

private data class LiveScaffoldCallbacks(
    val onShowToast: (String) -> Unit,
    val onEnterPreviewMode: () -> Unit,
    val onToggleAutoSync: (Boolean) -> Unit,
    val onTriggerSync: () -> Unit,
    val saveToken: suspend (String) -> Boolean,
    val onPerformLogout: () -> Unit,
    val onCopyLatestPacketSample: () -> Unit,
)

/**
 * BandSpin 根界面：默认呈现 iOS 27 HIG 液态玻璃四屏界面，支持随时切换上游原版界面或进入离线 UI 预览流。
 */
@Composable
fun BandSpinRoot() {
    val ledgerStore = koinInject<DeliveryLedgerStore>()
    val data by ledgerStore.snapshot.collectAsState()
    val scope = rememberCoroutineScope()
    val relayData = data ?: return

    if (relayData.useLegacyUi) {
        LegacyUiHostWithReturnPill(
            onReturnToBandSpinUi = {
                scope.launch { ledgerStore.setUseLegacyUi(false) }
            },
        )
        return
    }

    var previewMode by remember { mutableStateOf(false) }
    var toastMessage by remember { mutableStateOf<String?>(null) }
    var toastNonce by remember { mutableStateOf(0) }
    val showToast: (String) -> Unit = { msg ->
        toastMessage = msg
        toastNonce += 1
    }

    LaunchedEffect(toastNonce) {
        if (toastMessage != null) {
            delay(2_200L)
            toastMessage = null
        }
    }

    val colorScheme = remember { glasmioColorScheme(isDark = false, accent = BandSpinColors.Blue) }
    val glassColors = remember { defaultGlassColors(isDark = false, accent = BandSpinColors.Blue) }

    GlasmioTheme(
        isDark = false,
        colorScheme = colorScheme,
        colors = glassColors,
    ) {
        if (previewMode) {
            BandSpinOfflinePreviewFlow(
                onExitPreview = {
                    previewMode = false
                    showToast("已退出预览模式")
                },
                onSwitchToLegacyUi = {
                    previewMode = false
                    scope.launch { ledgerStore.setUseLegacyUi(true) }
                },
                toastMessage = toastMessage,
                onShowToast = showToast,
            )
        } else {
            BandSpinLiveFlow(
                ledgerStore = ledgerStore,
                relayData = relayData,
                toastMessage = toastMessage,
                onShowToast = showToast,
                onEnterPreviewMode = {
                    previewMode = true
                    showToast("已进入 UI 交互预览模式")
                },
            )
        }
    }
}

@Composable
private fun LegacyUiHostWithReturnPill(
    onReturnToBandSpinUi: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        App()
        Row(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 16.dp, bottom = 16.dp)
                .shadow(elevation = 8.dp, shape = Capsule(), spotColor = Color(0x40000000))
                .clip(Capsule())
                .background(BandSpinColors.Blue)
                .clickable(role = Role.Button, onClick = onReturnToBandSpinUi)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "返回新版界面",
                style = BandSpinTypography.Footnote.copy(fontWeight = FontWeight.SemiBold),
                color = Color.White,
            )
        }
    }
}

@Composable
private fun BandSpinLiveFlow(
    ledgerStore: DeliveryLedgerStore,
    relayData: PersistedRelayData,
    toastMessage: String?,
    onShowToast: (String) -> Unit,
    onEnterPreviewMode: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val tokenStore = koinInject<TokenStore>()
    val sessionManager = koinInject<MiSessionManager>()
    val syncPreferences = koinInject<SyncPreferences>()
    val syncCoordinator = koinInject<SyncCoordinator>()
    val relayCoordinator = koinInject<BandSpinRelayCoordinator>()
    val loginViewModel = koinViewModel<LoginViewModel>()

    val loginState by loginViewModel.uiState.collectAsState()
    val prefsSnap by syncPreferences.snapshot.collectAsState()
    val isSyncing by syncCoordinator.isRunning.collectAsState()
    val isRelaying by relayCoordinator.isRelaying.collectAsState()
    val lastSyncStatus by syncPreferences.lastSyncStatus.collectAsState(initial = null)

    var authStage by remember {
        mutableStateOf(
            if (sessionManager.isActive) AuthBootstrap.LoggedIn else AuthBootstrap.Loading,
        )
    }
    var accountLabel by remember { mutableStateOf("") }
    var batteryUnrestricted by remember {
        mutableStateOf(SystemIntegrationHelper.isIgnoringBatteryOptimizations(context))
    }

    LaunchedEffect(Unit) {
        authStage = restoreAuth(sessionManager, tokenStore)
        accountLabel = resolveAccountLabel(sessionManager, tokenStore, loginState.email)
        AuthBootstrapGate.ready = true
    }

    val notification = NotificationNavigation.destination
    LaunchedEffect(notification, authStage) {
        if (authStage == AuthBootstrap.Loading || notification == null) return@LaunchedEffect
        NotificationNavigation.consume()
        if (notification == AppNotificationKind.DESTINATION_LOGIN) authStage = AuthBootstrap.LoggedOut
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = SystemIntegrationHelper.isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(loginState.loginSucceeded) {
        if (loginState.loginSucceeded) {
            loginViewModel.consumeLoginSuccess()
            accountLabel = resolveAccountLabel(sessionManager, tokenStore, loginState.email)
            authStage = AuthBootstrap.LoggedIn
            onShowToast("小米账号已连接")
        }
    }

    LaunchedEffect(syncCoordinator) {
        syncCoordinator.completedOutcomes.collect { completed ->
            if (!completed.recordAsBackground) {
                when (completed.outcome) {
                    is SyncOutcome.Success -> onShowToast("已同步最新手环数据")
                    is SyncOutcome.PartialSuccess -> onShowToast("已完成部分数据同步")
                    is SyncOutcome.NotLoggedIn -> onShowToast("小米登录已过期，请重新验证")
                    is SyncOutcome.Failed -> onShowToast("同步遇到网络波动，请稍后重试")
                    else -> Unit
                }
            }
        }
    }

    if (authStage == AuthBootstrap.Loading) {
        Box(modifier = Modifier.fillMaxSize().background(BandSpinColors.PlainBackground))
        return
    }

    val accountId = sessionManager.activeUserIdOrNull.takeIf { authStage == AuthBootstrap.LoggedIn }
    val relaySettings = relayData.settingsFor(accountId)
    val activeScreen = when {
        authStage == AuthBootstrap.LoggedOut -> when (loginState.step) {
            LoginStep.Otp, LoginStep.Captcha -> ActiveScreen.Verify
            else -> ActiveScreen.Login
        }
        accountId != null && !relaySettings.account.tokenOnboardingCompleted -> ActiveScreen.Token
        else -> ActiveScreen.Home
    }

    var clipboardText by remember(accountId, activeScreen) { mutableStateOf<String?>(null) }
    if (activeScreen == ActiveScreen.Token) {
        DisposableEffect(lifecycleOwner, context, accountId) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    clipboardText = SystemIntegrationHelper.readClipboardPlainText(context)
                        ?.takeIf(ConnectionTokenCodec::looksLikeClipboardCandidate)
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    val scaffoldCtx = LiveScaffoldContext(
        activeScreen = activeScreen,
        bgColor = if (activeScreen == ActiveScreen.Home) {
            BandSpinColors.GroupedBackground
        } else {
            BandSpinColors.PlainBackground
        },
        prefsAutoSync = prefsSnap.autoSync,
        lastSyncIso = prefsSnap.lastSyncTime ?: prefsSnap.lastBackgroundSyncTime,
        lastSyncStatus = lastSyncStatus,
        busySyncing = isSyncing || isRelaying,
        accountLabel = accountLabel,
        clipboardText = clipboardText,
        batteryUnrestricted = batteryUnrestricted,
        toastMessage = toastMessage,
    )

    val callbacks = LiveScaffoldCallbacks(
        onShowToast = onShowToast,
        onEnterPreviewMode = onEnterPreviewMode,
        onToggleAutoSync = { enabled ->
            scope.launch {
                syncPreferences.setAutoSync(enabled)
                AutoSyncSchedule.restore()
                onShowToast(if (enabled) "已开启后台自动同步" else "已关闭后台自动同步")
            }
        },
        onTriggerSync = {
            scope.launch {
                if (!syncCoordinator.isRunning.value) {
                    syncCoordinator.run(
                        requestHealthPermissions = false,
                        resetProgress = true,
                        userInitiated = true,
                        expectedUserId = accountId,
                    )
                }
            }
        },
        saveToken = { token ->
            if (accountId == null || sessionManager.activeUserIdOrNull != accountId) {
                onShowToast("请重新登录小米账号")
                false
            } else {
                try {
                    ledgerStore.saveConnectionToken(accountId, token)
                    sessionManager.activeUserIdOrNull == accountId
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    onShowToast("配置保存失败，请重试")
                    false
                }
            }
        },
        onPerformLogout = {
            scope.launch {
                val cleared = try {
                    tokenStore.clear()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                } finally {
                    sessionManager.clear()
                }
                if (!cleared) {
                    onShowToast("退出失败，请重试")
                    return@launch
                }
                AutoSyncPlatform.cancelManualSync()
                loginViewModel.onPasswordChange("")
                loginViewModel.goBackToCredentials()
                accountLabel = ""
                authStage = AuthBootstrap.LoggedOut
                onShowToast("已退出小米账号")
            }
        },
        onCopyLatestPacketSample = {
            scope.launch {
                val latest = try {
                    accountId?.let { relayCoordinator.latestPacketForCopy(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    onShowToast("读取本机数据失败，请重试")
                    return@launch
                }
                if (sessionManager.activeUserIdOrNull != accountId) return@launch
                if (latest == null) {
                    onShowToast("本地暂无已聚合的手环数据，请先同步一次")
                } else {
                    val jsonText = WearableSyncSchema.json.encodeToString(DailyPacket.serializer(), latest)
                    val copied = SystemIntegrationHelper.copyPlainTextToClipboard(
                        context = context,
                        label = "BandSpin DailyPacket (${latest.date})",
                        text = jsonText,
                    )
                    if (copied) {
                        val sizeBytes = jsonText.encodeToByteArray().size
                        onShowToast("已复制 ${latest.date} 数据包 JSON（${sizeBytes} B）")
                    }
                }
            }
        },
    )

    BandSpinLiveScaffold(
        ctx = scaffoldCtx,
        loginViewModel = loginViewModel,
        ledgerStore = ledgerStore,
        relaySettings = relaySettings,
        callbacks = callbacks,
    )
}

@Composable
private fun BandSpinLiveScaffold(
    ctx: LiveScaffoldContext,
    loginViewModel: LoginViewModel,
    ledgerStore: DeliveryLedgerStore,
    relaySettings: RelaySettingsSnapshot,
    callbacks: LiveScaffoldCallbacks,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val loginState by loginViewModel.uiState.collectAsState()

    var otpInput by remember(loginState.step) { mutableStateOf("") }
    var captchaInput by remember(loginState.step, loginState.captchaIck) { mutableStateOf("") }
    var tokenDraft by remember(relaySettings.accountId, relaySettings.account.rawConnectionToken) {
        mutableStateOf(relaySettings.account.rawConnectionToken)
    }
    var tokenSubmitting by remember { mutableStateOf(false) }

    var showOtpHelpSheet by remember { mutableStateOf(false) }
    var manualBrowserSheet by remember { mutableStateOf(false) }
    var showLogoutAlert by remember { mutableStateOf(false) }
    var showTileAlert by remember { mutableStateOf(false) }
    var showEditTokenSheet by remember { mutableStateOf(false) }

    val browserSheetVisible = manualBrowserSheet || loginState.step == LoginStep.BrowserFallback

    BackHandler(enabled = ctx.activeScreen == ActiveScreen.Verify) {
        if (loginState.step == LoginStep.Captcha) {
            loginViewModel.goBackFromCaptcha()
        } else {
            loginViewModel.goBackToCredentials()
        }
    }

    GlasmioBackdropHost(sampledColor = ctx.bgColor, modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            AnimatedContent(
                targetState = ctx.activeScreen,
                transitionSpec = {
                    val forward = targetState.order >= initialState.order
                    val enter = slideInHorizontally(tween(300)) { if (forward) it / 5 else -it / 5 } +
                        fadeIn(tween(240))
                    val exit = slideOutHorizontally(tween(260)) { if (forward) -it / 6 else it / 6 } +
                        fadeOut(tween(180))
                    enter togetherWith exit
                },
                modifier = Modifier.widthIn(max = 520.dp).fillMaxSize(),
                label = "BandSpinScreenNav",
            ) { screen ->
                when (screen) {
                    ActiveScreen.Login -> BandSpinLoginScreen(
                        state = LoginScreenState(
                            account = loginState.email,
                            password = loginState.password,
                            isLoading = loginState.isLoading,
                            errorMessage = loginState.errorMessage,
                        ),
                        actions = LoginScreenActions(
                            onAccountChange = loginViewModel::onEmailChange,
                            onPasswordChange = loginViewModel::onPasswordChange,
                            onSubmit = { loginViewModel.signIn(loginState.password) },
                            onOpenBrowserLogin = { manualBrowserSheet = true },
                            onEnterPreviewMode = callbacks.onEnterPreviewMode,
                        ),
                    )
                    ActiveScreen.Verify -> BandSpinVerifyScreen(
                        state = VerifyScreenState(
                            isCaptchaMode = loginState.step == LoginStep.Captcha,
                            maskedTarget = loginState.otpMaskedTarget,
                            otpCode = otpInput,
                            captchaCode = captchaInput,
                            captchaBytes = loginState.captchaImage,
                            captchaLoading = loginState.captchaLoading,
                            previewCaptchaChars = null,
                            isLoading = loginState.isLoading,
                            errorMessage = loginState.errorMessage,
                        ),
                        actions = VerifyScreenActions(
                            onBack = {
                                if (loginState.step == LoginStep.Captcha) {
                                    loginViewModel.goBackFromCaptcha()
                                } else {
                                    loginViewModel.goBackToCredentials()
                                }
                            },
                            onOtpCodeChange = { next ->
                                otpInput = next
                                if (next.length == 6 && !loginState.isLoading) {
                                    loginViewModel.verifyOtp(next)
                                }
                            },
                            onCaptchaCodeChange = { captchaInput = it },
                            onRefreshCaptcha = loginViewModel::refreshCaptcha,
                            onOpenOtpHelp = { showOtpHelpSheet = true },
                            onSubmit = {
                                if (loginState.step == LoginStep.Captcha) {
                                    loginViewModel.submitCaptcha(captchaInput)
                                } else if (otpInput.length == 6) {
                                    loginViewModel.verifyOtp(otpInput)
                                }
                            },
                        ),
                    )
                    ActiveScreen.Token -> {
                        val clipCandidate = ConnectionTokenCodec.looksLikeClipboardCandidate(ctx.clipboardText)
                        val destination = ConnectionTokenCodec.parse(tokenDraft.ifBlank { ctx.clipboardText.orEmpty() })
                        BandSpinTokenScreen(
                            state = TokenScreenState(
                                tokenInput = tokenDraft,
                                isTokenValid = ConnectionTokenCodec.isValid(tokenDraft),
                                hasClipboardCandidate = clipCandidate,
                                destinationHost = (destination as? ParsedConnectionToken.RemoteEndpoint)?.maskedLabel,
                                isSubmitting = tokenSubmitting,
                                showBackButton = false,
                            ),
                            actions = TokenScreenActions(
                                onBack = { /* 已登录小米无返回上一页 */ },
                                onTokenInputChange = { tokenDraft = it },
                                onPasteFromClipboard = {
                                    val clip = SystemIntegrationHelper.readClipboardPlainText(context)?.trim()
                                    if (!clip.isNullOrEmpty()) {
                                        tokenDraft = clip
                                        callbacks.onShowToast("已粘贴连接口令")
                                    }
                                },
                                onSubmitOrPasteAndStart = {
                                    var effective = tokenDraft.trim()
                                    if (effective.isEmpty() && clipCandidate) {
                                        effective = ctx.clipboardText?.trim().orEmpty()
                                        tokenDraft = effective
                                    }
                                    if (ConnectionTokenCodec.isValid(effective)) {
                                        tokenSubmitting = true
                                        scope.launch {
                                            val saved = callbacks.saveToken(effective)
                                            tokenSubmitting = false
                                            if (saved) {
                                                callbacks.onToggleAutoSync(true)
                                                callbacks.onTriggerSync()
                                            }
                                        }
                                    } else {
                                        callbacks.onShowToast("请粘贴有效的连接口令或 HTTPS 同步地址")
                                    }
                                },
                                onSkipForLater = {
                                    scope.launch {
                                        if (!callbacks.saveToken("")) return@launch
                                        callbacks.onToggleAutoSync(true)
                                        callbacks.onShowToast("可随时在主页点击「连接口令」补充配置")
                                        callbacks.onTriggerSync()
                                    }
                                },
                            ),
                        )
                    }
                    ActiveScreen.Home -> LiveHomePane(
                        ctx = ctx,
                        relaySettings = relaySettings,
                        callbacks = callbacks,
                        onOpenTileAlert = { showTileAlert = true },
                        onOpenEditToken = { showEditTokenSheet = true },
                        onOpenLogoutAlert = { showLogoutAlert = true },
                        onRequestBattery = {
                            SystemIntegrationHelper.requestIgnoreBatteryOptimizations(context)
                        },
                        onSwitchLegacy = {
                            scope.launch { ledgerStore.setUseLegacyUi(true) }
                        },
                    )
                }
            }
            BandSpinToastHost(message = ctx.toastMessage, modifier = Modifier.fillMaxWidth())
        }

        LiveModalOverlays(
            vis = LiveOverlayVisibility(
                showLogoutAlert = showLogoutAlert,
                showTileAlert = showTileAlert,
                showOtpHelpSheet = showOtpHelpSheet,
                showEditTokenSheet = showEditTokenSheet,
                browserSheetVisible = browserSheetVisible,
            ),
            dismissActions = LiveOverlayDismissActions(
                onDismissLogout = { showLogoutAlert = false },
                onDismissTile = { showTileAlert = false },
                onDismissOtpHelp = { showOtpHelpSheet = false },
                onDismissEditToken = { showEditTokenSheet = false },
                onDismissBrowserSheet = {
                    manualBrowserSheet = false
                    if (loginState.step == LoginStep.BrowserFallback) {
                        loginViewModel.goBackFromBrowser()
                    }
                },
                onConfirmBrowserCallback = { callbackUrl ->
                    manualBrowserSheet = false
                    loginViewModel.completeBrowserLogin(callbackUrl)
                },
            ),
            loginViewModel = loginViewModel,
            ledgerStore = ledgerStore,
            relaySettings = relaySettings,
            callbacks = callbacks,
        )
    }
}

private data class LiveOverlayVisibility(
    val showLogoutAlert: Boolean,
    val showTileAlert: Boolean,
    val showOtpHelpSheet: Boolean,
    val showEditTokenSheet: Boolean,
    val browserSheetVisible: Boolean,
)

private data class LiveOverlayDismissActions(
    val onDismissLogout: () -> Unit,
    val onDismissTile: () -> Unit,
    val onDismissOtpHelp: () -> Unit,
    val onDismissEditToken: () -> Unit,
    val onDismissBrowserSheet: () -> Unit,
    val onConfirmBrowserCallback: (String) -> Unit,
)

@Composable
private fun LiveModalOverlays(
    vis: LiveOverlayVisibility,
    dismissActions: LiveOverlayDismissActions,
    loginViewModel: LoginViewModel,
    ledgerStore: DeliveryLedgerStore,
    relaySettings: RelaySettingsSnapshot,
    callbacks: LiveScaffoldCallbacks,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val loginState by loginViewModel.uiState.collectAsState()

    LogoutConfirmAlert(
        visible = vis.showLogoutAlert,
        onDismiss = dismissActions.onDismissLogout,
        onConfirmLogout = {
            dismissActions.onDismissLogout()
            callbacks.onPerformLogout()
        },
    )
    AddControlCenterTileAlert(
        visible = vis.showTileAlert,
        onDismiss = dismissActions.onDismissTile,
        onConfirmAdd = {
            dismissActions.onDismissTile()
            requestAddTileWithFeedback(context, ledgerStore, scope, callbacks.onShowToast)
        },
    )
    OtpHelpActionSheet(
        visible = vis.showOtpHelpSheet,
        currentChannel = loginState.otpChannel,
        availableChannels = loginState.otpChannels,
        onDismiss = dismissActions.onDismissOtpHelp,
        onResendOtp = {
            loginViewModel.resendOtp()
            callbacks.onShowToast("已重新发送验证码")
        },
        onSwitchChannel = loginViewModel::switchOtpChannel,
        onUseBrowserLogin = loginViewModel::goToBrowserFallback,
    )
    EditConnectionTokenSheet(
        visible = vis.showEditTokenSheet,
        initialToken = relaySettings.account.rawConnectionToken,
        onReadClipboard = { SystemIntegrationHelper.readClipboardPlainText(context) },
        onDismiss = dismissActions.onDismissEditToken,
        onSaveToken = { nextToken ->
            scope.launch {
                if (callbacks.saveToken(nextToken)) {
                    dismissActions.onDismissEditToken()
                    callbacks.onShowToast(if (nextToken.isEmpty()) "已停止云端投递" else "连接口令已更新")
                }
            }
        },
        onShowToast = callbacks.onShowToast,
    )
    BrowserLoginPageSheet(
        visible = vis.browserSheetVisible,
        isLoading = loginState.isLoading,
        errorMessage = loginState.errorMessage.takeIf { vis.browserSheetVisible },
        onReadClipboard = { SystemIntegrationHelper.readClipboardPlainText(context) },
        onOpenXiaomiLoginInBrowser = {
            loginViewModel.openBrowserLogin { url ->
                if (!SystemIntegrationHelper.openExternalBrowser(context, url)) {
                    callbacks.onShowToast("无法打开系统浏览器")
                }
            }
        },
        onDismiss = dismissActions.onDismissBrowserSheet,
        onConfirmCallbackUrl = dismissActions.onConfirmBrowserCallback,
        onShowToast = callbacks.onShowToast,
    )
}

@Composable
private fun LiveHomePane(
    ctx: LiveScaffoldContext,
    relaySettings: RelaySettingsSnapshot,
    callbacks: LiveScaffoldCallbacks,
    onOpenTileAlert: () -> Unit,
    onOpenEditToken: () -> Unit,
    onOpenLogoutAlert: () -> Unit,
    onRequestBattery: () -> Unit,
    onSwitchLegacy: () -> Unit,
) {
    val isAuthExpired = ctx.lastSyncStatus == SyncOutcome.STATUS_NOT_LOGGED_IN
    val homeVisual = when {
        ctx.busySyncing -> BandSpinHomeVisualState.Syncing
        isAuthExpired -> BandSpinHomeVisualState.SessionExpired
        !ctx.prefsAutoSync -> BandSpinHomeVisualState.Paused
        else -> BandSpinHomeVisualState.Active
    }
    val (tokenStatusText, tokenNeedsSetup) = when (relaySettings.account.parsedToken) {
        is ParsedConnectionToken.RemoteEndpoint -> "已配置" to false
        is ParsedConnectionToken.LocalPreview -> "预览口令" to false
        null -> "未配置" to true
    }

    BandSpinHomeScreen(
        state = HomeScreenState(
            visualState = homeVisual,
            autoSyncEnabled = ctx.prefsAutoSync,
            lastSyncCaption = buildSyncCaption(homeVisual, ctx.lastSyncIso, relaySettings),
            tileAdded = relaySettings.tileAdded,
            tokenRowStatusText = tokenStatusText,
            tokenNeedsSetup = tokenNeedsSetup,
            accountDisplay = ctx.accountLabel.ifBlank { "已登录" },
            batteryUnrestricted = ctx.batteryUnrestricted,
        ),
        actions = HomeScreenActions(
            onAutoSyncChange = callbacks.onToggleAutoSync,
            onSyncNowClick = {
                if (isAuthExpired) callbacks.onPerformLogout() else callbacks.onTriggerSync()
            },
            onTileRowClick = onOpenTileAlert,
            onTokenRowClick = onOpenEditToken,
            onAccountRowClick = onOpenLogoutAlert,
            onRequestBatteryUnrestricted = onRequestBattery,
            onSwitchToLegacyUi = onSwitchLegacy,
            onRequestLogout = onOpenLogoutAlert,
            onLongPressSyncCaption = callbacks.onCopyLatestPacketSample,
        ),
    )
}

private fun requestAddTileWithFeedback(
    context: android.content.Context,
    ledgerStore: DeliveryLedgerStore,
    scope: kotlinx.coroutines.CoroutineScope,
    onShowToast: (String) -> Unit,
) {
    SystemIntegrationHelper.requestAddQuickSettingsTile(
        context = context,
        tileLabel = "健康同步",
    ) { outcome ->
        when (outcome) {
            TileAddOutcome.ADDED -> {
                scope.launch { ledgerStore.setTileAdded(true) }
                onShowToast("已添加到控制中心")
            }
            TileAddOutcome.ALREADY_ADDED -> {
                scope.launch { ledgerStore.setTileAdded(true) }
                onShowToast("控制中心已存在该开关")
            }
            TileAddOutcome.MANUAL_REQUIRED ->
                onShowToast("请下拉系统控制中心，点击编辑拖入「健康同步」")
            TileAddOutcome.DISMISSED -> Unit
        }
    }
}

private fun buildSyncCaption(
    visualState: BandSpinHomeVisualState,
    lastSyncIso: String?,
    relaySettings: RelaySettingsSnapshot,
): String {
    if (visualState == BandSpinHomeVisualState.Syncing) {
        return "同步中，请稍候"
    }
    val timeLabel = if (lastSyncIso.isNullOrBlank()) {
        "尚未同步"
    } else {
        "上次更新：${RelativeTime.format(lastSyncIso)}"
    }
    val account = relaySettings.account
    return when {
        account.lastRelayError != null && !account.isRemoteEndpointConfigured ->
            "$timeLabel · 本机数据整理失败"
        !account.lastRelayError.isNullOrBlank() || account.pendingDates.isNotEmpty() ->
            "$timeLabel · 投递待重试"
        account.isRemoteEndpointConfigured && account.delivered.isNotEmpty() ->
            "$timeLabel · 云端已同步"
        account.lastAggregatedDays > 0 ->
            "$timeLabel · 本机已就绪 ${account.lastAggregatedDays} 天数据"
        else -> timeLabel
    }
}

private suspend fun resolveAccountLabel(
    sessionManager: MiSessionManager,
    tokenStore: TokenStore,
    recentEmail: String,
): String {
    if (recentEmail.isNotBlank()) return maskAccountDisplay(recentEmail)
    val userId = sessionManager.activeUserIdOrNull
        ?: runCatching { tokenStore.loadCredentials()?.userId }.getOrNull()
    return maskAccountDisplay(userId)
}
