package com.bandspin.update

import kotlin.io.path.createTempFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdateClientTest {
    private val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val manifest = """
        {"versionCode":10000012,"versionName":"1.3.2+12","size":3,"sha256":"$hash","notes":"修复","extra":1}
    """.trimIndent()

    @Test
    fun stableUpdatesOnlyApplyToTheReleasePackage() {
        assertTrue(supportsStableUpdates("com.bandspin.sync"))
        assertFalse(supportsStableUpdates("com.bandspin.sync.preview"))
    }

    @Test
    fun dailyCheckIncludesExactBoundaryAndHandlesClockRollback() {
        assertFalse(checkDue(86_400_000, 1))
        assertTrue(checkDue(86_400_001, 1))
        assertTrue(checkDue(9, 10))
    }

    @Test
    fun readsPublishedManifestAndRejectsInvalidFields() {
        val release = parseRelease(manifest)
        assertEquals(10000012L, release.versionCode)
        assertEquals("修复", release.notes)
        assertFails { parseRelease(manifest.replace(hash, "000")) }
        assertFails { parseRelease(manifest.replace(":3,", ":0,")) }
        assertFails { parseRelease("<html>分享页</html>") }
    }

    @Test
    fun releaseNotesUseTheSameCharacterLimitAsThePublisher() {
        val notes = "新".repeat(399) + "🌙"
        assertEquals(notes, parseRelease(manifest.replace("修复", notes)).notes)
        assertFails { parseRelease(manifest.replace("修复", notes + "新")) }
    }

    @Test
    fun validatesLengthAndDigestBeforeInstallation() {
        val release = parseRelease(manifest)
        val file = createTempFile().toFile()
        try {
            var percent = 0
            release.writeVerified("abc".byteInputStream(), file) { percent = it }
            assertEquals("abc", file.readText())
            assertEquals(100, percent)
            for (bad in listOf("ab", "abcd", "xyz")) {
                assertFails { release.writeVerified(bad.byteInputStream(), file) { percent = it } }
            }
        } finally {
            file.delete()
        }
    }
}
