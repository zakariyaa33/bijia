package cn.bijia.app

import android.app.Application
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.util.AtomicFile
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGenerator
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import org.junit.rules.ExternalResource

/**
 * Robolectric has no Android keystore service. Give one test a private alias map.
 * Append the provider so existing TLS, cipher and default AES providers keep their order.
 * Only AndroidKeyStore and explicit KeyGenerator("AES", "AndroidKeyStore") use the map.
 */
internal class AndroidKeyStoreRule : ExternalResource() {
    private val provider = InMemoryAndroidProvider()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    val connectionFile get() = File(app.noBackupFilesDir, "shijia-connection.bin")
    val keyCount get() = provider.aliases.size

    private fun clearTestData() {
        AtomicFile(connectionFile).delete()
        check(app.getSharedPreferences("preferences", Context.MODE_PRIVATE).edit().clear().commit())
    }

    override fun before() {
        clearTestData()
        check(Security.addProvider(provider) > 0) { "An AndroidKeyStore provider is already installed." }
    }

    override fun after() {
        try {
            if (Security.getProvider(provider.name) === provider) Security.removeProvider(provider.name)
        } finally {
            provider.aliases.clear()
            clearTestData()
        }
    }
}

@Suppress("DEPRECATION")
private class InMemoryAndroidProvider : Provider("AndroidKeyStore", 1.0, "Robolectric test only") {
    val aliases = ConcurrentHashMap<String, SecretKey>()

    init {
        putService(object : Provider.Service(
            this@InMemoryAndroidProvider, "KeyStore", "AndroidKeyStore", AliasStore::class.java.name, null, null
        ) {
            override fun newInstance(constructorParameter: Any?): Any = AliasStore(this@InMemoryAndroidProvider.aliases)
        })
        putService(object : Provider.Service(
            this@InMemoryAndroidProvider, "KeyGenerator", "AES", AliasGenerator::class.java.name, null, null
        ) {
            override fun newInstance(constructorParameter: Any?): Any = AliasGenerator(this@InMemoryAndroidProvider.aliases)
        })
    }
}

private class AliasGenerator(private val keys: ConcurrentHashMap<String, SecretKey>) : KeyGeneratorSpi() {
    private lateinit var alias: String
    private val delegate = KeyGenerator.getInstance("AES", "SunJCE")

    override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) {
        require(params is KeyGenParameterSpec)
        alias = params.keystoreAlias
        delegate.init(params.keySize.takeIf { it > 0 } ?: 256, random ?: SecureRandom())
    }

    override fun engineGenerateKey(): SecretKey = delegate.generateKey().also { keys[alias] = it }
    override fun engineInit(random: SecureRandom?) { error("An alias is required.") }
    override fun engineInit(keysize: Int, random: SecureRandom?) { error("An alias is required.") }
}

private class AliasStore(private val keys: ConcurrentHashMap<String, SecretKey>) : KeyStoreSpi() {
    override fun engineLoad(stream: InputStream?, password: CharArray?) { require(stream == null) }
    override fun engineGetKey(alias: String, password: CharArray?): Key? = keys[alias]
    override fun engineDeleteEntry(alias: String) { keys.remove(alias) }
    override fun engineContainsAlias(alias: String) = keys.containsKey(alias)
    override fun engineSize() = keys.size
    override fun engineAliases() = Collections.enumeration(keys.keys)
    override fun engineIsKeyEntry(alias: String) = keys.containsKey(alias)
    override fun engineIsCertificateEntry(alias: String) = false
    override fun engineGetCreationDate(alias: String): Date? = if (keys.containsKey(alias)) Date(0) else null
    override fun engineGetCertificate(alias: String): Certificate? = null
    override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
    override fun engineGetCertificateAlias(cert: Certificate?): String? = null
    override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<out Certificate>?) {
        error("Only generated aliases are supported.")
    }
    override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<out Certificate>?) {
        error("Only generated aliases are supported.")
    }
    override fun engineSetCertificateEntry(alias: String, cert: Certificate) { error("Certificates not supported.") }
    override fun engineStore(stream: OutputStream?, password: CharArray?) { error("In-memory test only.") }
}
