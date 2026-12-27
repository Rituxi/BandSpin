package com.bandspin.update

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

private const val ORIGIN = "https://bandspin.luro.928889.xyz/"
private val json = Json { ignoreUnknownKeys = true }

@Serializable
internal data class Release(
    val versionCode: Long,
    val versionName: String,
    val size: Long,
    val sha256: String,
    val notes: String,
) {
    init {
        require(versionCode > 0 && size in 1..100_000_000L)
        require(sha256.matches(Regex("[a-f0-9]{64}")))
        // 与发布脚本的 len(notes) 一致，表情符号等按 Unicode 码点计数。
        require(versionName.length in 1..48 && notes.codePointCount(0, notes.length) <= 400)
    }
}

internal fun parseRelease(text: String): Release = json.decodeFromString(text)

private fun <T> readRemote(path: String, read: (InputStream) -> T): T {
    val connection = URL(ORIGIN + path).openConnection() as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 12_000
        connection.readTimeout = 25_000
        connection.useCaches = false
        check(connection.responseCode == HttpURLConnection.HTTP_OK)
        return connection.inputStream.use(read)
    } finally {
        connection.disconnect()
    }
}

internal suspend fun latestRelease(): Release = withContext(Dispatchers.IO) {
    readRemote("latest.json") { parseRelease(it.bufferedReader().readText()) }
}

internal fun Release.writeVerified(input: InputStream, file: File, progress: (Int) -> Unit) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    file.outputStream().use { output ->
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            check(total <= size)
            digest.update(buffer, 0, count)
            output.write(buffer, 0, count)
            progress((100 * total / size).toInt())
        }
    }
    check(total == size && digest.digest().joinToString("") { "%02x".format(it) } == sha256)
}

@Suppress("DEPRECATION")
private fun Release.verifyPackage(context: Context, file: File) {
    val pm = context.packageManager
    val flags = PackageManager.GET_SIGNING_CERTIFICATES
    val installed = pm.getPackageInfo(context.packageName, flags)
    val archive = checkNotNull(pm.getPackageArchiveInfo(file.path, flags))
    check(archive.packageName == installed.packageName && archive.longVersionCode == versionCode)
    check(archive.versionName == versionName && versionCode > installed.longVersionCode)
    val expected = checkNotNull(installed.signingInfo).apkContentsSigners
    check(expected.isNotEmpty() && expected.contentEquals(checkNotNull(archive.signingInfo).apkContentsSigners))
}

internal suspend fun Release.download(context: Context, progress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
    val directory = File(context.cacheDir, "updates").apply { mkdirs() }
    val file = File(directory, "BandSpin-$versionCode.apk")
    val partial = File.createTempFile("download", ".apk", directory)
    try {
        readRemote(file.name) { input ->
            writeVerified(input, partial) {
                ensureActive()
                progress(it)
            }
        }
        verifyPackage(context, partial)
        check(partial.renameTo(file))
        file
    } finally {
        partial.delete()
    }
}
