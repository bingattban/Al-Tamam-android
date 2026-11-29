package com.altamam.app.security

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Versioned authenticated envelope; no password or plaintext key is persisted. */
internal object DatabaseKeyEnvelope {
    private val header = "ATDBKEY1".toByteArray(Charsets.US_ASCII)
    const val KEY_BYTES = 32
    const val SIZE = 8 + 12 + KEY_BYTES + 16

    fun generate(): ByteArray = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }

    fun wrap(dataKey: ByteArray, wrappingKey: SecretKey, identity: String): ByteArray {
        require(dataKey.size == KEY_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
        check(cipher.iv.size == 12)
        cipher.updateAAD(header)
        cipher.updateAAD(identity.toByteArray(Charsets.UTF_8))
        return (header + cipher.iv + cipher.doFinal(dataKey)).also { check(it.size == SIZE) }
    }

    fun unwrap(envelope: ByteArray, wrappingKey: SecretKey, identity: String): ByteArray {
        require(envelope.size == SIZE && envelope.copyOfRange(0, header.size).contentEquals(header)) {
            "Invalid database key envelope"
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(128, envelope.copyOfRange(8, 20)))
        cipher.updateAAD(header)
        cipher.updateAAD(identity.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(envelope, 20, envelope.size - 20).also { check(it.size == KEY_BYTES) }
    }
}
