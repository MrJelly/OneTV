package com.tvbridge.app.cast.airplay.protocol

import net.i2p.crypto.eddsa.EdDSAEngine
import net.i2p.crypto.eddsa.EdDSAPrivateKey
import net.i2p.crypto.eddsa.EdDSAPublicKey
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable
import net.i2p.crypto.eddsa.spec.EdDSAParameterSpec
import net.i2p.crypto.eddsa.spec.EdDSAPrivateKeySpec
import net.i2p.crypto.eddsa.spec.EdDSAPublicKeySpec
import org.whispersystems.curve25519.Curve25519
import java.nio.charset.Charset
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class LegacyPairing(identitySeed: ByteArray) {

    private val identityPrivateKey: EdDSAPrivateKey =
        EdDSAPrivateKey(EdDSAPrivateKeySpec(identitySeed, ED25519))
    private val identityPublicKey: ByteArray = identityPrivateKey.abyte

    private var clientEdPublicKey: ByteArray? = null
    private var clientEcdhPublicKey: ByteArray? = null
    private var serverEcdhPublicKey: ByteArray? = null
    private var sharedSecret: ByteArray? = null
    private var verified = false

    fun pairSetup(): ByteArray = identityPublicKey.clone()

    @Throws(Exception::class)
    fun pairVerify(request: ByteArray): ByteArray {
        if (request.size < 4) {
            throw IllegalArgumentException("pair-verify request too short")
        }
        if (request[0] == 1.toByte()) {
            if (request.size != 4 + 32 + 32) {
                throw IllegalArgumentException("pair-verify step 1 has length ${request.size}")
            }
            val clientEcdh = request.copyOfRange(4, 36)
            val clientEd = request.copyOfRange(36, 68)
            clientEcdhPublicKey = clientEcdh
            clientEdPublicKey = clientEd

            val curve = Curve25519.getInstance(Curve25519.JAVA)
            val keyPair = curve.generateKeyPair()
            val serverEcdh = keyPair.publicKey
            serverEcdhPublicKey = serverEcdh
            sharedSecret = curve.calculateAgreement(clientEcdh, keyPair.privateKey)

            val signedData = concatenate(serverEcdh, clientEcdh)
            val signer = EdDSAEngine(MessageDigest.getInstance("SHA-512"))
            signer.initSign(identityPrivateKey)
            val signature = signer.signOneShot(signedData)

            val encryptedSignature = createCipher().doFinal(signature)
            verified = false
            return concatenate(serverEcdh, encryptedSignature)
        }

        if (request.size != 4 + 64 || sharedSecret == null) {
            throw IllegalArgumentException("pair-verify step 2 out of order or length ${request.size}")
        }
        val cipher = createCipher()
        cipher.update(ByteArray(64))
        val signature = cipher.doFinal(request, 4, 64)

        val verifier = EdDSAEngine(MessageDigest.getInstance("SHA-512"))
        verifier.initVerify(EdDSAPublicKey(EdDSAPublicKeySpec(clientEdPublicKey, ED25519)))
        verified = verifier.verifyOneShot(
            concatenate(clientEcdhPublicKey!!, serverEcdhPublicKey!!),
            signature,
        )
        return ByteArray(0)
    }

    fun isVerified(): Boolean = verified

    fun getSharedSecret(): ByteArray? = sharedSecret

    @Throws(Exception::class)
    private fun createCipher(): Cipher {
        val secret = sharedSecret!!
        val key = sha512Prefix("Pair-Verify-AES-Key", secret)
        val iv = sha512Prefix("Pair-Verify-AES-IV", secret)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher
    }

    companion object {
        private const val TAG = "Pairing"
        private val UTF_8 = Charset.forName("UTF-8")
        private val ED25519: EdDSAParameterSpec =
            EdDSANamedCurveTable.getByName(EdDSANamedCurveTable.ED_25519)

        fun publicKeyForSeed(identitySeed: ByteArray): ByteArray =
            EdDSAPrivateKey(EdDSAPrivateKeySpec(identitySeed, ED25519)).abyte

        @Throws(Exception::class)
        private fun sha512Prefix(label: String, secret: ByteArray): ByteArray {
            val digest = MessageDigest.getInstance("SHA-512")
            digest.update(label.toByteArray(UTF_8))
            digest.update(secret)
            return digest.digest().copyOf(16)
        }

        private fun concatenate(first: ByteArray, second: ByteArray): ByteArray {
            val result = ByteArray(first.size + second.size)
            System.arraycopy(first, 0, result, 0, first.size)
            System.arraycopy(second, 0, result, first.size, second.size)
            return result
        }
    }
}
