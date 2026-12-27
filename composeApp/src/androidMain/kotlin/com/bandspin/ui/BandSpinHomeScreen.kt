package com.bandspin.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.bandspin.update.UpdateViewModel
import com.kyant.capsule.ContinuousRoundedRectangle
import io.github.neoruaa.glasmio.icons.SfIcon
import io.github.neoruaa.glasmio.ui.GlasmioGroupedList
import io.github.neoruaa.glasmio.ui.GlasmioIconButton
import io.github.neoruaa.glasmio.ui.GlasmioListRow
import io.github.neoruaa.glasmio.ui.GlasmioMenu
import io.github.neoruaa.glasmio.ui.GlasmioMenuItem
import io.github.neoruaa.glasmio.ui.GlasmioMenuSeparator
import io.github.neoruaa.glasmio.ui.GlasmioSwitch

enum class BandSpinHomeVisualState {
    Active,
    Syncing,
    Paused,
    SessionExpired,
}

data class HomeScreenState(
    val visualState: BandSpinHomeVisualState,
    val autoSyncEnabled: Boolean,
    val lastSyncCaption: String,
    val tileAdded: Boolean,
    val tokenRowStatusText: String,
    val tokenNeedsSetup: Boolean,
    val accountDisplay: String,
    val batteryUnrestricted: Boolean,
)

data class HomeScreenActions(
    val onAutoSyncChange: (Boolean) -> Unit,
    val onSyncNowClick: () -> Unit,
    val onTileRowClick: () -> Unit,
    val onTokenRowClick: () -> Unit,
    val onAccountRowClick: () -> Unit,
    val onRequestBatteryUnrestricted: () -> Unit,
    val onSwitchToLegacyUi: () -> Unit,
    val onRequestLogout: () -> Unit,
    val onLongPressSyncCaption: (() -> Unit)? = null,
)

/** 同步主页。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BandSpinHomeScreen(
    state: HomeScreenState,
    actions: HomeScreenActions,
    modifier: Modifier = Modifier,
) {
    val spinTransition = rememberInfiniteTransition(label = "syncSpin")
    val spinDegrees by spinTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 950, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "spinDeg",
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 34.dp),
    ) {
        HomeTopPullDownMenuBar(
            batteryUnrestricted = state.batteryUnrestricted,
            onRequestBatteryUnrestricted = actions.onRequestBatteryUnrestricted,
            onSwitchToLegacyUi = actions.onSwitchToLegacyUi,
            onRequestLogout = actions.onRequestLogout,
        )

        Spacer(Modifier.height(12.dp))

        HomeStatusPlacard(
            visualState = state.visualState,
            autoSyncEnabled = state.autoSyncEnabled,
            spinDegrees = spinDegrees,
            onAutoSyncChange = actions.onAutoSyncChange,
        )

        Spacer(Modifier.height(16.dp))

        val isSyncing = state.visualState == BandSpinHomeVisualState.Syncing
        val isExpired = state.visualState == BandSpinHomeVisualState.SessionExpired
        BandSpinPrimaryCapsuleButton(
            text = when {
                isSyncing -> "正在同步…"
                isExpired -> "重新验证账号"
                else -> "立即同步"
            },
            onClick = actions.onSyncNowClick,
            enabled = !isSyncing,
            busy = isSyncing,
            leadingIcon = {
                SfIcon(
                    systemName = if (isExpired) {
                        "lock.shield.fill"
                    } else {
                        "arrow.trianglehead.2.clockwise"
                    },
                    contentDescription = null,
                    size = 20.dp,
                    weight = FontWeight.SemiBold,
                    tint = Color.White,
                    modifier = if (isSyncing) {
                        Modifier.graphicsLayer { rotationZ = spinDegrees }
                    } else {
                        Modifier
                    },
                )
            },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (actions.onLongPressSyncCaption != null) {
                        Modifier.combinedClickable(
                            interactionSource = null,
                            indication = null,
                            onClick = { /* 单击保持静默 */ },
                            onLongClick = actions.onLongPressSyncCaption,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val dotColor = when (state.visualState) {
                BandSpinHomeVisualState.Active -> BandSpinColors.Green
                BandSpinHomeVisualState.Syncing -> BandSpinColors.Blue
                BandSpinHomeVisualState.Paused -> BandSpinColors.Gray
                BandSpinHomeVisualState.SessionExpired -> BandSpinColors.Orange
            }
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = state.lastSyncCaption,
                style = BandSpinTypography.Footnote,
                color = BandSpinColors.LabelSecondary,
            )
        }

        HomeGroupedSettingsCard(state = state, actions = actions)
    }
}

