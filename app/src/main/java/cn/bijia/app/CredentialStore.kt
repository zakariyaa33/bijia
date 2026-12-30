package cn.bijia.app

import android.content.Context
import cn.bijia.app.device.DeviceConfig
import cn.bijia.app.device.LocalModel
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.IOException
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/**
 * A single encrypted record keeps the API token bound to its service and model.
 * There is no software-key or plaintext fallback in the app.
 */
internal class CredentialStore(context:Context) {
    private val file=File(context.noBackupFilesDir,"shijia-connection.bin")
    private val pending=File(context.noBackupFilesDir,"shijia-connection.bin.new")

    private companion object {
        const val PROVIDER="AndroidKeyStore"
        const val ALIAS="cn.bijia.app.connection.v1"
        const val TRANSFORMATION="AES/GCM/NoPadding"
        const val IV_BYTES=12
        const val TAG_BITS=128
        val header="SHIJIA-1".toByteArray(Charsets.US_ASCII)
        val lock=Any()
    }

    fun exists()=file.exists()

    private fun keyStore()=KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun key(create:Boolean):SecretKey {
        val stored=keyStore().getKey(ALIAS,null)
        if(stored is SecretKey) return stored
        if(!create) throw IOException("Missing connection key")
        val spec=KeyGenParameterSpec.Builder(ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,PROVIDER)
            .apply { init(spec) }.generateKey()
    }

    private fun validate(access:Access) {
        require(secureUrl(access.endpoint))
        require(access.token.length in 1..1024 && access.token.all { it.code in 33..126 })
        require(access.endpoint==defaultEndpoint || !access.token.startsWith("sk-"))
        access.device?.let {
            require(access.token!=it.cpmToken && access.token!=it.screenToken && access.token!=it.customId)
            require(access.model!=it.cpmToken && access.model!=it.screenToken)
        }
        require(access.model.matches(Regex("""[^\s\p{Cc}\p{Cf}]{1,512}""")))
    }

    fun save(access:Access)=synchronized(lock) {
        validate(access)
        val cipher=Cipher.getInstance(TRANSFORMATION)
        // AndroidKeyStore chooses a fresh random nonce for every encryption.
        cipher.init(Cipher.ENCRYPT_MODE,key(create=true))
        val iv=cipher.iv
        check(iv.size==IV_BYTES)
        cipher.updateAAD(header)
        val record=JSONObject().put("token",access.token).put("endpoint",access.endpoint).put("model",access.model)
        access.device?.let {
            record.put("device",JSONObject().put("cpmPort",it.cpmPort).put("cpmToken",it.cpmToken)
                .put("localModel",it.model.name).put("customId",it.customId)
                .put("screenPort",it.screenPort).put("screenToken",it.screenToken))
        }
        val data=record.toString().toByteArray(Charsets.UTF_8)
        val encrypted=try { header+iv+cipher.doFinal(data) } finally { data.fill(0) }
        // Both files are in the same private directory. Never remove the last
        // working record before the replacement is durable and ready to rename.
        try {
            FileOutputStream(pending).use {
                it.write(encrypted)
                it.fd.sync()
            }
            Files.move(pending.toPath(),file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
            check(file.readBytes().contentEquals(encrypted))
        } finally {
            pending.delete()
        }
    }

    fun restore():Access?=synchronized(lock) {
        if(!exists()) return@synchronized null
        val offset=header.size+IV_BYTES
        require(file.length() in (offset+TAG_BITS/8+1).toLong()..32768L)
        val bytes=file.readBytes()
        require(bytes.copyOfRange(0,header.size).contentEquals(header))
        val cipher=Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE,key(create=false),
            GCMParameterSpec(TAG_BITS,bytes,header.size,IV_BYTES))
        cipher.updateAAD(header)
        val decrypted=cipher.doFinal(bytes,offset,bytes.size-offset)
        try {
            val data=JSONObject(String(decrypted,Charsets.UTF_8))
            val device=data.optJSONObject("device")?.let {
                DeviceConfig(it.getInt("cpmPort"),it.getString("cpmToken"),it.getInt("screenPort"),it.getString("screenToken"),
                    LocalModel.valueOf(it.optString("localModel",LocalModel.FLAGSHIP.name)),it.optString("customId",""))
            }
            Access(data.getString("token"),data.getString("model"),data.getString("endpoint"),device).also(::validate)
        } finally {
            decrypted.fill(0)
        }
    }

    fun clear()=synchronized(lock) {
        Files.deleteIfExists(pending.toPath())
        Files.deleteIfExists(file.toPath())
        check(!exists())
        val store=keyStore()
        if(store.containsAlias(ALIAS)) store.deleteEntry(ALIAS)
    }
}
