package cn.bijia.app.display

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import javax.security.auth.x500.X500Principal

/** Android Keystore authorizations are fixed at creation. A failed attempt can leave a key
 * behind, so only the record written after pairing identifies the key for reconnecting. */
internal enum class LinkIdentity(val alias:String, private val record:String) {
    Legacy("cn.bijia.app.wireless.v1","paired_display_v1"),
    Current("cn.bijia.app.wireless.v2","paired_display_v2");

    fun restore():KeyStore.PrivateKeyEntry = vault().getEntry(alias,null) as KeyStore.PrivateKeyEntry

    companion object {
        private const val STORE="AndroidKeyStore"
        private fun vault()=KeyStore.getInstance(STORE).apply { load(null) }

        fun paired(prefs:SharedPreferences):LinkIdentity? = when {
            prefs.getBoolean(Current.record,false) -> Current
            prefs.getBoolean(Legacy.record,false) -> Legacy
            else -> null
        }

        fun rememberPairing(prefs:SharedPreferences) {
            prefs.edit().putBoolean(Current.record,true).remove(Legacy.record).apply()
        }

        fun forget(prefs:SharedPreferences) {
            val store=vault()
            for(identity in entries) if(store.containsAlias(identity.alias)) store.deleteEntry(identity.alias)
            prefs.edit().remove(Legacy.record).remove(Current.record).apply()
        }

        fun pairingSpec():KeyGenParameterSpec =
            KeyGenParameterSpec.Builder(Current.alias,KeyProperties.PURPOSE_SIGN)
                .setKeySize(2048)
                .setCertificateSubject(X500Principal("CN=Shijia"))
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                // Conscrypt prepares the TLS 1.3 RSA-PSS encoding before delegating to Keystore.
                // Only this dedicated signing key needs that callback. No encryption/decryption purpose.
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setDigests(KeyProperties.DIGEST_NONE,KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA384,KeyProperties.DIGEST_SHA512)
                .build()

        fun forPairing():KeyStore.PrivateKeyEntry {
            if(!vault().containsAlias(Current.alias))
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA,STORE)
                    .apply { initialize(pairingSpec()) }.generateKeyPair()
            return Current.restore()
        }
    }
}
