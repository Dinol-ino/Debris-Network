package com.debris.network.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted local contact book storing verified peer public keys (Ed25519 + X25519)
 * and user-assigned aliases privately on-device. Never shared publicly with strangers.
 */
object ContactStore {
    private const val KEY_ALIAS = "debris_contacts_aes_v1"
    private const val FILE_NAME = "debris_contacts.enc"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    data class SavedContact(val fpHex: String, val keys64: ByteArray, val alias: String)

    fun load(context: Context): List<SavedContact> {
        return runCatching {
            val file = File(context.filesDir, FILE_NAME)
            if (!file.exists()) return emptyList()
            val raw = file.readBytes()
            if (raw.size <= GCM_IV_LEN) return emptyList()
            val iv = raw.copyOfRange(0, GCM_IV_LEN)
            val ct = raw.copyOfRange(GCM_IV_LEN, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val arr = JSONArray(String(cipher.doFinal(ct), Charsets.UTF_8))
            val out = ArrayList<SavedContact>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val keys = Base64.decode(o.getString("keys"), Base64.NO_WRAP)
                if (keys.size == 64) {
                    out.add(SavedContact(o.getString("fp"), keys, o.getString("alias")))
                }
            }
            out
        }.getOrElse { emptyList() }
    }

    fun save(context: Context, contacts: List<SavedContact>) {
        runCatching {
            val arr = JSONArray()
            for (c in contacts) {
                arr.put(
                    JSONObject()
                        .put("fp", c.fpHex)
                        .put("keys", Base64.encodeToString(c.keys64, Base64.NO_WRAP))
                        .put("alias", c.alias)
                )
            }
            val pt = arr.toString().toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(pt)
            val out = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, out, 0, iv.size)
            System.arraycopy(ct, 0, out, iv.size, ct.size)
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            val target = File(context.filesDir, FILE_NAME)
            tmp.writeBytes(out)
            tmp.renameTo(target)
        }
    }

    fun wipe(context: Context) {
        runCatching { File(context.filesDir, FILE_NAME).delete() }
        runCatching { File(context.filesDir, "$FILE_NAME.tmp").delete() }
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }
}

