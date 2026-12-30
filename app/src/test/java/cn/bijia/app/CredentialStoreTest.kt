package cn.bijia.app

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cn.bijia.app.device.DeviceConfig
import cn.bijia.app.device.LocalModel
import java.security.KeyStore
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@ConscryptMode(ConscryptMode.Mode.OFF)
class CredentialStoreTest {
    private val environment=AndroidKeyStoreRule()
    @get:Rule val isolation:org.junit.rules.TestRule=environment
    private fun store()=CredentialStore(ApplicationProvider.getApplicationContext<Application>())
    private fun direct()=Access("sk-test-"+UUID.randomUUID())

    @Test fun freshCiphertextOnEachSaveAndNoPlaintextCopies() {
        val key=direct()
        val file=environment.connectionFile
        assertNull(store().restore())
        store().save(key)
        val first=file.readBytes()
        assertEquals(key,store().restore())
        assertFalse(key.toString().contains(key.token))
        val record=first.toString(Charsets.ISO_8859_1)
        assertFalse(listOf(key.token,key.endpoint,key.model).any(record::contains))
        store().save(key)
        assertFalse(first.contentEquals(file.readBytes()))
        assertEquals(1,environment.keyCount)
        assertEquals(key,store().restore())
    }

    @Test fun invalidDestinationsCannotReplaceAnExistingSecret() {
        val key=direct()
        store().save(key)
        for(endpoint in listOf("http://api.openai.com/v1/responses","https://relay.example/v1/responses")) {
            assertThrows(IllegalArgumentException::class.java) { store().save(key.copy(endpoint=endpoint)) }
            assertEquals(key,store().restore())
        }
        val proxy=Access(UUID.randomUUID().toString(),"another-model","https://relay.example/v1/responses")
        store().save(proxy)
        assertEquals(proxy,store().restore())
        store().clear()
        assertFalse(environment.connectionFile.exists())
        assertEquals(0,environment.keyCount)
        assertNull(store().restore())
    }

    @Test fun savedLocalKeysAreEncryptedAndCanBeRemovedWithoutLosingTheCloudConnection() {
        val cloud=Access(UUID.randomUUID().toString(),"test-model","https://relay.example/v1/responses")
        val device=DeviceConfig(8080,UUID.randomUUID().toString(),18765,"avs_test_0123456789abcdef")
        val combined=cloud.copy(device=device)
        store().save(cloud)
        assertNull(store().restore()!!.device)
        store().save(combined)
        assertEquals(combined,store().restore())
        val bytes=environment.connectionFile.readBytes().toString(Charsets.ISO_8859_1)
        for(secret in listOf(device.cpmToken,device.screenToken,cloud.token)) {
            assertFalse(bytes.contains(secret))
            assertFalse(combined.toString().contains(secret))
            assertFalse(device.toString().contains(secret))
        }
        for(secret in listOf(device.cpmToken,device.screenToken)) {
            assertThrows(IllegalArgumentException::class.java) { store().save(combined.copy(token=secret)) }
            assertEquals(combined,store().restore())
        }
        for(chosen in listOf(device.copy(model=LocalModel.LIGHT),
            device.copy(model=LocalModel.CUSTOM,customId="local/minicpm-small:Q4"))) {
            val switched=combined.copy(device=chosen)
            store().save(switched)
            assertEquals(switched,store().restore())
            assertFalse(environment.connectionFile.readBytes().toString(Charsets.ISO_8859_1).contains(chosen.modelId))
        }
        store().save(cloud)
        assertEquals(cloud,store().restore())
    }

    @Test fun corruptedOrTruncatedDataCannotBecomeAConnection() {
        store().save(direct())
        val file=environment.connectionFile
        val record=file.readBytes()
        file.writeBytes(record.clone().apply { this[lastIndex]=(last().toInt() xor 1).toByte() })
        assertThrows(java.security.GeneralSecurityException::class.java) { store().restore() }
        file.writeBytes(record.copyOf(12))
        assertThrows(IllegalArgumentException::class.java) { store().restore() }
        store().clear()
        assertNull(store().restore())
    }

    @Test fun missingDeviceKeyRequiresNewCredentials() {
        store().save(direct())
        val keys=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keys.deleteEntry(keys.aliases().nextElement())
        assertThrows(java.io.IOException::class.java) { store().restore() }
        assertEquals(0,environment.keyCount)
        val replacement=direct()
        store().save(replacement)
        assertEquals(replacement,store().restore())
    }
}
