package dev.dsh.whale.core

import java.security.cert.CertificateException
import java.util.Date
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class StandaloneTlsTest {

    private fun assertRejected(cert: java.security.cert.X509Certificate, expectedIp: String = "127.0.0.1", expectedPin: String) {
        try {
            StandaloneTls.verifyPinnedLeaf(cert, expectedIp, expectedPin)
            fail("expected CertificateException but verification passed")
        } catch (_: CertificateException) {
            // Expected.
        }
    }

    @Test fun validPinnedLeafPassesAndRenewalKeepsPin() {
        val kp = TestP256Certs.newEcKeyPair()
        val now = System.currentTimeMillis()
        val c1 = TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(notBefore = Date(now - 10_000), notAfter = Date(now + 60_000)))
        val c2 = TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(notBefore = Date(now - 5_000), notAfter = Date(now + 120_000), subjectCn = "rotated-subject-cn"))
        val pin = TestP256Certs.pinOf(c1)
        assertEquals("SPKI pin must survive cert renewal with same key", pin, TestP256Certs.pinOf(c2))
        StandaloneTls.verifyPinnedLeaf(c1, "127.0.0.1", pin, Date(now))
        StandaloneTls.verifyPinnedLeaf(c2, "127.0.0.1", pin, Date(now))
        assertTrue(StandaloneTls.hasIpSan(c1, "127.0.0.1"))
        assertFalse(StandaloneTls.hasIpSan(c1, "127.0.0.2"))
        // Go standalone pinned cert shape: CN="Whale standalone relay", non-empty subject/issuer, P-256, IP SAN, serverAuth.
        val goLike = TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(subjectCn = "Whale standalone relay"))
        StandaloneTls.verifyPinnedLeaf(goLike, "127.0.0.1", TestP256Certs.pinOf(goLike))
    }

    @Test fun rejectsWrongPinExpiredFutureSanlessNonSelfSignedBadEkuBadKeyUsageAndWrongCurve() {
        val kp = TestP256Certs.newEcKeyPair()
        val otherKp = TestP256Certs.newEcKeyPair()
        val now = System.currentTimeMillis()
        val good = TestP256Certs.buildCert(kp, TestP256Certs.CertSpec())
        val pin = TestP256Certs.pinOf(good)
        val otherPin = TestP256Certs.pinOf(TestP256Certs.buildCert(otherKp, TestP256Certs.CertSpec()))

        // Wrong pin.
        assertRejected(good, expectedPin = otherPin)
        // Expired.
        assertRejected(TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(notBefore = Date(now - 120_000), notAfter = Date(now - 60_000))), expectedPin = pin)
        // Not yet valid.
        assertRejected(TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(notBefore = Date(now + 60_000), notAfter = Date(now + 120_000))), expectedPin = pin)
        // SAN mismatch and missing SAN.
        assertRejected(TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(sanIp = "127.0.0.2")), expectedPin = pin)
        assertRejected(TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(sanIp = null, sanDns = "relay.example.com")), expectedPin = pin)
        assertRejected(good, expectedIp = "127.0.0.9", expectedPin = pin)
        // Issuer != subject.
        assertRejected(TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(issuerCn = "ca.example" )), expectedPin = pin)
        // Bad self-signature (issuer == subject, signed by another key -> SPKI of cert stays kp's, pin matches, signature fails).
        assertRejected(TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(signingKeyPair = otherKp)), expectedPin = pin)
        // Missing EKU and wrong EKU (clientAuth only).
        assertRejected(TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(includeEku = false)), expectedPin = pin)
        assertRejected(TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(ekuOids = listOf("1.3.6.1.5.5.7.3.2"))), expectedPin = pin)
        // DigitalSignature bit off.
        assertRejected(TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(keyUsageBit0DigitalSignature = false)), expectedPin = pin)
        // P-384 curve rejected even with matching pin.
        val kp384 = TestP256Certs.newEcKeyPair("secp384r1")
        val cert384 = TestP256Certs.buildCert(kp384, TestP256Certs.CertSpec())
        assertRejected(cert384, expectedPin = TestP256Certs.pinOf(cert384))
        // RSA curve type rejected: EC key only check is structural.
    }

    @Test fun loopbackTlsHandshakeAcceptsExactPinAndRejectsWrongPinOrHostAndNeverRedirects() {
        val kp = TestP256Certs.newEcKeyPair()
        val cert = TestP256Certs.buildCert(kp, TestP256Certs.CertSpec(sanIp = "127.0.0.1"))
        val pin = TestP256Certs.pinOf(cert)
        val server = okhttp3.mockwebserver.MockWebServer()
        server.useHttps(TestP256Certs.serverSslContext(kp, cert).socketFactory, false)
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        repeat(6) { server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(200).setBody("hello-pinned")) }
        val base = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
        try {
            val bundle = StandaloneTls.pinnedTrustBundle("127.0.0.1", server.port, pin)
            val goodClient = StandaloneTls.restrictedClient(bundle.first, bundle.second, bundle.third, base)
            assertFalse(goodClient.followRedirects)
            assertFalse(goodClient.followSslRedirects)
            assertFalse(goodClient.retryOnConnectionFailure)

            val url = "https://127.0.0.1:${server.port}/ios/v1"
            val resp = goodClient.newCall(Request.Builder().url(url).build()).execute()
            resp.use {
                assertEquals(200, it.code)
                assertEquals("hello-pinned", it.body!!.string())
            }

            val wrongBundle = StandaloneTls.pinnedTrustBundle("127.0.0.1", server.port, TestP256Certs.pinOf(TestP256Certs.buildCert(TestP256Certs.newEcKeyPair())))
            val wrongClient = StandaloneTls.restrictedClient(wrongBundle.first, wrongBundle.second, wrongBundle.third, base)
            try {
                wrongClient.newCall(Request.Builder().url(url).build()).execute().close()
                fail("expected TLS failure with wrong pin")
            } catch (_: Exception) {
            }

            try {
                goodClient.newCall(Request.Builder().url("https://127.0.0.2:${server.port}/ios/v1").build()).execute().close()
                fail("expected TLS failure for different IP hostname")
            } catch (_: Exception) {
            }

            val noRedirect = StandaloneTls.noRedirectClient(base)
            assertFalse(noRedirect.followRedirects)
            assertFalse(noRedirect.followSslRedirects)

            try {
                StandaloneTls.pinnedHttpClient("wss://relay.example.com:8848", pin, base)
                fail("domain origin must not accept pin")
            } catch (_: Exception) { }
            try {
                StandaloneTls.pinnedHttpClient("wss://127.0.0.1:8848", pin, base)
                fail("loopback publicOrigin must be rejected by standalone rules")
            } catch (_: Exception) { }
        } finally {
            runCatching { server.shutdown() }
            base.dispatcher.executorService.shutdown()
            base.connectionPool.evictAll()
        }
    }
}