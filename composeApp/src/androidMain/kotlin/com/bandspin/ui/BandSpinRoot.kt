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
import com.bandspin.relay.state.StateHistory
import com.bandspin.relay.token.ConnectionTokenCodec
import com.bandspin.relay.token.ParsedConnectionToken
import com.bandspin.update.UpdateDialog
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
    val saveToken: suspend (String) -> String?,
    val onPerformLogout: () -> Unit,
    val onCopyLatestPacketSample: () -> Unit,
)

/** BandSpin 主界面。 */
@Composable
fun BandSpinRoot() {
    val ledgerStore = koinInject<DeliveryLedgerStore>()
    val data by ledgerStore.snapshot.collectAsState()
    val scope = rememberCoroutineScope()
    val relayData = data ?: return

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
        if (relayData.useLegacyUi) {
            BandSpinScreenHost(BandSpinColors.PlainBackground) {
                LegacyUiHostWithReturnPill(
                    onReturnToBandSpinUi = {
                        scope.launch { ledgerStore.setUseLegacyUi(false) }
                    },
                )
            }
        } else if (previewMode) {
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

/** 新版、原版和离线预览的更新弹窗都需要玻璃背景。 */
@Composable
internal fun BandSpinScreenHost(background: Color, content: @Composable () -> Unit) {
    GlasmioBackdropHost(sampledColor = background, modifier = Modifier.fillMaxSize()) {
        content()
        UpdateDialog()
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
    val lastSyncStatus by syncPreferences.latestSyncStatus.collectAsState(initial = null)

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
                    is SyncOutcome.Success -> onShowToast("手环数据已同步到本机")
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
                "请重新登录小米账号"
            } else {
                try {
                    val error = relayCoordinator.configure(accountId, token)
                    if (sessionManager.activeUserIdOrNull == accountId) error else "账号已切换"
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    "配置保存失败，请重试"
                }
            }
        },
        onPerformLogout = {
            scope.launch {
                relayCoordinator.cancelActive()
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
    var tokenSubmitting by remember(relaySettings.accountId) { mutableStateOf(false) }

    var showOtpHelpSheet by remember { mutableStateOf(false) }
    var manualBrowserSheet by remember { mutableStateOf(false) }
    var showLogoutAlert by remember { mutableStateOf(false) }
    var showTileAlert by remember { mutableStateOf(false) }
    var showEditTokenSheet by remember(relaySettings.accountId) { mutableStateOf(false) }

    val browserSheetVisible = manualBrowserSheet || loginState.step == LoginStep.BrowserFallback

    BackHandler(enabled = ctx.activeScreen == ActiveScreen.Verify) {
        if (loginState.step == LoginStep.Captcha) {
            loginViewModel.goBackFromCaptcha()
        } else {
            loginViewModel.goBackToCredentials()
        }
    }

    BandSpinScreenHost(ctx.bgColor) {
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
                        val candidate = tokenDraft.trim().ifEmpty { ctx.clipboardText.orEmpty().trim() }
                        BandSpinTokenScreen(
                            state = TokenScreenState(
                                tokenInput = tokenDraft,
                                isTokenValid = ConnectionTokenCodec.isValidInput(tokenDraft),
                                hasClipboardCandidate = ctx.clipboardText != null,
                                isCustomReceiver = ConnectionTokenCodec.parse(candidate) is ParsedConnectionToken.RemoteEndpoint,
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
                                    if (ConnectionTokenCodec.isValidInput(candidate) && !tokenSubmitting) {
                                        tokenDraft = candidate
                                        tokenSubmitting = true
                                        scope.launch {
                                            val error = callbacks.saveToken(candidate)
                                            tokenSubmitting = false
                                            if (error == null) {
                                                tokenDraft = ""
                                                callbacks.onToggleAutoSync(true)
                                                callbacks.onTriggerSync()
                                            } else {
                                                callbacks.onShowToast(error)
                                            }
                                        }
                                    } else {
                                        callbacks.onShowToast("请输入有效的连接口令或同步地址")
                                    }
                                },
                                onSkipForLater = {
                                    scope.launch {
                                        val error = callbacks.saveToken("")
                                        if (error != null) {
                                            callbacks.onShowToast(error)
                                            return@launch
                                        }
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
    var saving by remember(relaySettings.accountId) { mutableStateOf(false) }
    var saveError by remember(relaySettings.accountId, vis.showEditTokenSheet) { mutableStateOf<String?>(null) }
    val relay = koinInject<BandSpinRelayCoordinator>()
    val id = relaySettings.accountId
    val revision = relaySettings.account.revision
    var history by remember(id, revision, vis.showEditTokenSheet) { mutableStateOf<StateHistory?>(null) }
    LaunchedEffect(id, revision, vis.showEditTokenSheet, relaySettings.account.state?.history) {
        if (vis.showEditTokenSheet && id != null && relaySettings.account.state != null) {
            try {
                history = relay.historyOffer(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                saveError = "暂时无法读取本机历史"
            }
        }
    }
    EditConnectionTokenSheet(
        visible = vis.showEditTokenSheet,
        initialToken = relaySettings.account.rawConnectionToken,
        account = relaySettings.account,
        saving = saving,
        error = saveError,
        onEdit = { saveError = null },
        history = history,
        onSendHistory = send@{ range ->
            if (id == null || saving) return@send
            saving = true
            scope.launch {
                try {
                    if (relay.queueHistory(id, revision, range)) {
                        dismissActions.onDismissEditToken()
                        callbacks.onShowToast("已安排分批补传本机历史")
                        callbacks.onTriggerSync()
                    } else {
                        saveError = "记录已变化，请重新打开连接口令"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    saveError = "补传安排失败，请重试"
                } finally {
                    saving = false
                }
            }
        },
        onReadClipboard = { SystemIntegrationHelper.readClipboardPlainText(context) },
        onDismiss = { if (!saving) dismissActions.onDismissEditToken() },
        onSaveToken = save@{ nextToken ->
            if (saving) return@save
            saving = true
            scope.launch {
                saveError = callbacks.saveToken(nextToken)
                saving = false
                if (saveError != null) return@launch
                dismissActions.onDismissEditToken()
                when {
                    nextToken.isEmpty() -> callbacks.onShowToast("本机已停止上传")
                    ConnectionTokenCodec.isPairingCode(nextToken) -> {
                        callbacks.onShowToast("云端已连接")
                        callbacks.onTriggerSync()
                    }
                    else -> callbacks.onShowToast("连接口令已更新")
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
    val account = relaySettings.account
    val (tokenStatusText, tokenNeedsSetup) = when {
        account.requiresReconnect -> "请重新连接" to true
        account.state != null -> "已连接" to false
        account.parsedToken is ParsedConnectionToken.RemoteEndpoint -> "已配置" to false
        account.parsedToken is ParsedConnectionToken.LocalPreview -> "预览口令" to false
        else -> "未配置" to true
    }

    BandSpinHomeScreen(
        state = HomeScreenState(
            visualState = homeVisual,
            autoSyncEnabled = ctx.prefsAutoSync,
            lastSyncCaption = buildSyncCaption(homeVisual, ctx.lastSyncIso, ctx.lastSyncStatus, relaySettings),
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
    lastSyncStatus: String?,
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
        account.requiresReconnect -> "$timeLabel · 请重新连接"
        account.state != null && account.lastRelayError != null -> "$timeLabel · ${account.lastRelayError}"
        account.state != null && lastSyncStatus == SyncOutcome.STATUS_PARTIAL_SUCCESS -> "$timeLabel · 本机部分同步，暂缓上传"
        account.state != null && lastSyncStatus == SyncOutcome.STATUS_FAILED -> "$timeLabel · 本机同步失败，暂缓上传"
        account.state?.history?.active == true -> "$timeLabel · 历史分批补传中"
        account.state != null && account.pendingDates.isNotEmpty() -> "$timeLabel · 等待云端同步"
        account.state != null && account.state.checkpoint.lastSequence > 0 -> "$timeLabel · 云端已同步"
        account.state != null -> "$timeLabel · 暂无可上传数据"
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
