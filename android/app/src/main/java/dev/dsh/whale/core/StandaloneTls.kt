package dev.dsh.whale.core

import java.net.InetSocketAddress
import java.net.Socket
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient

/**
 * Restricted per-endpoint TLS pinning for standalone IP mode (protocol §46.2).
 * Never installs roots globally, never relaxes Android network security config, and never falls back to ws://.
 */
object StandaloneTls {

    fun spkiSha256Pin(cert: X509Certificate): String =
        StandaloneRelay.encodeBase64Url(MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded))

    fun hasIpSan(cert: X509Certificate, expectedIp: String): Boolean {
        val expected = ipLiteralBytes(expectedIp) ?: return false
        val sans = runCatching { cert.subjectAlternativeNames }.getOrNull() ?: return false
        for (entry in sans) {
            if (entry.size < 2 || (entry[0] as? Int) != 7) continue
            val value = entry[1]
            if (value is ByteArray && value.contentEquals(expected)) return true
            if (value is String) {
                val bytes = ipLiteralBytes(value.removePrefix("[").removeSuffix("]"))
                if (bytes != null && bytes.contentEquals(expected)) return true
            }
        }
        return false
    }

    fun verifyPinnedLeaf(
        cert: X509Certificate,
        expectedIp: String,
        expectedPin: String,
        now: Date = Date(),
    ) {
        try { cert.checkValidity(now) } catch (_: Exception) {
            throw CertificateException("certificate is outside its validity window")
        }
        val publicKey = cert.publicKey as? ECPublicKey ?: throw CertificateException("certificate public key is not P-256 EC")
        verifyP256Parameters(publicKey)
        if (cert.subjectX500Principal != cert.issuerX500Principal) {
            throw CertificateException("pinned leaf is not self-issued")
        }
        try {
            cert.verify(publicKey)
        } catch (_: Exception) {
            throw CertificateException("pinned leaf self-signature verification failed")
        }
        val eku = runCatching { cert.extendedKeyUsage }.getOrNull()
        if (eku == null || SERVER_AUTH_EKU !in eku) {
            throw CertificateException("certificate does not allow TLS server authentication")
        }
        val keyUsage = cert.keyUsage
        if (keyUsage != null && (keyUsage.isEmpty() || !keyUsage[0])) {
            throw CertificateException("certificate key usage disallows digitalSignature")
        }
        val computed = spkiSha256Pin(cert)
        if (!MessageDigest.isEqual(computed.toByteArray(Charsets.US_ASCII), expectedPin.toByteArray(Charsets.US_ASCII))) {
            throw CertificateException("certificate SPKI pin mismatch")
        }
        if (!hasIpSan(cert, expectedIp)) throw CertificateException("certificate has no matching IP SAN")
    }

    private fun verifyP256Parameters(key: ECPublicKey) {
        val params = key.params ?: throw CertificateException("EC parameters missing")
        val field = params.curve.field as? ECFieldFp ?: throw CertificateException("P-256 requires prime field")
        if (field.p != P256_FIELD_PRIME || params.order != P256_GROUP_ORDER || params.cofactor != 1) {
            throw CertificateException("EC curve parameters are not secp256r1 (P-256)")
        }
    }

    fun ipLiteralBytes(host: String): ByteArray? {
        val clean = host.removePrefix("[").removeSuffix("]")
        if (isIpv4Literal(clean)) return clean.split('.').map { it.toInt().toByte() }.toByteArray()
        if (':' in clean) return StandaloneOrigin.parseIpv6(clean)
        return null
    }

    fun pinnedHttpClient(publicOrigin: String, pin: String, base: OkHttpClient): OkHttpClient {
        if (!StandaloneRelay.isValidPin(pin)) throw CertificateException("pin format invalid")
        val origin = StandaloneOrigin.normalizePublicOrigin(publicOrigin)
        val host = StandaloneOrigin.hostOf(origin)
        if (!isIpv4Literal(host) && !host.contains(':')) throw CertificateException("pin only supported for IP origin")
        val bundle = pinnedTrustBundle(host, StandaloneOrigin.portOf(origin), pin)
        return restrictedClient(bundle.first, bundle.second, bundle.third, base)
    }

    /** Internal bundle so JVM tests can exercise identical verification on loopback SSL sockets. */
    @android.annotation.SuppressLint("CustomX509TrustManager") // Intentional per-origin SPKI pin, never global trust
    internal fun pinnedTrustBundle(
        expectedIp: String,
        expectedPort: Int,
        pin: String,
    ): Triple<SSLContext, X509TrustManager, HostnameVerifier> {
        val expectedBytes = ipLiteralBytes(expectedIp) ?: throw CertificateException("expected IP must be a literal")

        val trustManager = object : X509ExtendedTrustManager() {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
                throw CertificateException("client authentication is not accepted")
            }

            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) {
                throw CertificateException("client authentication is not accepted")
            }

            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) {
                throw CertificateException("client authentication is not accepted")
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                verifyChain(chain)
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) {
                if (socket != null) {
                    val addr = socket.remoteSocketAddress as? InetSocketAddress
                        ?: throw CertificateException("pinned socket has no inet peer")
                    if (addr.port != expectedPort ||
                        ipLiteralBytes(addr.address.hostAddress.orEmpty())?.contentEquals(expectedBytes) != true
                    ) {
                        throw CertificateException("pinned connection peer does not match bound IP and port")
                    }
                }
                verifyChain(chain)
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) {
                if (engine != null) {
                    if (engine.peerPort > 0 && engine.peerPort != expectedPort) throw CertificateException("pinned port mismatch")
                    val engineHost = engine.peerHost?.removePrefix("[")?.removeSuffix("]")
                    if (!engineHost.equals(expectedIp, ignoreCase = true)) throw CertificateException("pinned host mismatch")
                }
                verifyChain(chain)
            }

            private fun verifyChain(chain: Array<X509Certificate>?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("empty server certificate chain")
                verifyPinnedLeaf(leaf, expectedIp, pin)
            }
        }

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<X509TrustManager>(trustManager), SecureRandom())

        val hostnameVerifier = HostnameVerifier { hostname, session ->
            val cleanHost = hostname.removePrefix("[")?.removeSuffix("]") ?: return@HostnameVerifier false
            if (!cleanHost.equals(expectedIp, ignoreCase = true)) return@HostnameVerifier false
            try {
                val leaf = session.peerCertificates.firstOrNull() as? X509Certificate ?: return@HostnameVerifier false
                verifyPinnedLeaf(leaf, expectedIp, pin)
                true
            } catch (_: Exception) {
                false
            }
        }
        return Triple(sslContext, trustManager, hostnameVerifier)
    }

    internal fun restrictedClient(
        sslContext: SSLContext,
        trustManager: X509TrustManager,
        hostnameVerifier: HostnameVerifier,
        base: OkHttpClient,
    ): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout((base.connectTimeoutMillis.takeIf { it > 0 } ?: 8_000).toLong(), TimeUnit.MILLISECONDS)
            .readTimeout((if (base.readTimeoutMillis > 0) base.readTimeoutMillis else 0).toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout((if (base.writeTimeoutMillis > 0) base.writeTimeoutMillis else 15_000).toLong(), TimeUnit.MILLISECONDS)
            .pingInterval((base.pingIntervalMillis.takeIf { it > 0 } ?: 20_000).toLong(), TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(hostnameVerifier)
            .build()
    }

    /** System-trust client for standalone sockets: redirects forbidden, system hostname/IP SAN verification intact. */
    fun noRedirectClient(base: OkHttpClient): OkHttpClient =
        base.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

    fun isTlsFailure(t: Throwable?): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is SSLHandshakeException || cur is SSLPeerUnverifiedException || cur is CertificateException) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    fun classifyTlsFailure(hasPin: Boolean): StandaloneFailureInfo =
        StandaloneFailureInfo(if (hasPin) StandaloneErrorCode.TLS_PIN_MISMATCH else StandaloneErrorCode.TLS_UNTRUSTED)

    private const val SERVER_AUTH_EKU = "1.3.6.1.5.5.7.3.1"
    private val P256_FIELD_PRIME: BigInteger =
        BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16)
    private val P256_GROUP_ORDER: BigInteger =
        BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)
}