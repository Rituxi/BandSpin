package com.bandspin.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonLayout
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonRole
import io.github.neoruaa.glasmio.ui.GlasmioAlertButtonSpec
import io.github.neoruaa.glasmio.ui.GlasmioAlertDialog
import java.io.File
import java.util.Locale

private fun Context.installer(file: File): Intent {
    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
    return Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

@Composable
internal fun UpdateDialog(model: UpdateViewModel = viewModel()) {
    val context = LocalContext.current
    val state by model.state.collectAsStateWithLifecycle()
    LifecycleResumeEffect(model) {
        model.check(manual = false)
        onPauseOrDispose { }
    }
    val cancel = GlasmioAlertButtonSpec(
        label = "取消",
        onClick = model::dismiss,
        role = GlasmioAlertButtonRole.Cancel,
    )
    when (val value = state) {
        UpdateState.Idle -> Unit
        UpdateState.Checking -> UpdateAlert("正在检查更新", "请稍候…", model, listOf(cancel))
        is UpdateState.Notice -> UpdateAlert(
            "检查更新", value.message, model,
            listOf(GlasmioAlertButtonSpec("好", onClick = model::dismiss, role = GlasmioAlertButtonRole.Default)),
        )
        is UpdateState.Available -> {
            val release = value.release
            val size = String.format(Locale.ROOT, "%.1f MB", release.size / 1_000_000.0)
            UpdateAlert(
                "发现新版本 ${release.versionName}",
                "${release.notes}\n\n安装包大小 $size",
                model,
                listOf(
                    GlasmioAlertButtonSpec("稍后", onClick = model::dismiss, role = GlasmioAlertButtonRole.Cancel),
                    GlasmioAlertButtonSpec(
                        "立即更新",
                        onClick = { model.download(release) },
                        role = GlasmioAlertButtonRole.Default,
                    ),
                ),
            )
        }
        is UpdateState.Downloading -> UpdateAlert(
            "正在下载更新", if (value.percent < 100) "${value.percent}%" else "正在校验安装包…", model, listOf(cancel),
        )
        is UpdateState.Ready -> {
            LifecycleResumeEffect(value) {
                if (context.packageManager.canRequestPackageInstalls()) {
                    startInstaller(context, value.file, model)
                }
                onPauseOrDispose { }
            }
            if (context.packageManager.canRequestPackageInstalls()) return
            UpdateAlert(
                "安装包已校验",
                "请允许 BandSpin 安装应用，返回后继续更新。",
                model,
                listOf(
                    cancel,
                    GlasmioAlertButtonSpec(
                        "去设置",
                        onClick = {
                            val uri = Uri.parse("package:${context.packageName}")
                            runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, uri)) }
                                .onFailure { model.installerUnavailable() }
                        },
                        role = GlasmioAlertButtonRole.Default,
                    ),
                ),
            )
        }
    }
}

private fun startInstaller(context: Context, file: File, model: UpdateViewModel) {
    runCatching { context.startActivity(context.installer(file)) }
        .onSuccess { model.dismiss() }
        .onFailure { model.installerUnavailable() }
}

@Composable
private fun UpdateAlert(
    title: String,
    message: String,
    model: UpdateViewModel,
    buttons: List<GlasmioAlertButtonSpec>,
) {
    GlasmioAlertDialog(
        visible = true,
        onDismissRequest = model::dismiss,
        title = title,
        message = message,
        buttonLayout = GlasmioAlertButtonLayout.SideBySide,
        buttons = buttons,
    )
}