@Composable
private fun HomeTopPullDownMenuBar(
    batteryUnrestricted: Boolean,
    onRequestBatteryUnrestricted: () -> Unit,
    onSwitchToLegacyUi: () -> Unit,
    onRequestLogout: () -> Unit,
) {
    val updates = viewModel<UpdateViewModel>()
    var moreMenuExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlasmioMenu(
            expanded = moreMenuExpanded,
            onExpandedChange = { moreMenuExpanded = it },
            itemCount = 4,
            separatorCount = 1,
            anchor = { openMenu ->
                GlasmioIconButton(
                    onClick = openMenu,
                    size = 44.dp,
                ) {
                    BandSpinSfIcon(
                        symbol = BandSpinSfSymbol.Ellipsis,
                        contentDescription = "更多选项",
                        size = 19.dp,
                        weight = SfGlyphWeight.Medium,
                        tint = BandSpinColors.LabelPrimary,
                    )
                }
            },
        ) { childBackdrop, close ->
            GlasmioMenuItem(
                title = "允许后台运行",
                onClick = {
                    close()
                    onRequestBatteryUnrestricted()
                },
                backdrop = childBackdrop,
                trailing = {
                    if (batteryUnrestricted) {
                        BandSpinSfIcon(
                            symbol = BandSpinSfSymbol.Checkmark,
                            contentDescription = null,
                            size = 16.5.dp,
                            weight = SfGlyphWeight.Semibold,
                            tint = BandSpinColors.Green,
                        )
                    } else {
                        BandSpinSfIcon(
                            symbol = BandSpinSfSymbol.BoltFill,
                            contentDescription = null,
                            size = 17.dp,
                            weight = SfGlyphWeight.Regular,
                            tint = BandSpinColors.LabelPrimary,
                        )
                    }
                },
            )
            GlasmioMenuItem(
                title = "检查更新",
                onClick = {
                    close()
                    updates.check(manual = true)
                },
                backdrop = childBackdrop,
                trailing = {
                    SfIcon(
                        systemName = "arrow.down",
                        contentDescription = null,
                        size = 18.dp,
                        weight = FontWeight.Medium,
                        tint = BandSpinColors.LabelPrimary,
                    )
                },
            )
            GlasmioMenuItem(
                title = "切换原版界面",
                onClick = {
                    close()
                    onSwitchToLegacyUi()
                },
                backdrop = childBackdrop,
                trailing = {
                    SfIcon(
                        systemName = "arrow.left.arrow.right",
                        contentDescription = null,
                        size = 18.dp,
                        weight = FontWeight.Medium,
                        tint = BandSpinColors.LabelPrimary,
                    )
                },
            )
            GlasmioMenuSeparator()
            GlasmioMenuItem(
                title = "退出小米账号",
                onClick = {
                    close()
                    onRequestLogout()
                },
                destructive = true,
                backdrop = childBackdrop,
                trailing = {
                    SfIcon(
                        systemName = "rectangle.portrait.and.arrow.right",
                        contentDescription = null,
                        size = 18.dp,
                        weight = FontWeight.Medium,
                        tint = BandSpinColors.Red,
                    )
                },
            )
        }
    }
}

