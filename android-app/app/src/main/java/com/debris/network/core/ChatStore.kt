package com.debris.network.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.debris.network.ui.ChatLine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted local storage for chat history (max 300 messages) and user nickname.
 * Uses Android Keystore AES-256-GCM; wiped on Panic Wipe.
 */
object ChatStore {
    private const val KEY_ALIAS = "debris_chat_aes_v1"
    private const val FILE_NAME = "debris_chat.enc"
    private const val MAX_HISTORY = 300
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    data class StoredState(val nickname: String, val messages: List<ChatLine>)

    fun load(context: Context): StoredState {
        return runCatching {
            val file = File(context.filesDir, FILE_NAME)
            if (!file.exists()) return StoredState("", emptyList())
            val raw = file.readBytes()
            if (raw.size <= GCM_IV_LEN) return StoredState("", emptyList())
            val iv = raw.copyOfRange(0, GCM_IV_LEN)
            val ct = raw.copyOfRange(GCM_IV_LEN, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val json = JSONObject(String(cipher.doFinal(ct), Charsets.UTF_8))
            val nick = json.optString("nickname", "")
            val arr = json.optJSONArray("messages") ?: JSONArray()
            val list = ArrayList<ChatLine>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    ChatLine(
                        id = o.getString("id"),
                        timestamp = o.getString("ts"),
                        senderHex = o.getString("sender"),
                        text = o.getString("text"),
                        hops = o.getInt("hops"),
                        isSelf = o.getBoolean("self"),
                        isDm = o.optBoolean("dm", false)
                    )
                )
            }
            StoredState(nick, list)
        }.getOrElse { StoredState("", emptyList()) }
    }

    fun save(context: Context, nickname: String, messages: List<ChatLine>) {
        runCatching {
            val trimmed = if (messages.size > MAX_HISTORY) messages.takeLast(MAX_HISTORY) else messages
            val arr = JSONArray()
            for (m in trimmed) {
                arr.put(
                    JSONObject()
                        .put("id", m.id)
                        .put("ts", m.timestamp)
                        .put("sender", m.senderHex)
                        .put("text", m.text)
                        .put("hops", m.hops)
                        .put("self", m.isSelf)
                        .put("dm", m.isDm)
                )
            }
            val root = JSONObject().put("nickname", nickname).put("messages", arr)
            val pt = root.toString().toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(pt)
            val out = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, out, 0, iv.size)
            System.arraycopy(ct, 0, out, iv.size, ct.size)
            File(context.filesDir, FILE_NAME).writeBytes(out)
        }
    }

    fun wipe(context: Context) {
        runCatching { File(context.filesDir, FILE_NAME).delete() }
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

