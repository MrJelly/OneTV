package com.tvbridge.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.ssl.SSLSockets
import android.os.Build
import net.i2p.crypto.eddsa.math.GroupElement
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPair
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.X509KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

object WirelessAdbBackend {
    private const val CONNECT_SERVICE = "_adb-tls-connect._tcp."
    private const val PAIRING_VERSION: Byte = 1
    private const val PACKET_SPAKE2_MSG: Byte = 0
    private const val PACKET_PEER_INFO: Byte = 1
    private const val PEER_INFO_SIZE = 8192
    private const val PEER_TYPE_RSA_PUB_KEY: Byte = 0
    private val CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
    private val SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
    private val HKDF_INFO = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.US_ASCII)

    fun supported(): Boolean = Build.VERSION.SDK_INT >= 30
    fun pairingSupported(): Boolean = Build.VERSION.SDK_INT >= 31

    fun discoverConnectPort(context: Context, timeoutMs: Long = 2500L): Int =
        discoverPort(context, CONNECT_SERVICE, timeoutMs)

    fun pair(context: Context, keyPair: KeyPair, keyDir: File, code: String) {
        if (Build.VERSION.SDK_INT < 31) error("无线配对码需要 Android 12 及以上系统")
        val port = discoverPort(context, "_adb-tls-pairing._tcp.", 4000L)
        check(port > 0) { "请在设备无线调试中打开「使用配对码配对设备」并保持页面打开" }
        val raw = Socket()
        var tls: SSLSocket? = null
        try {
            raw.connect(InetSocketAddress("127.0.0.1", port), 8_000)
            raw.soTimeout = 10_000
            tls = upgradeToTls(raw, keyPair, keyDir, 10_000)
            val exported = SSLSockets.exportKeyingMaterial(tls, "adb-label\u0000", null, 64)
            check(exported != null && exported.size == 64) { "TLS 密钥导出失败" }
            val input = DataInputStream(tls.inputStream)
            val output = DataOutputStream(tls.outputStream)
            val spake = Spake25519(alice = true, myName = CLIENT_NAME, theirName = SERVER_NAME)
            val myMsg = spake.generateMsg(code.toByteArray(Charsets.US_ASCII) + exported)
            writePacket(output, PACKET_SPAKE2_MSG, myMsg)
            val theirMsg = readPacket(input, PACKET_SPAKE2_MSG, 32..32)
            val keyMaterial = spake.processMsg(theirMsg)
            val aesKey = hkdfSha256(keyMaterial, HKDF_INFO, 16)
            val peerInfo = ByteArray(PEER_INFO_SIZE)
            peerInfo[0] = PEER_TYPE_RSA_PUB_KEY
            val pubBytes = "${AdbWire.publicKey(keyPair.public as RSAPublicKey)} OneTV\u0000".toByteArray(Charsets.US_ASCII)
            System.arraycopy(pubBytes, 0, peerInfo, 1, minOf(pubBytes.size, PEER_INFO_SIZE - 1))
            val encrypted = aesGcm(Cipher.ENCRYPT_MODE, aesKey, peerInfo)
            writePacket(output, PACKET_PEER_INFO, encrypted)
            val serverEncrypted = readPacket(input, PACKET_PEER_INFO, 17..(PEER_INFO_SIZE + 16))
            aesGcm(Cipher.DECRYPT_MODE, aesKey, serverEncrypted)
        } finally {
            runCatching { tls?.close() }
            runCatching { raw.close() }
        }
    }

    private fun writePacket(output: DataOutputStream, type: Byte, payload: ByteArray) {
        output.writeByte(PAIRING_VERSION.toInt())
        output.writeByte(type.toInt())
        output.writeInt(payload.size)
        output.write(payload)
        output.flush()
    }

    private fun readPacket(input: DataInputStream, expectedType: Byte, expectedSize: IntRange): ByteArray {
        val version = input.readByte()
        val type = input.readByte()
        val size = input.readInt()
        check(version == PAIRING_VERSION && type == expectedType && size in expectedSize) {
            "无线配对协议响应异常 (v=$version type=$type size=$size)"
        }
        return ByteArray(size).also(input::readFully)
    }

    internal fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(1.toByte())
        return mac.doFinal().copyOf(length)
    }

    private fun aesGcm(mode: Int, key: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteArray(12)))
            doFinal(data)
        }

    internal class Spake25519(
        private val alice: Boolean,
        private val myName: ByteArray,
        private val theirName: ByteArray,
        private val random: SecureRandom = SecureRandom()
    ) {
        private lateinit var privateKey: ByteArray
        private lateinit var passwordHash: ByteArray
        private lateinit var passwordScalar: ByteArray
        private lateinit var myMsg: ByteArray

        fun generateMsg(password: ByteArray): ByteArray {
            passwordHash = MessageDigest.getInstance("SHA-512").digest(password)
            passwordScalar = ED25519.scalarOps.reduce(passwordHash.copyOf())
            alignForAndroid(passwordScalar)
            privateKey = ByteArray(32).also(random::nextBytes)
            privateKey[0] = (privateKey[0].toInt() and 248).toByte()
            privateKey[31] = ((privateKey[31].toInt() and 63) or 64).toByte()
            val blind = scalarMul(if (alice) POINT_M else POINT_N, passwordScalar)
            myMsg = ED25519.b.scalarMultiply(privateKey).add(blind.toCached()).toP3().toByteArray()
            return myMsg.copyOf()
        }

        fun processMsg(theirMsg: ByteArray): ByteArray {
            require(theirMsg.size == 32) { "Invalid SPAKE2 message length" }
            val peer = GroupElement(ED25519.curve, theirMsg)
            val mask = scalarMul(if (alice) POINT_N else POINT_M, passwordScalar)
            val unmasked = peer.sub(mask.toCached()).toP3()
            val shared = scalarMul(unmasked, privateKey).toByteArray()
            val digest = MessageDigest.getInstance("SHA-512")
            fun updateWithLen(bytes: ByteArray) {
                val len = bytes.size.toLong()
                val header = ByteArray(8) { i -> ((len ushr (i * 8)) and 0xffL).toByte() }
                digest.update(header)
                digest.update(bytes)
            }
            if (alice) {
                updateWithLen(myName)
                updateWithLen(theirName)
                updateWithLen(myMsg)
                updateWithLen(theirMsg)
            } else {
                updateWithLen(theirName)
                updateWithLen(myName)
                updateWithLen(theirMsg)
                updateWithLen(myMsg)
            }
            updateWithLen(shared)
            updateWithLen(passwordHash)
            return digest.digest()
        }

        companion object {
            private val ED25519 = EdDSANamedCurveTable.getByName(EdDSANamedCurveTable.ED_25519)
            private val ORDER = hex("edd3f55c1a631258d69cf7a2def9de1400000000000000000000000000000010")

            private fun alignForAndroid(scalar: ByteArray) {
                val multiple = (scalar[0].toInt() * 3) and 7
                var carry = 0
                for (index in scalar.indices) {
                    val value = (scalar[index].toInt() and 255) + (ORDER[index].toInt() and 255) * multiple + carry
                    scalar[index] = value.toByte()
                    carry = value ushr 8
                }
            }
            private val POINT_M = GroupElement(ED25519.curve, hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))
            private val POINT_N = GroupElement(ED25519.curve, hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))

            private fun hex(value: String) = ByteArray(value.length / 2) { i ->
                value.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }

            private fun scalarMul(point: GroupElement, scalarLE: ByteArray): GroupElement {
                var result = ED25519.curve.getZero(GroupElement.Representation.P3)
                var addend = point
                for (byteIndex in 0 until 32) {
                    val b = scalarLE[byteIndex].toInt() and 0xff
                    for (bit in 0 until 8) {
                        if ((b and (1 shl bit)) != 0) result = result.add(addend.toCached()).toP3()
                        addend = addend.dbl().toP3()
                    }
                }
                return result
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun discoverPort(context: Context, service: String, timeoutMs: Long): Int {
        if (Build.VERSION.SDK_INT < 30) return -1
        val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return -1
        val localAddresses = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces()?.asSequence()
                ?.flatMap { it.inetAddresses.asSequence() }
                ?.mapNotNull { it.hostAddress?.substringBefore('%') }
                ?.toSet()
        }.getOrNull().orEmpty()
        val foundPort = AtomicInteger(-1)
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val done = CountDownLatch(1)
        val pending = java.util.ArrayDeque<NsdServiceInfo>()
        var resolving = false
        fun resolveNext() {
            val next: NsdServiceInfo
            synchronized(pending) {
                if (stopped.get() || resolving || foundPort.get() > 0) return
                next = pending.poll() ?: return
                resolving = true
            }
            runCatching {
                nsd.resolveService(next, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                        synchronized(pending) { resolving = false }
                        resolveNext()
                    }
                    override fun onServiceResolved(info: NsdServiceInfo?) {
                        val port = info?.port ?: -1
                        val host = info?.host
                        val isLocal = host != null && (host.isLoopbackAddress ||
                            host.hostAddress?.substringBefore('%') in localAddresses)
                        if (isLocal && port in 1024..65535 && foundPort.compareAndSet(-1, port)) {
                            done.countDown()
                        }
                        synchronized(pending) { resolving = false }
                        resolveNext()
                    }
                })
            }.onFailure {
                synchronized(pending) { resolving = false }
                resolveNext()
            }
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) { done.countDown() }
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || stopped.get() || foundPort.get() > 0) return
                synchronized(pending) { if (!stopped.get()) pending.add(serviceInfo) }
                resolveNext()
            }
        }
        return try {
            nsd.discoverServices(service, NsdManager.PROTOCOL_DNS_SD, listener)
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
            foundPort.get()
        } catch (_: Throwable) {
            -1
        } finally {
            stopped.set(true)
            synchronized(pending) { pending.clear() }
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    fun upgradeToTls(socket: Socket, keyPair: KeyPair, keyDir: File, timeoutMs: Int): SSLSocket {
        val cert = loadOrCreateCert(keyPair, keyDir)
        val identity = object : X509KeyManager {
            override fun getClientAliases(type: String, issuers: Array<out Principal>?) =
                if (type == "RSA") arrayOf("adb") else null
            override fun chooseClientAlias(types: Array<out String>, issuers: Array<out Principal>?, socket: Socket?) =
                if ("RSA" in types) "adb" else null
            override fun getCertificateChain(alias: String?) = if (alias == "adb") arrayOf(cert) else null
            override fun getPrivateKey(alias: String?) = if (alias == "adb") keyPair.private else null
            override fun getServerAliases(type: String, issuers: Array<out Principal>?) = null
            override fun chooseServerAlias(type: String, issuers: Array<out Principal>?, socket: Socket?) = null
        }
        val trustAllLocal = arrayOf<javax.net.ssl.TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val sslContext = SSLContext.getInstance("TLSv1.3").apply {
            init(arrayOf(identity), trustAllLocal, SecureRandom())
        }
        val tls = sslContext.socketFactory.createSocket(
            socket,
            socket.inetAddress.hostAddress,
            socket.port,
            true
        ) as SSLSocket
        try {
            tls.enabledProtocols = arrayOf("TLSv1.3")
            tls.soTimeout = timeoutMs
            tls.startHandshake()
            return tls
        } catch (error: Exception) {
            runCatching { tls.close() }
            throw error
        }
    }

    private fun loadOrCreateCert(keyPair: KeyPair, keyDir: File): X509Certificate {
        val certFile = File(keyDir, "adb-tls.der")
        if (certFile.isFile) {
            runCatching {
                val cf = CertificateFactory.getInstance("X.509")
                val loaded = cf.generateCertificate(ByteArrayInputStream(certFile.readBytes())) as X509Certificate
                if (loaded.publicKey == keyPair.public) return loaded
            }
        }
        val der = buildSelfSignedX509(keyPair)
        runCatching { certFile.writeBytes(der) }
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }

    internal fun buildSelfSignedX509(keyPair: KeyPair): ByteArray {
        val serial = derInteger(BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE))
        val sha256WithRsaOid = byteArrayOf(0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b)
        val algId = derSequence(sha256WithRsaOid + byteArrayOf(0x05, 0x00))
        val cnOid = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
        val cnVal = derUtf8("OneTV-ADB")
        val name = derSequence(derSet(derSequence(cnOid + cnVal)))
        val now = System.currentTimeMillis()
        val validity = derSequence(derGeneralizedTime(Date(now - 86_400_000L)) + derGeneralizedTime(Date(now + 315_360_000_000L)))
        val spki = keyPair.public.encoded
        val version = derExplicit(0, derInteger(BigInteger.valueOf(2)))
        val tbs = derSequence(version + serial + algId + name + validity + name + spki)
        val sig = Signature.getInstance("SHA256withRSA").run {
            initSign(keyPair.private as PrivateKey)
            update(tbs)
            sign()
        }
        return derSequence(tbs + algId + derBitString(sig))
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len < 0x100 -> { out.write(0x81); out.write(len) }
            len < 0x10000 -> { out.write(0x82); out.write(len shr 8); out.write(len and 0xff) }
            else -> { out.write(0x83); out.write(len shr 16); out.write((len shr 8) and 0xff); out.write(len and 0xff) }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun derSequence(c: ByteArray) = derTag(0x30, c)
    private fun derSet(c: ByteArray) = derTag(0x31, c)
    private fun derExplicit(n: Int, c: ByteArray) = derTag(0xA0 or n, c)
    private fun derInteger(v: BigInteger) = derTag(0x02, v.toByteArray())
    private fun derUtf8(s: String) = derTag(0x0C, s.toByteArray(Charsets.UTF_8))
    private fun derBitString(c: ByteArray) = derTag(0x03, byteArrayOf(0x00) + c)
    private fun derGeneralizedTime(d: Date): ByteArray {
        val fmt = java.text.SimpleDateFormat("yyyyMMddHHmmss'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        return derTag(0x18, fmt.format(d).toByteArray(Charsets.US_ASCII))
    }
}
