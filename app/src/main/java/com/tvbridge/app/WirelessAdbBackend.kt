package com.tvbridge.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPair
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

object WirelessAdbBackend {
    private const val CONNECT_SERVICE = "_adb-tls-connect._tcp."

    fun supported(): Boolean = Build.VERSION.SDK_INT >= 30

    @Suppress("DEPRECATION")
    fun discoverConnectPort(context: Context, timeoutMs: Long = 2500L): Int {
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
            nsd.discoverServices(CONNECT_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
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
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("adb", keyPair.private, charArrayOf(), arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf())
        }
        val trustAllLocal = arrayOf<javax.net.ssl.TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val sslContext = SSLContext.getInstance("TLSv1.3").apply {
            init(kmf.keyManagers, trustAllLocal, SecureRandom())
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
