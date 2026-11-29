package me.rerere.rikkahub.data.orbis.plugins

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Device-local connection settings are never included in a shareable plugin package or backup. */
internal class PluginSecrets(context:Context,owner:String,id:String) {
    init {require(owner.matches(Regex("[A-Za-z0-9_-]{1,80}")) && id.matches(Regex("[A-Za-z0-9_-]{1,80}")))}
    private val root=File(context.noBackupFilesDir,"personal-plugin-secrets/$owner/$id")
    private val scope="$owner/$id/"
    private fun file(name:String):File {
        require(name.matches(Regex("[A-Za-z0-9_-]{1,80}"))) {"plugin_secret_name_invalid"}
        return File(root,"$name.enc")
    }
    private fun key():SecretKey=synchronized(PluginSecrets::class.java) {
        val store=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
        (store.getKey(ALIAS,null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun get(name:String):String? {
        val file=file(name);if(!file.isFile) return null
        val parts=file.readText().split(':',limit=2)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,Base64.getDecoder().decode(parts[0])))
        cipher.updateAAD((scope+name).toByteArray())
        return cipher.doFinal(Base64.getDecoder().decode(parts[1])).toString(Charsets.UTF_8)
    }
    fun set(name:String,value:String) {
        require(value.toByteArray().size<=16000) {"plugin_secret_size"}
        val file=file(name);root.mkdirs()
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key());cipher.updateAAD((scope+name).toByteArray())
        val text=Base64.getEncoder().encodeToString(cipher.iv)+":"+Base64.getEncoder().encodeToString(cipher.doFinal(value.toByteArray()))
        val atomic=android.util.AtomicFile(file);val stream=atomic.startWrite()
        try {stream.write(text.toByteArray());atomic.finishWrite(stream)} catch(e:Throwable) {atomic.failWrite(stream);throw e}
    }
    fun remove(name:String)=file(name).delete()
    fun deleteAll() {root.deleteRecursively()}
    companion object {private const val ALIAS="orbis-personal-plugin-connections-v1"}
}
