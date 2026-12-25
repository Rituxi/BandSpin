package com.bandspin.relay.util

import java.io.ByteArrayOutputStream
import java.util.TimeZone
import java.util.zip.GZIPOutputStream

actual fun currentDeviceTzOffsetMinutes(): Int =
    TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000

actual fun gzipCompressOrNull(bytes: ByteArray): ByteArray? {
    if (bytes.size < MIN_GZIP_THRESHOLD_BYTES) return null
    return runCatching {
        val bos = ByteArrayOutputStream(bytes.size / 2)
        GZIPOutputStream(bos).use { gzip ->
            gzip.write(bytes)
        }
        bos.toByteArray().takeIf { it.size < bytes.size }
    }.getOrNull()
}

private const val MIN_GZIP_THRESHOLD_BYTES: Int = 512
