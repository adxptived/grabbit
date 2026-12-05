package com.ytloader.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * U4: секреты (токен GitHub) на диске — только в зашифрованном виде. Ключ AES-256 живёт
 * в Android Keystore и не покидает его, поэтому копия файла без телефона бесполезна.
 * Формат файла: [версия=1][длина IV][IV][шифртекст+тег GCM].
 */
object Secrets {
    private const val TAG = "Secrets"
    private const val ALIAS = "grabbit_secrets_v1"
    private const val VERSION: Byte = 1

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    fun encrypt(plain: String): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val iv = c.iv
        return byteArrayOf(VERSION, iv.size.toByte()) + iv + c.doFinal(plain.toByteArray(Charsets.UTF_8))
    }

    fun decrypt(data: ByteArray): String {
        val ivLen = parseHeader(data)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 2, ivLen))
        return String(c.doFinal(data, 2 + ivLen, data.size - 2 - ivLen), Charsets.UTF_8)
    }

    /** Длина IV из заголовка; бросает исключение на чужом или битом файле. */
    internal fun parseHeader(data: ByteArray): Int {
        require(data.size > 2 && data[0] == VERSION) { "неизвестный формат" }
        val ivLen = data[1].toInt() and 0xFF
        require(ivLen in 12..16 && data.size > 2 + ivLen) { "повреждённый файл" }
        return ivLen
    }

    /**
     * Строка в зашифрованном файле [enc]. Старый незашифрованный файл [legacy] (до 5.8)
     * при первом чтении переносится в [enc] и удаляется.
     */
    class Box(private val enc: File, private val legacy: File? = null) {
        /** S-10: три состояния вместо «пусто» и «не удалось расшифровать» в одном значении. */
        enum class State { EMPTY, AVAILABLE, UNREADABLE }

        @Volatile private var cached: String? = null
        @Volatile private var unreadable = false

        @Synchronized
        fun state(): State = when {
            !cached.isNullOrEmpty() -> State.AVAILABLE
            unreadable -> State.UNREADABLE
            else -> State.EMPTY
        }

        @Synchronized
        fun read(): String {
            cached?.let { return it }
            legacy?.takeIf { it.exists() }?.let { old ->
                val v = runCatching { old.readText().trim() }.getOrDefault("")
                if (write(v)) old.delete()
                return v
            }
            val v = if (!enc.exists()) "" else runCatching { decrypt(enc.readBytes()) }
                .onFailure {
                    unreadable = true
                    AppLog.w(TAG, "Не удалось расшифровать ${enc.name}: ${it.message}")
                }
                .getOrDefault("")
            cached = v
            return v
        }

        /** false — Keystore недоступен: значение не сохранено (лучше спросить снова, чем хранить открыто). */
        @Synchronized
        fun write(value: String): Boolean {
            val v = value.trim()
            if (v.isEmpty()) {
                val ok = runCatching { enc.delete(); legacy?.delete() }.isSuccess
                if (ok) { cached = ""; unreadable = false }
                return ok
            }
            return runCatching {
                val tmp = File(enc.parentFile, enc.name + ".tmp")
                tmp.writeBytes(encrypt(v))
                if (!tmp.renameTo(enc)) { enc.delete(); check(tmp.renameTo(enc)) }
                legacy?.delete()
                true
            }.onSuccess {
                // S-10: кэш обновляется только после успешной записи — иначе UI покажет токен,
                // которого на диске нет
                cached = v
                unreadable = false
            }.onFailure { AppLog.e(TAG, "Keystore недоступен — ${enc.name} не сохранён", it) }.getOrDefault(false)
        }
    }
}
