package com.tvbridge.app.cast.airplay.protocol

import java.math.BigInteger
import java.nio.charset.Charset
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object MediaKeys {

    private val UTF_8 = Charset.forName("UTF-8")

    @Throws(Exception::class)
    fun sessionKey(fairPlayKey: ByteArray, sharedSecret: ByteArray?): ByteArray {
        if (sharedSecret == null) {
            return fairPlayKey.clone()
        }
        val digest = MessageDigest.getInstance("SHA-512")
        digest.update(fairPlayKey)
        digest.update(sharedSecret)
        return digest.digest().copyOf(16)
    }

    fun unsignedDecimal(value: Long): String {
        if (value >= 0) {
            return value.toString()
        }
        return BigInteger(
            1,
            byteArrayOf(
                (value ushr 56).toByte(),
                (value ushr 48).toByte(),
                (value ushr 40).toByte(),
                (value ushr 32).toByte(),
                (value ushr 24).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte(),
            ),
        ).toString()
    }

    class MirrorDecryptor @Throws(Exception::class) constructor(
        sessionKey: ByteArray,
        streamConnectionId: Long,
    ) {
        private val blockCipher: Cipher
        private val counter: ByteArray
        private val keystream = ByteArray(16)
        private var keystreamPosition = 16
        private var counterBlocks = ByteArray(0)
        private var keystreamBlocks = ByteArray(0)

        init {
            val connection = unsignedDecimal(streamConnectionId)
            val digest = MessageDigest.getInstance("SHA-512")
            digest.update(("AirPlayStreamKey$connection").toByteArray(UTF_8))
            digest.update(sessionKey, 0, 16)
            val key = digest.digest().copyOf(16)
            digest.update(("AirPlayStreamIV$connection").toByteArray(UTF_8))
            digest.update(sessionKey, 0, 16)
            counter = digest.digest().copyOf(16)

            blockCipher = Cipher.getInstance("AES/ECB/NoPadding")
            blockCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        }

        @Throws(Exception::class)
        fun decrypt(data: ByteArray, offset: Int, length: Int) {
            var position = offset
            val end = offset + length
            while (position < end && keystreamPosition < 16) {
                data[position] = (data[position].toInt() xor keystream[keystreamPosition].toInt()).toByte()
                position++
                keystreamPosition++
            }
            val remaining = end - position
            if (remaining == 0) {
                return
            }
            val blocks = (remaining + 15) / 16
            val bytes = blocks * 16
            if (counterBlocks.size < bytes) {
                counterBlocks = ByteArray(bytes)
                keystreamBlocks = ByteArray(bytes)
            }
            for (block in 0 until blocks) {
                System.arraycopy(counter, 0, counterBlocks, block * 16, 16)
                incrementCounter()
            }
            blockCipher.doFinal(counterBlocks, 0, bytes, keystreamBlocks, 0)
            for (i in 0 until remaining) {
                data[position + i] = (data[position + i].toInt() xor keystreamBlocks[i].toInt()).toByte()
            }
            val used = remaining % 16
            if (used != 0) {
                System.arraycopy(keystreamBlocks, bytes - 16, keystream, 0, 16)
                keystreamPosition = used
            } else {
                keystreamPosition = 16
            }
        }

        private fun incrementCounter() {
            for (i in 15 downTo 0) {
                counter[i]++
                if (counter[i].toInt() != 0) {
                    break
                }
            }
        }
    }

    class AudioDecryptor @Throws(Exception::class) constructor(
        sessionKey: ByteArray,
        initializationVector: ByteArray,
    ) {
        private val cipher: Cipher = Cipher.getInstance("AES/CBC/NoPadding")
        private val key: SecretKeySpec = SecretKeySpec(sessionKey, "AES")
        private val iv: IvParameterSpec = IvParameterSpec(initializationVector)

        @Throws(Exception::class)
        fun decrypt(data: ByteArray, offset: Int, length: Int) {
            val encryptedLength = length / 16 * 16
            if (encryptedLength == 0) {
                return
            }
            cipher.init(Cipher.DECRYPT_MODE, key, iv)
            val plain = cipher.doFinal(data, offset, encryptedLength)
            System.arraycopy(plain, 0, data, offset, encryptedLength)
        }
    }
}
