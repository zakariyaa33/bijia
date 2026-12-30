package cn.bijia.app.display

import android.app.Application
import android.security.keystore.KeyProperties
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class LinkIdentityTest {
    @Test fun clientCertificateAllowsConscryptSigningOnly() {
        val spec=LinkIdentity.pairingSpec()
        assertEquals(LinkIdentity.Current.alias,spec.keystoreAlias)
        assertNotEquals(LinkIdentity.Legacy.alias,spec.keystoreAlias)
        assertEquals(KeyProperties.PURPOSE_SIGN,spec.purposes)
        assertTrue(spec.isRandomizedEncryptionRequired)
        assertEquals(2048,spec.keySize)
        assertEquals(listOf(KeyProperties.ENCRYPTION_PADDING_NONE),spec.encryptionPaddings.toList())
        assertTrue(KeyProperties.SIGNATURE_PADDING_RSA_PSS in spec.signaturePaddings)
        assertTrue(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1 in spec.signaturePaddings)
        assertTrue(KeyProperties.DIGEST_NONE in spec.digests)
        assertTrue(KeyProperties.DIGEST_SHA256 in spec.digests)
    }

    @Test fun onlySuccessfulPairingSelectsAnIdentityForReconnect() {
        val app=ApplicationProvider.getApplicationContext<Application>()
        val prefs=app.getSharedPreferences("test-link-identity",0)
        assertNull(LinkIdentity.paired(prefs))
        prefs.edit().putBoolean("paired_display_v1",true).apply()
        assertEquals(LinkIdentity.Legacy,LinkIdentity.paired(prefs))
        LinkIdentity.rememberPairing(prefs)
        assertEquals(LinkIdentity.Current,LinkIdentity.paired(prefs))
        assertFalse(prefs.contains("paired_display_v1"))
        assertEquals(setOf("paired_display_v2"),prefs.all.keys)
    }
}
