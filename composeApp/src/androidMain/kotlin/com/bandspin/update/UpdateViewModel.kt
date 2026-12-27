package com.bandspin.update

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

internal sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class Notice(val message: String) : UpdateState
    data class Available(val release: Release) : UpdateState
    data class Downloading(val percent: Int) : UpdateState
    data class Ready(val file: File) : UpdateState
}

internal fun checkDue(now: Long, last: Long) = now - last !in 0L until 86_400_000L

internal fun supportsStableUpdates(packageName: String) = packageName == "com.bandspin.sync"

internal class UpdateViewModel(app: Application) : AndroidViewModel(app) {
    private val preferences = app.getSharedPreferences("bandspin_updates", Context.MODE_PRIVATE)
    @Suppress("DEPRECATION")
    private val installed = app.packageManager.getPackageInfo(app.packageName, 0)
    private val current = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state = current.asStateFlow()
    private var request: Job? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            File(app.cacheDir, "updates").listFiles()?.filter { it.extension == "apk" }?.forEach { it.delete() }
        }
    }

    fun dismiss() {
        request?.cancel()
        current.value = UpdateState.Idle
    }

    fun check(manual: Boolean) {
        if (current.value != UpdateState.Idle) return
        if (!supportsStableUpdates(installed.packageName)) {
            if (manual) {
                current.value = UpdateState.Notice("当前为测试版 ${installed.versionName}。请到 GitHub Actions 的「快速测试」下载更新。")
            }
            return
        }
        val now = System.currentTimeMillis()
        if (!manual && !checkDue(now, preferences.getLong("last", 0))) return
        preferences.edit { putLong("last", now) }
        request?.cancel()
        if (manual) current.value = UpdateState.Checking
        request = viewModelScope.launch {
            try {
                val release = latestRelease()
                current.value = when {
                    release.versionCode > installed.longVersionCode -> UpdateState.Available(release)
                    manual -> UpdateState.Notice("当前已是最新版本 ${installed.versionName}")
                    else -> UpdateState.Idle
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 取消后，阻塞中的 HTTP 请求仍可能以网络错误结束。
                ensureActive()
                if (manual) current.value = UpdateState.Notice("暂时无法检查更新，请稍后重试。")
            }
        }
    }

    fun download(release: Release) {
        if (current.value != UpdateState.Available(release)) return
        current.value = UpdateState.Downloading(0)
        request = viewModelScope.launch {
            try {
                val file = release.download(getApplication()) { percent ->
                    current.update { if (it is UpdateState.Downloading) UpdateState.Downloading(percent) else it }
                }
                current.value = UpdateState.Ready(file)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                current.value = UpdateState.Notice("安装包下载或校验失败，请重新检查更新。")
            }
        }
    }

    fun installerUnavailable() {
        current.value = UpdateState.Notice("无法打开系统安装页面，请检查安装权限。")
    }
}
