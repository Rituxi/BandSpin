package com.bandspin.relay.util

import okio.ByteString.Companion.encodeUtf8

/** Lowercase UTF-8 content fingerprints shared by the Android and Kotlin targets. */
object Sha256 {
    fun hex(input: String): String = input.encodeUtf8().sha256().hex()
}
