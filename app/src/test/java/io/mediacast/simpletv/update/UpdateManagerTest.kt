package io.mediacast.simpletv.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManagerTest {
    private val sampleHash = "a".repeat(64)
    private val otherHash = "b".repeat(64)

    @Test
    fun parseChecksumsReturnsNewerApkWithDirectUrls() {
        val body = """
            $otherHash  SimpleTV-1.5.0-Setup.exe
            $sampleHash *SimpleTV-1.5.0.apk
            invalid line
        """.trimIndent()

        val update = UpdateManager.parseChecksums(body, "1.4.3")
        assertNotNull(update)
        assertEquals("1.5.0", update!!.version)
        assertEquals("SimpleTV-1.5.0.apk", update.assetName)
        assertEquals(sampleHash, update.sha256)
        assertEquals(
            "https://github.com/cergo666/SimpleTV/releases/download/v1.5.0/SimpleTV-1.5.0.apk",
            update.downloadUrl,
        )
        assertEquals(
            "https://github.com/cergo666/SimpleTV/releases/tag/v1.5.0",
            update.releaseUrl,
        )
    }

    @Test
    fun parseChecksumsReturnsNullForSameOrOlderVersionOrMissingApk() {
        val same = "$sampleHash  SimpleTV-1.4.3.apk"
        val older = "$sampleHash  SimpleTV-1.4.2.apk"
        val noApk = "$sampleHash  SimpleTV-1.5.0-Setup.exe"
        val malformed = "not-a-hash  SimpleTV-1.5.0.apk"

        assertNull(UpdateManager.parseChecksums(same, "1.4.3"))
        assertNull(UpdateManager.parseChecksums(older, "1.4.3"))
        assertNull(UpdateManager.parseChecksums(noApk, "1.4.3"))
        assertNull(UpdateManager.parseChecksums(malformed, "1.4.3"))
    }

    @Test
    fun isNewerComparesNumericSegments() {
        assertTrue(UpdateManager.isNewer("1.5.0", "1.4.3"))
        assertTrue(UpdateManager.isNewer("v1.4.4", "1.4.3"))
        assertFalse(UpdateManager.isNewer("1.4.3", "1.4.3"))
        assertFalse(UpdateManager.isNewer("1.4.2", "1.4.3"))
    }
}
