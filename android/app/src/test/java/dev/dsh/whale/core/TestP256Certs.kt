package dev.dsh.whale.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** Pure-JDK X.509 DER builder so standalone pin/TLS tests run offline without extra dependencies. */
internal object TestP256Certs {

    fun newEcKeyPair(curve: String = "secp256r1"): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()

    fun sha256Base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun pinOf(cert: X509Certificate): String = sha256Base64Url(cert.publicKey.encoded)

    private fun concat(parts: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return out.toByteArray()
    }

    private fun lenBytes(len: Int): ByteArray = when {
        len < 0x80 -> byteArrayOf(len.toByte())
        len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
        else -> byteArrayOf(0x82.toByte(), (len ushr 8).toByte(), (len and 0xff).toByte())
    }

    private fun tlv(tag: Int, body: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + lenBytes(body.size) + body

    private fun seqOf(parts: List<ByteArray>): ByteArray = tlv(0x30, concat(parts))

    private fun setOfDer(parts: List<ByteArray>): ByteArray = tlv(0x31, concat(parts))

    private fun intDer(value: Long): ByteArray = tlv(0x02, java.math.BigInteger.valueOf(value).toByteArray())

    private fun base128(valueIn: Long): ByteArray {
        var value = valueIn
        val stack = ArrayList<Byte>()
        stack.add((value and 0x7f).toByte())
        value = value ushr 7
        while (value > 0) {
            stack.add(((value and 0x7f).toInt() or 0x80).toByte())
            value = value ushr 7
        }
        return stack.asReversed().map { it }.toByteArray()
    }

    private fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        val body = ByteArrayOutputStream()
        body.write(base128(arcs[0] * 40L + arcs[1]))
        for (arc in arcs.drop(2)) body.write(base128(arc))
        return tlv(0x06, body.toByteArray())
    }

    private fun boolDer(v: Boolean): ByteArray = tlv(0x01, byteArrayOf(if (v) 0xff.toByte() else 0x00))
    private fun octet(body: ByteArray): ByteArray = tlv(0x04, body)
    private fun bitStr(body: ByteArray, unusedBits: Int = 0): ByteArray =
        tlv(0x03, byteArrayOf(unusedBits.toByte()) + body)
    private fun utf8(s: String): ByteArray = tlv(0x0c, s.toByteArray(Charsets.UTF_8))

    private fun timeDer(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return tlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun nameDer(cn: String): ByteArray =
        seqOf(listOf(setOfDer(listOf(seqOf(listOf(oid("2.5.4.3"), utf8(cn)))))))

    private val ecdsaAlg: ByteArray get() = seqOf(listOf(oid("1.2.840.10045.4.3.2")))

    private fun ext(oidStr: String, innerDer: ByteArray, critical: Boolean = false): ByteArray =
        seqOf(listOfNotNull(oid(oidStr), if (critical) boolDer(true) else null, octet(innerDer)))

    private fun ipBytes(ip: String): ByteArray =
        StandaloneTls.ipLiteralBytes(ip) ?: throw IllegalArgumentException("bad ip $ip")

    data class CertSpec(
        val sanIp: String? = "127.0.0.1",
        val sanDns: String? = null,
        val subjectCn: String = "whale-standalone-test",
        val issuerCn: String = subjectCn,
        val notBefore: Date = Date(System.currentTimeMillis() - 60_000L),
        val notAfter: Date = Date(System.currentTimeMillis() + 86_400_000L),
        val includeEku: Boolean = true,
        val ekuOids: List<String> = listOf("1.3.6.1.5.5.7.3.1"),
        val keyUsageBit0DigitalSignature: Boolean = true,
        val signingKeyPair: KeyPair? = null, // defaults to keyPair (self-signature); supply other key to forge.
    )

    fun buildCert(keyPair: KeyPair, spec: CertSpec = CertSpec()): X509Certificate {
        val extensions = ArrayList<ByteArray>()
        val sans = listOfNotNull(
            spec.sanIp?.let { tlv(0x87, ipBytes(it)) },
            spec.sanDns?.let { tlv(0x82, it.toByteArray(Charsets.US_ASCII)) },
        )
        if (sans.isNotEmpty()) extensions.add(ext("2.5.29.17", seqOf(sans)))
        extensions.add(
            ext("2.5.29.15", bitStr(byteArrayOf(if (spec.keyUsageBit0DigitalSignature) 0x80.toByte() else 0x00), 7), critical = true),
        )
        if (spec.includeEku && spec.ekuOids.isNotEmpty()) {
            extensions.add(ext("2.5.29.37", seqOf(spec.ekuOids.map(::oid))))
        }
        extensions.add(ext("2.5.29.19", seqOf(emptyList())))

        val tbs = seqOf(
            listOf(
                tlv(0xa0, intDer(2)),
                intDer(0x102030405060L),
                ecdsaAlg,
                nameDer(spec.issuerCn),
                seqOf(listOf(timeDer(spec.notBefore), timeDer(spec.notAfter))),
                nameDer(spec.subjectCn),
                keyPair.public.encoded,
                tlv(0xa3, seqOf(extensions)),
            ),
        )
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign((spec.signingKeyPair ?: keyPair).private)
        signer.update(tbs)
        val sig = signer.sign()
        val certDer = seqOf(listOf(tbs, ecdsaAlg, bitStr(sig)))
        return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    fun serverSslContext(keyPair: KeyPair, cert: X509Certificate): SSLContext {
        val password = "whale-test-pass".toCharArray()
        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null, null)
        ks.setKeyEntry("server", keyPair.private, password, arrayOf(cert))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, password)
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, SecureRandom()) }
    }


}