@Composable
private fun HomeGroupedSettingsCard(
    state: HomeScreenState,
    actions: HomeScreenActions,
) {
    GlasmioGroupedList {
        GlasmioListRow(
            title = "控制中心开关",
            showTopSeparator = false,
            onClick = actions.onTileRowClick,
            leading = {
                SquircleRowBadge(palette = RowBadgePalette.Blue) {
                    BandSpinSfIcon(
                        symbol = BandSpinSfSymbol.Switch2,
                        contentDescription = null,
                        size = 22.dp,
                        weight = SfGlyphWeight.Regular,
                        tint = Color.White,
                    )
                }
            },
            trailing = if (!state.tileAdded) {
                {
                    Text(
                        text = "添加",
                        style = BandSpinTypography.Body.copy(fontWeight = FontWeight.Medium),
                        color = BandSpinColors.Blue,
                    )
                }
            } else {
                null
            },
            detail = if (state.tileAdded) "已添加" else null,
            showDisclosure = true,
        )

        GlasmioListRow(
            title = "连接口令",
            onClick = actions.onTokenRowClick,
            leading = {
                SquircleRowBadge(palette = RowBadgePalette.Teal) {
                    BandSpinSfIcon(
                        symbol = BandSpinSfSymbol.Link,
                        contentDescription = null,
                        size = 21.dp,
                        weight = SfGlyphWeight.Medium,
                        tint = Color.White,
                    )
                }
            },
            trailing = if (state.tokenNeedsSetup) {
                {
                    Text(
                        text = state.tokenRowStatusText,
                        style = BandSpinTypography.Body.copy(fontWeight = FontWeight.Medium),
                        color = BandSpinColors.Blue,
                    )
                }
            } else {
                null
            },
            detail = if (state.tokenNeedsSetup) null else state.tokenRowStatusText,
            showDisclosure = true,
        )

        GlasmioListRow(
            title = "小米账号",
            onClick = actions.onAccountRowClick,
            leading = {
                SquircleRowBadge(palette = RowBadgePalette.Gray) {
                    BandSpinSfIcon(
                        symbol = BandSpinSfSymbol.PersonFill,
                        contentDescription = null,
                        size = 21.dp,
                        weight = SfGlyphWeight.Regular,
                        tint = Color.White,
                    )
                }
            },
            detail = state.accountDisplay,
            showDisclosure = true,
        )
    }
}

@Composable
private fun HomeStatusPlacard(
    visualState: BandSpinHomeVisualState,
    autoSyncEnabled: Boolean,
    spinDegrees: Float,
    onAutoSyncChange: (Boolean) -> Unit,
) {
    val placardShape = remember { ContinuousRoundedRectangle(26.dp) }

    val (title, subtitle) = when (visualState) {
        BandSpinHomeVisualState.Syncing ->
            "正在同步…" to "正在读取最新睡眠与心率数据。"
        BandSpinHomeVisualState.SessionExpired ->
            "需要重新验证" to "小米登录已过期，重新登录后继续同步。"
        BandSpinHomeVisualState.Paused ->
            "自动同步已关闭" to "你仍可随时点击下方按钮手动同步。"
        BandSpinHomeVisualState.Active ->
            "同步已开启" to "自动同步睡眠、心率、血氧与活动数据。"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(placardShape)
            .background(BandSpinColors.ElevatedSurface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 20.dp),
        ) {
            Box(
                modifier = Modifier.height(54.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                when (visualState) {
                    BandSpinHomeVisualState.Active -> HierarchicalWatchWavesIcon(
                        tint = BandSpinColors.Green,
                        width = 76.dp,
                        height = 52.dp,
                    )
                    BandSpinHomeVisualState.Syncing -> SfIcon(
                        systemName = "arrow.trianglehead.2.clockwise",
                        contentDescription = null,
                        size = 48.dp,
                        tint = BandSpinColors.Blue,
                        modifier = Modifier.graphicsLayer { rotationZ = spinDegrees },
                    )
                    BandSpinHomeVisualState.Paused -> SfIcon(
                        systemName = "pause.circle.fill",
                        contentDescription = null,
                        size = 52.dp,
                        tint = BandSpinColors.Gray,
                    )
                    BandSpinHomeVisualState.SessionExpired -> SfIcon(
                        systemName = "exclamationmark.circle.fill",
                        contentDescription = null,
                        size = 52.dp,
                        tint = BandSpinColors.Orange,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            Text(
                text = title,
                style = BandSpinTypography.Title2,
                color = BandSpinColors.LabelPrimary,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = subtitle,
                style = BandSpinTypography.Subheadline,
                color = BandSpinColors.LabelSecondary,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .height(0.5.dp)
                .background(BandSpinColors.Separator),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp)
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "后台自动同步",
                style = BandSpinTypography.Body,
                color = BandSpinColors.LabelPrimary,
            )
            GlasmioSwitch(
                checked = autoSyncEnabled,
                onCheckedChange = onAutoSyncChange,
            )
        }
    }
}
