package com.bandspin.platform

import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

enum class TileAddOutcome {
    ADDED,
    ALREADY_ADDED,
    DISMISSED,
    MANUAL_REQUIRED,
}

/**
 * Android 系统级交互集成辅助（电池无限制后台运行、控制中心快捷开关磁贴、剪贴板读取、外部浏览器跳转）。
 */
object SystemIntegrationHelper {

    private const val TILE_SERVICE_CLASS = "com.bettermifitness.sync.SyncTileService"

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return runCatching {
            pm.isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false)
    }

    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimizations(context: Context): Boolean {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val openedDirect = runCatching {
            if (!isIgnoringBatteryOptimizations(context)) {
                context.startActivity(directIntent)
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (openedDirect) return true

        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(listIntent)
            true
        }.recoverCatching {
            val detailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(detailsIntent)
            true
        }.getOrDefault(false)
    }

    /**
     * Android 13+ (API 33+) 调用系统原生弹窗一键将「健康同步」磁贴加入控制中心。
     */
    fun requestAddQuickSettingsTile(
        context: Context,
        tileLabel: String,
        onOutcome: (TileAddOutcome) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            onOutcome(TileAddOutcome.MANUAL_REQUIRED)
            return
        }
        val statusBarManager = context.getSystemService(StatusBarManager::class.java)
        if (statusBarManager == null) {
            onOutcome(TileAddOutcome.MANUAL_REQUIRED)
            return
        }
        val component = ComponentName(context.packageName, TILE_SERVICE_CLASS)
        val qsDrawableId = context.resources.getIdentifier(
            "ic_qs_bandspin_sync",
            "drawable",
            context.packageName,
        )
        val iconRes = qsDrawableId.takeIf { it != 0 }
            ?: context.applicationInfo.icon.takeIf { it != 0 }
            ?: android.R.drawable.stat_notify_sync
        val icon = Icon.createWithResource(context, iconRes)

        runCatching {
            statusBarManager.requestAddTileService(
                component,
                tileLabel,
                icon,
                context.mainExecutor,
            ) { resultCode ->
                val mapped = when (resultCode) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                        TileAddOutcome.ADDED
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                        TileAddOutcome.ALREADY_ADDED
                    else -> TileAddOutcome.DISMISSED
                }
                onOutcome(mapped)
            }
        }.onFailure {
            onOutcome(TileAddOutcome.MANUAL_REQUIRED)
        }
    }

    /**
     * 读取剪贴板纯文本（仅当前台窗口获焦后调用，兼容国内 ROM 剪贴板隐私保护）。
     */
    fun readClipboardPlainText(context: Context): String? {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return null
        if (!cm.hasPrimaryClip()) return null
        val desc = cm.primaryClipDescription
        val isTextLike = desc == null ||
            desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
            desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML) ||
            desc.hasMimeType("text/*")
        if (!isTextLike) return null
        val item = cm.primaryClip?.getItemAt(0) ?: return null
        return item.text?.toString()?.takeIf { it.isNotBlank() }
            ?: item.coerceToText(context)?.toString()?.takeIf { it.isNotBlank() }
    }

    fun copyPlainTextToClipboard(context: Context, label: String, text: String): Boolean {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return false
        return runCatching {
            val clip = ClipData.newPlainText(label, text)
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
            cm.setPrimaryClip(clip)
            true
        }.getOrDefault(false)
    }

    fun openExternalBrowser(context: Context, url: String): Boolean {
        if (url.isBlank()) return false
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
