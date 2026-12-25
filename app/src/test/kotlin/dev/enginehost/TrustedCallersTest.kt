package dev.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrustedCallersTest {
    private val trusted = setOf(TrustedCallers.DROIDTOP_CERT_SHA256)
    private val other = setOf("00".repeat(32))
    private val modern = TrustedCallers.DROIDTOP_PACKAGE
    private val legacy = TrustedCallers.LEGACY_DROIDTOP_PACKAGE

    @Test
    fun `both actual product package names require the current signer`() {
        assertEquals("com.oniimediaworks.oniidroid", modern)
        assertEquals("dev.droidtop.app", legacy)
        for (name in listOf(modern, legacy)) {
            assertTrue(TrustedCallers.trustedIdentity(name, trusted))
            assertFalse(TrustedCallers.trustedIdentity(name, other))
            assertFalse(TrustedCallers.trustedIdentity(name, emptySet()))
            assertFalse(TrustedCallers.trustedIdentity(name, trusted + other))
        }
        assertFalse(TrustedCallers.trustedIdentity("com.example.fake", trusted))
    }

    @Test
    fun `prefer authentic modern install and fall back to authentic legacy only`() {
        assertEquals(modern, TrustedCallers.selectPackage(listOf(legacy, modern)) { trusted })
        assertEquals(legacy, TrustedCallers.selectPackage(listOf(legacy)) { trusted })
        assertEquals(legacy, TrustedCallers.selectPackage(listOf(legacy, modern)) {
            if (it == modern) other else trusted
        })
        assertNull(TrustedCallers.selectPackage(listOf(modern, legacy)) { other })
        assertNull(TrustedCallers.selectPackage(emptyList()) { trusted })
    }

    @Test
    fun `a Binder UID without an authentic known package cannot select the installed app`() {
        val namesOwnedByUid = listOf("com.example.fake")
        assertNull(TrustedCallers.selectPackage(namesOwnedByUid) { trusted })
        assertNull(TrustedCallers.selectPackage(listOf(modern)) { other })
        assertEquals(modern, TrustedCallers.selectPackage(listOf(modern)) { trusted })
    }
}
