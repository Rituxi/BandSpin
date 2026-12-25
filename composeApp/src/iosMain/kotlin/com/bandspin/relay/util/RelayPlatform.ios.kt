package com.bandspin.relay.util

import platform.Foundation.NSTimeZone
import platform.Foundation.localTimeZone
import platform.Foundation.secondsFromGMT

actual fun currentDeviceTzOffsetMinutes(): Int =
    (NSTimeZone.localTimeZone.secondsFromGMT / 60L).toInt()

actual fun gzipCompressOrNull(bytes: ByteArray): ByteArray? = null
