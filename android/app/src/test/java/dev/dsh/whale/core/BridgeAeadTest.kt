package dev.dsh.whale.core

import java.security.KeyPair
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal object AeadVectors {
    const val JSON: String = """{
  "protocolLabel": "dsh-remote-bridge/aead/v1",
  "version": 1,
  "scenarios": [
    {
      "name": "bootstrap-token-handshake",
      "secret": "Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc",
      "rid": "6u_2814SZXPO1F61ja_Cdg",
      "initiatorPrivateKeyHex": "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff",
      "responderPrivateKeyHex": "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100",
      "initiatorPublicKeyB64": "BHmJU-foE0_fPBOfY9P7zMJSootspQWeYYN0qBIxJA8_yDJnrscl4YtmF2w2hdElcgGmcDOBlYWiKiljUBWa5ws",
      "responderPublicKeyB64": "BC9j-YwLFMYcUBpMRMwyAIa2JVZqGEDRD5GfzIOspXG9ubZ1FQ47bH_2MN-6aZniuwV69xedFHNsiD5M-vQST8M",
      "initiatorNonceHex": "000102030405060708090a0b0c0d0e0f",
      "responderNonceHex": "101112131415161718191a1b1c1d1e1f",
      "sharedSecretHex": "e81b44964e98dad2482b8c9d3fc760e20ae73e4982d8cc7c7362b8c845e2d3ef",
      "transcriptHex": "4e2a569cb697d13c266ffdddf3dc9d2f0ad743cd10cdcf0ad5fd00f7e9ea4b4d",
      "saltHex": "5a800e9eed166b0365f803ab9d89bb4fbf2a9af5580425bc7e200a0489085583",
      "c2sKeyHex": "058ef6ecb101c0d87ea45dd03ac8853460c61b058415eccc4fc688c206059a4a",
      "s2cKeyHex": "cdfb964eecaa51df1471237551dc91454885d0cf5bdd80859ab49d6c4b589e94",
      "confirmInitiatorB64": "0lKD6eqrcY_EQqFGejIJWrMNXkV3kJtAUxASvMcp_qI",
      "confirmResponderB64": "VmYjyedxI5FzSBqiibJc8aUVUphU6ok4MaOmcUHTiFw",
      "frames": {
        "hi": "{\"t\":\"aead.hi\",\"v\":1,\"rid\":\"6u_2814SZXPO1F61ja_Cdg\",\"epk\":\"BHmJU-foE0_fPBOfY9P7zMJSootspQWeYYN0qBIxJA8_yDJnrscl4YtmF2w2hdElcgGmcDOBlYWiKiljUBWa5ws\",\"n\":\"AAECAwQFBgcICQoLDA0ODw\"}",
        "accept": "{\"t\":\"aead.accept\",\"v\":1,\"epk\":\"BC9j-YwLFMYcUBpMRMwyAIa2JVZqGEDRD5GfzIOspXG9ubZ1FQ47bH_2MN-6aZniuwV69xedFHNsiD5M-vQST8M\",\"n\":\"EBESExQVFhcYGRobHB0eHw\",\"cr\":\"VmYjyedxI5FzSBqiibJc8aUVUphU6ok4MaOmcUHTiFw\"}",
        "confirm": "{\"t\":\"aead.confirm\",\"ci\":\"0lKD6eqrcY_EQqFGejIJWrMNXkV3kJtAUxASvMcp_qI\"}"
      },
      "c2sSealed": [
        {
          "plaintext": "{\"t\":\"req\",\"id\":1,\"m\":\"hello\",\"p\":{\"proto\":1,\"minor\":1,\"client\":\"vector-test\",\"cap\":[]}}",
          "d": "AQAAAAAAAAAAk2vXgAiGN866gECQxzQdklBQ5Zwgg56n_TlHDmhPgVxmPhiAKTyRnQgRLiElyzCV8qlpBnzWwNiG6glKPP2d__MG9PbKkH8Fdg9MET8NBO8TSA_rewicZKRsWuhzDl5ZQFqOUpUYslc",
          "hex": "010000000000000000936bd780088637ceba804090c7341d925050e59c20839ea7fd39470e684f815c663e1880293c919d08112e2125cb3095f2a969067cd6c0d886ea094a3cfd9dfff306f4f6ca907f05760f4c113f0d04ef13480feb7b089c64a46c5ae8730e5e59405a8e529518b257"
        },
        {
          "plaintext": "{\"t\":\"req\",\"id\":2,\"m\":\"pair.begin\",\"p\":{\"token\":\"placeholder\"}}",
          "d": "AQAAAAAAAAABan0HLWIc5polUWZg4bDlz8PmlPAJTT2x76Ss16jiCy6OmzdWZDkEswZb9uesMzJ-cuXX9oToliir1wDASuXpJrrdCSlqXMdt2a5M0-_5Iw",
          "hex": "0100000000000000016a7d072d621ce69a25516660e1b0e5cfc3e694f0094d3db1efa4acd7a8e20b2e8e9b3756643904b3065bf6e7ac33327e72e5d7f684e89628abd700c04ae5e926badd09296a5cc76dd9ae4cd3eff923"
        }
      ],
      "s2cSealed": [
        {
          "plaintext": "{\"t\":\"res\",\"id\":1,\"ok\":true,\"r\":{\"proto\":1,\"minor\":22,\"server\":\"dsh-remote-bridge\",\"auth\":\"unpaired\"}}",
          "d": "AQAAAAAAAAAAELhyuvFo6KS00EFLOT4_bcIWjGKCVMhu-bCC4bUQ25xHtkiSiF6tCap_ZRezFMWS9cVA5Y0whzjqCl-BGwbiSMR_dBQ0RrhTs9knN3vc0c9U9qS0OYau38UlpFTsSq1FnsgvJTkuw0pKoeVlI5KRXWV1cNrVJw",
          "hex": "01000000000000000010b872baf168e8a4b4d0414b393e3f6dc2168c628254c86ef9b082e1b510db9c47b64892885ead09aa7f6517b314c592f5c540e58d308738ea0a5f811b06e248c47f74143446b853b3d927377bdcd1cf54f6a4b43986aedfc525a454ec4aad459ec82f25392ec34a4aa1e5652392915d657570dad527"
        },
        {
          "plaintext": "{\"t\":\"res\",\"id\":2,\"ok\":true,\"r\":{\"nonce\":\"AAAAAAAAAAAAAAAAAAAAAA\"}}",
          "d": "AQAAAAAAAAABp9eMylBK1jopz3zl90mOv-nW5Ye3fkLAZfIQNZgVixW_u5gXqicRTmflPc44roDiU56Ljm715aBfeSKX5HvWcuwCQopTbbS-bGFf6H5Htn3BfPE",
          "hex": "010000000000000001a7d78cca504ad63a29cf7ce5f7498ebfe9d6e587b77e42c065f2103598158b15bfbb9817aa27114e67e53dce38ae80e2539e8b8e6ef5e5a05f792297e47bd672ec02428a536db4be6c615fe87e47b67dc17cf1"
        }
      ],
      "negative": {
        "firstD": "AQAAAAAAAAAAk2vXgAiGN866gECQxzQdklBQ5Zwgg56n_TlHDmhPgVxmPhiAKTyRnQgRLiElyzCV8qlpBnzWwNiG6glKPP2d__MG9PbKkH8Fdg9MET8NBO8TSA_rewicZKRsWuhzDl5ZQFqOUpUYslc",
        "replayD": "AQAAAAAAAAAAk2vXgAiGN866gECQxzQdklBQ5Zwgg56n_TlHDmhPgVxmPhiAKTyRnQgRLiElyzCV8qlpBnzWwNiG6glKPP2d__MG9PbKkH8Fdg9MET8NBO8TSA_rewicZKRsWuhzDl5ZQFqOUpUYslc",
        "tamperedD": "AQAAAAAAAAAAk2vXgAiGN866gECQxzQdklBQ5Zwgg56n_TlHDmhPgVxmPhiAKTyRnQgRLiElyzCV8qlpBnzWwNiG6glKPP2d__MG9PbKkH8Fdg9MET8NBO8TSA_rewicZKRsWuhzDl5ZQFqOUpUYslY",
        "wrongKeyD": "AQAAAAAAAAAAGvrQkMGweY2QJaNGrR9plIzDi5RR5okzc3nsp23FOBbP8zJ284AEiquYwk60hSXDKO_abbPNGMqqQu55aF_bQPH4VQHZWtpEPpmG_cGQzHYZKKyCeKbw8QZDxzsvxOD4PCXvRyjNvxA",
        "badVersionD": "AgAAAAAAAAAAk2vXgAiGN866gECQxzQdklBQ5Zwgg56n_TlHDmhPgVxmPhiAKTyRnQgRLiElyzCV8qlpBnzWwNiG6glKPP2d__MG9PbKkH8Fdg9MET8NBO8TSA_rewicZKRsWuhzDl5ZQFqOUpUYslc",
        "note": "replayD: feed after firstD on same receiver -> ignore (replay), keep socket alive and continue accepting next counter. tamperedD/wrongKeyD/badVersionD: feed to a fresh receiver -> unrecoverable integrity/version failure, close/throw."
      },
      "sanity": {
        "firstAccepted": true,
        "replayIgnored": true,
        "tamperRejected": true
      }
    },
    {
      "name": "device-token-hash-reconnect",
      "secret": "82a839a3520223db5e7052a2f781aa17d711ae6db8a0d820ad0705a7b1a1c660",
      "rid": "KOXNsPkmPj1Qw40Bj0aORw",
      "initiatorPrivateKeyHex": "11223344556677889900aabbccddeeff11223344556677889900aabbccddee",
      "responderPrivateKeyHex": "3344556677889900aabbccddeeff0011223344556677889900aabbccddeeff",
      "initiatorPublicKeyB64": "BCMDVm-4aLDh5aes5KmEQlpy-LkwCOyj36AzcxD0trLVOuCsj6d4pW7l71KU7UQ1LTWCn1k8-fzG8V6oqLyBdDI",
      "responderPublicKeyB64": "BMlgPlA3alIi5spNGAejRUQuPRokBz9dB6DdqAyAA5EkHxAZ-oK7DfQRA5UEFVrOpbk-5Zkrei0RBU067TvVurs",
      "initiatorNonceHex": "f0e0d0c0b0a090807060504030201000",
      "responderNonceHex": "ffeeddccbbaa99887766554433221100",
      "sharedSecretHex": "928d18305ba8a2834084d3709764d77af23f2e539be611056321cf71ac9646e6",
      "transcriptHex": "e61f730bd520a46125f62f319593fd7ff43a7745d4cf128dcac64e0822c7fe49",
      "saltHex": "eb932d7e6a40d2a46d29ce930e553e3065368f43e7e57ba75fe536cf2d2c3e70",
      "c2sKeyHex": "ede466f6acc7da20d2ccf4774c6424b57b8c1532d2b71678289f38ede2a89225",
      "s2cKeyHex": "5e8d6f6636629a3421baef1685a68f0aef56a72e0e778c64180077edc8da0698",
      "confirmInitiatorB64": "cKIF0iUjGayEKOgjjMQ7a9hmhxwxibZKBKXG_twstlk",
      "confirmResponderB64": "5-Q9Jj208ndRm0VmaihMX5C_w2h8xevxCeXC48L2y6s",
      "frames": {
        "hi": "{\"t\":\"aead.hi\",\"v\":1,\"rid\":\"KOXNsPkmPj1Qw40Bj0aORw\",\"epk\":\"BCMDVm-4aLDh5aes5KmEQlpy-LkwCOyj36AzcxD0trLVOuCsj6d4pW7l71KU7UQ1LTWCn1k8-fzG8V6oqLyBdDI\",\"n\":\"8ODQwLCgkIBwYFBAMCAQAA\"}",
        "accept": "{\"t\":\"aead.accept\",\"v\":1,\"epk\":\"BMlgPlA3alIi5spNGAejRUQuPRokBz9dB6DdqAyAA5EkHxAZ-oK7DfQRA5UEFVrOpbk-5Zkrei0RBU067TvVurs\",\"n\":\"_-7dzLuqmYh3ZlVEMyIRAA\",\"cr\":\"5-Q9Jj208ndRm0VmaihMX5C_w2h8xevxCeXC48L2y6s\"}",
        "confirm": "{\"t\":\"aead.confirm\",\"ci\":\"cKIF0iUjGayEKOgjjMQ7a9hmhxwxibZKBKXG_twstlk\"}"
      },
      "c2sSealed": [
        {
          "plaintext": "{\"t\":\"req\",\"id\":1,\"m\":\"hello\",\"p\":{\"proto\":1,\"minor\":1,\"client\":\"android/0.1\",\"cap\":[]}}",
          "d": "AQAAAAAAAAAA3qgcLgaRxUIn1tdJZcawcPadN66gPwvd2P0XM98aum7UWUsRNVeHZ3-4yCP8KjQX9NLJSBhii9AjkfJewtEqWt5dNAi6mzBmvkOydA-puIjzx9SjOBmJ-9-tFwRjTQgJJb49yKbgtow",
          "hex": "010000000000000000dea81c2e0691c54227d6d74965c6b070f69d37aea03f0bddd8fd1733df1aba6ed4594b11355787677fb8c823fc2a3417f4d2c94818628bd02391f25ec2d12a5ade5d3408ba9b3066be43b2740fa9b888f3c7d4a3381989fbdfad1704634d080925be3dc8a6e0b68c"
        }
      ],
      "s2cSealed": [
        {
          "plaintext": "{\"t\":\"res\",\"id\":1,\"ok\":true,\"r\":{\"proto\":1,\"minor\":22,\"auth\":\"paired\"}}",
          "d": "AQAAAAAAAAAAl0AGqME6wLJW3QwC2YDhUpzUrRdzSsus6oIP8FkrBdWnjZReshwq2Cw3-5u8yf1i6N6K5SrrmMydNT1_PY7zvbXlFsAAIap9aGMU_xLqtt1uoni8Gm3S",
          "hex": "010000000000000000974006a8c13ac0b256dd0c02d980e1529cd4ad17734acbacea820ff0592b05d5a78d945eb21c2ad82c37fb9bbcc9fd62e8de8ae52aeb98cc9d353d7f3d8ef3bdb5e516c00021aa7d686314ff12eab6dd6ea278bc1a6dd2"
        }
      ],
      "negative": {
        "firstD": "AQAAAAAAAAAA3qgcLgaRxUIn1tdJZcawcPadN66gPwvd2P0XM98aum7UWUsRNVeHZ3-4yCP8KjQX9NLJSBhii9AjkfJewtEqWt5dNAi6mzBmvkOydA-puIjzx9SjOBmJ-9-tFwRjTQgJJb49yKbgtow",
        "replayD": "AQAAAAAAAAAA3qgcLgaRxUIn1tdJZcawcPadN66gPwvd2P0XM98aum7UWUsRNVeHZ3-4yCP8KjQX9NLJSBhii9AjkfJewtEqWt5dNAi6mzBmvkOydA-puIjzx9SjOBmJ-9-tFwRjTQgJJb49yKbgtow",
        "tamperedD": "AQAAAAAAAAAA3qgcLgaRxUIn1tdJZcawcPadN66gPwvd2P0XM98aum7UWUsRNVeHZ3-4yCP8KjQX9NLJSBhii9AjkfJewtEqWt5dNAi6mzBmvkOydA-puIjzx9SjOBmJ-9-tFwRjTQgJJb49yKbgto0",
        "wrongKeyD": "AQAAAAAAAAAAGvrQkMGweY2QJaNGrR9plIzDi5RR5okzc3nsp23FOBbP8zJ284AEiquYwk60hSXDKO_abbPNGMqqQu55aF_bQPHvXgbfWsENZczbuMGQzHYZKKyCeKbw8QAt--WgdrYg6NFOgNiQYJo",
        "badVersionD": "AgAAAAAAAAAA3qgcLgaRxUIn1tdJZcawcPadN66gPwvd2P0XM98aum7UWUsRNVeHZ3-4yCP8KjQX9NLJSBhii9AjkfJewtEqWt5dNAi6mzBmvkOydA-puIjzx9SjOBmJ-9-tFwRjTQgJJb49yKbgtow",
        "note": "replayD: feed after firstD on same receiver -> ignore (replay), keep socket alive and continue accepting next counter. tamperedD/wrongKeyD/badVersionD: feed to a fresh receiver -> unrecoverable integrity/version failure, close/throw."
      },
      "sanity": {
        "firstAccepted": true,
        "replayIgnored": true,
        "tamperRejected": true
      }
    }
  ]
}"""
}

class BridgeAeadTest {
    private fun hexBytes(hex: String): ByteArray {
        val clean = if (hex.length % 2 == 1) "0$hex" else hex
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }

    private fun scenarios(): List<JsonObject> {
        val root = WireJson.parseToJsonElement(AeadVectors.JSON) as JsonObject
        return (root.array("scenarios") ?: throw AssertionError("missing scenarios")).map { it as JsonObject }
    }

    private fun fixedKeyPair(s: JsonObject): KeyPair {
        val privHex = s.string("initiatorPrivateKeyHex")!!.padStart(64, '0')
        val priv = AeadCrypto.privateKeyFromBytes(hexBytes(privHex))
        val pub = AeadCrypto.decodeUncompressedPoint(AeadCrypto.base64UrlDecode(s.string("initiatorPublicKeyB64")!!)!!)
        return KeyPair(pub, priv)
    }

    @Test fun goldenVectorsMatchCryptoPrimitives() {
        val all = scenarios()
        assertEquals(2, all.size)
        for (s in all) {
            val secret = s.string("secret")!!
            assertEquals(s.string("rid"), AeadCrypto.aeadRoutingId(secret))

            val privHex = s.string("initiatorPrivateKeyHex")!!.padStart(64, '0')
            val privI = AeadCrypto.privateKeyFromBytes(hexBytes(privHex))
            val pubI = AeadCrypto.base64UrlDecode(s.string("initiatorPublicKeyB64")!!)!!
            val pubR = AeadCrypto.base64UrlDecode(s.string("responderPublicKeyB64")!!)!!
            assertTrue(AeadCrypto.isUncompressedPoint(pubI))
            assertTrue(AeadCrypto.isUncompressedPoint(pubR))
            assertArrayEquals(pubI, AeadCrypto.publicKeyBytes(AeadCrypto.decodeUncompressedPoint(pubI)))
            assertArrayEquals(pubR, AeadCrypto.publicKeyBytes(AeadCrypto.decodeUncompressedPoint(pubR)))

            val shared = AeadCrypto.sharedSecret(privI, pubR)
            assertEquals(s.string("sharedSecretHex"), AeadCrypto.toHex(shared))
            val privR = AeadCrypto.privateKeyFromBytes(hexBytes(s.string("responderPrivateKeyHex")!!.padStart(64, '0')))
            assertEquals("ECDH symmetry confirms public keys match fixed private scalars", s.string("sharedSecretHex"), AeadCrypto.toHex(AeadCrypto.sharedSecret(privR, pubI)))

            val nonceI = hexBytes(s.string("initiatorNonceHex")!!)
            val nonceR = hexBytes(s.string("responderNonceHex")!!)
            assertEquals(nonceI.size, 16)
            assertEquals(nonceR.size, 16)
            assertEquals(s.string("transcriptHex"), AeadCrypto.toHex(AeadCrypto.transcriptHash(pubI, pubR, nonceI, nonceR)))

            val keys = AeadCrypto.deriveAeadKeys(shared, secret, pubI, pubR, nonceI, nonceR)
            assertEquals(s.string("saltHex"), AeadCrypto.toHex(keys.salt))
            assertEquals(s.string("transcriptHex"), AeadCrypto.toHex(keys.transcript))
            assertEquals(s.string("c2sKeyHex"), AeadCrypto.toHex(keys.c2sKey))
            assertEquals(s.string("s2cKeyHex"), AeadCrypto.toHex(keys.s2cKey))
            assertEquals(s.string("confirmInitiatorB64"), AeadCrypto.base64UrlEncode(keys.confirmInitiator))
            assertEquals(s.string("confirmResponderB64"), AeadCrypto.base64UrlEncode(keys.confirmResponder))

            val sender = AeadSender(keys.c2sKey, AeadCrypto.DIRECTION_C2S, keys.transcript)
            for (frameEl in s.array("c2sSealed")!!) {
                val frame = frameEl as JsonObject
                val sealed = sender.sealText(frame.string("plaintext")!!)
                assertEquals(frame.string("hex"), AeadCrypto.toHex(sealed))
                assertEquals(frame.string("d"), AeadCrypto.base64UrlEncode(sealed))
            }
        }
    }

    @Test fun initiatorSessionMatchesFullHandshakeAndSealedFrames() {
        for (s in scenarios()) {
            val sent = ArrayList<String>()
            val inner = ArrayList<String>()
            val fatal = ArrayList<BridgeAeadException>()
            var readyCalls = 0
            val session = BridgeAeadSession(
                secret = s.string("secret")!!,
                sendText = { wire -> sent.add(wire); true },
                onInnerText = { text -> inner.add(text) },
                onReady = { readyCalls += 1 },
                onFatal = { err -> fatal.add(err) },
                keyPair = fixedKeyPair(s),
                initiatorNonce = hexBytes(s.string("initiatorNonceHex")!!),
            )
            assertFalse(session.ready)
            session.start()
            val frames = s.obj("frames")!!
            assertEquals(1, sent.size)
            assertEquals(frames.string("hi"), sent[0])
            val hiObj = WireJson.parseToJsonElement(sent[0]) as JsonObject
            assertEquals("aead.hi", hiObj.string("t"))
            assertEquals(s.string("rid"), hiObj.string("rid"))
            assertEquals(s.string("initiatorPublicKeyB64"), hiObj.string("epk"))
            assertEquals(AeadCrypto.base64UrlEncode(hexBytes(s.string("initiatorNonceHex")!!)), hiObj.string("n"))

            session.handleWireText(frames.string("accept")!!)
            assertTrue("session must be ready after valid aead.accept", session.ready)
            assertEquals(1, readyCalls)
            assertEquals(2, sent.size)
            assertEquals(frames.string("confirm"), sent[1])
            val confirmObj = WireJson.parseToJsonElement(sent[1]) as JsonObject
            assertEquals("aead.confirm", confirmObj.string("t"))
            assertEquals(s.string("confirmInitiatorB64"), confirmObj.string("ci"))

            val c2sList = s.array("c2sSealed")!!
            for (frameEl in c2sList) {
                val frame = frameEl as JsonObject
                assertTrue(session.sendInner(frame.string("plaintext")!!))
                val bytes = frame.string("plaintext")!!.toByteArray().size.toLong()
                assertEquals(AeadCrypto.wireBytes(bytes, bonded = false), sent.last().length.toLong())
            }
            assertEquals(2 + c2sList.size, sent.size)
            c2sList.forEachIndexed { index, el ->
                val expectedD = (el as JsonObject).string("d")
                val wireObj = WireJson.parseToJsonElement(sent[2 + index]) as JsonObject
                assertEquals("aead", wireObj.string("t"))
                assertEquals(expectedD, wireObj.string("d"))
            }

            val expectedInner = ArrayList<String>()
            for (s2cEl in s.array("s2cSealed")!!) {
                val s2c = s2cEl as JsonObject
                val d = s2c.string("d")!!
                session.handleWireText("{\"t\":\"aead\",\"d\":\"" + d + "\"}")
                expectedInner.add(s2c.string("plaintext")!!)
            }
            assertEquals(expectedInner, inner)
            assertTrue(fatal.isEmpty())
            assertFalse(session.failed)
            assertEquals(0, session.rejectedFrames)
        }
    }

    @Test fun replayFramesAreIgnoredWithoutStallingOrDisconnecting() {
        val s = scenarios().first()
        val pubI = AeadCrypto.base64UrlDecode(s.string("initiatorPublicKeyB64")!!)!!
        val pubR = AeadCrypto.base64UrlDecode(s.string("responderPublicKeyB64")!!)!!
        val shared = AeadCrypto.sharedSecret(
            AeadCrypto.privateKeyFromBytes(hexBytes(s.string("initiatorPrivateKeyHex")!!.padStart(64, '0'))),
            pubR,
        )
        val keys = AeadCrypto.deriveAeadKeys(shared, s.string("secret")!!, pubI, pubR, hexBytes(s.string("initiatorNonceHex")!!), hexBytes(s.string("responderNonceHex")!!))
        val c2s = s.array("c2sSealed")!!.map { it as JsonObject }
        val c2sReceiver = AeadReceiver(keys.c2sKey, AeadCrypto.DIRECTION_C2S, keys.transcript)
        val firstD = AeadCrypto.base64UrlDecode(c2s[0].string("d")!!)!!
        val opened0 = c2sReceiver.open(firstD)
        assertTrue(opened0 is AeadReceiver.OpenResult.Opened)
        assertEquals(c2s[0].string("plaintext"), String((opened0 as AeadReceiver.OpenResult.Opened).plaintext, Charsets.UTF_8))
        val replayed = c2sReceiver.open(firstD)
        assertTrue("duplicate frame must be Ignored, was $replayed", replayed is AeadReceiver.OpenResult.Ignored)
        assertEquals("replay", (replayed as AeadReceiver.OpenResult.Ignored).reason)
        val opened1 = c2sReceiver.open(AeadCrypto.base64UrlDecode(c2s[1].string("d")!!)!!)
        assertTrue(opened1 is AeadReceiver.OpenResult.Opened)
        assertEquals(c2s[1].string("plaintext"), String((opened1 as AeadReceiver.OpenResult.Opened).plaintext, Charsets.UTF_8))

        val inner = ArrayList<String>()
        val fatal = ArrayList<BridgeAeadException>()
        val session = BridgeAeadSession(
            secret = s.string("secret")!!,
            sendText = { true },
            onInnerText = { inner.add(it) },
            onFatal = { fatal.add(it) },
            keyPair = fixedKeyPair(s),
            initiatorNonce = hexBytes(s.string("initiatorNonceHex")!!),
        )
        session.start()
        session.handleWireText(s.obj("frames")!!.string("accept")!!)
        val s2c = s.array("s2cSealed")!!.map { it as JsonObject }
        val wire0 = "{\"t\":\"aead\",\"d\":\"" + s2c[0].string("d") + "\"}"
        session.handleWireText(wire0)
        session.handleWireText(wire0)
        session.handleWireText("{\"t\":\"aead\",\"d\":\"" + s2c[1].string("d") + "\"}")
        assertEquals(listOf(s2c[0].string("plaintext"), s2c[1].string("plaintext")), inner)
        assertEquals(1, session.rejectedFrames)
        assertTrue(fatal.isEmpty())
        assertFalse(session.failed)
    }

    @Test fun tamperedWrongKeyAndBadVersionFramesTriggerFatalIntegrityAndVersionFailures() {
        val s = scenarios().first()
        val pubI = AeadCrypto.base64UrlDecode(s.string("initiatorPublicKeyB64")!!)!!
        val pubR = AeadCrypto.base64UrlDecode(s.string("responderPublicKeyB64")!!)!!
        val shared = AeadCrypto.sharedSecret(
            AeadCrypto.privateKeyFromBytes(hexBytes(s.string("initiatorPrivateKeyHex")!!.padStart(64, '0'))),
            pubR,
        )
        val keys = AeadCrypto.deriveAeadKeys(shared, s.string("secret")!!, pubI, pubR, hexBytes(s.string("initiatorNonceHex")!!), hexBytes(s.string("responderNonceHex")!!))
        val negative = s.obj("negative")!!

        for (key in listOf("tamperedD", "wrongKeyD")) {
            val d = negative.string(key)!!
            val receiver = AeadReceiver(keys.c2sKey, AeadCrypto.DIRECTION_C2S, keys.transcript)
            val result = receiver.open(AeadCrypto.base64UrlDecode(d)!!)
            assertTrue("$key must fail GCM open, got $result", result is AeadReceiver.OpenResult.Failed)
            assertTrue((result as AeadReceiver.OpenResult.Failed).reason.contains("AEAD frame integrity"))
            assertFatalSessionOnSealed(s, d, "integrity")
        }
        val badVersion = negative.string("badVersionD")!!
        val versionResult = AeadReceiver(keys.c2sKey, AeadCrypto.DIRECTION_C2S, keys.transcript).open(AeadCrypto.base64UrlDecode(badVersion)!!)
        assertTrue(versionResult is AeadReceiver.OpenResult.Failed)
        assertTrue((versionResult as AeadReceiver.OpenResult.Failed).reason.contains("version"))
        assertFatalSessionOnSealed(s, badVersion, "version")
    }

    private fun assertFatalSessionOnSealed(s: JsonObject, d: String, expectedPart: String) {
        val inner = ArrayList<String>()
        val fatal = ArrayList<BridgeAeadException>()
        val session = BridgeAeadSession(
            secret = s.string("secret")!!,
            sendText = { true },
            onInnerText = { inner.add(it) },
            onFatal = { fatal.add(it) },
            keyPair = fixedKeyPair(s),
            initiatorNonce = hexBytes(s.string("initiatorNonceHex")!!),
        )
        session.start()
        session.handleWireText(s.obj("frames")!!.string("accept")!!)
        session.handleWireText("{\"t\":\"aead\",\"d\":\"" + d + "\"}")
        assertEquals(1, fatal.size)
        val message = fatal[0].message ?: ""
        assertTrue("expected '$expectedPart' in '$message'", message.contains(expectedPart) && message.contains("AEAD frame"))
        assertTrue(session.failed)
        assertFalse(session.ready)
        assertTrue(inner.isEmpty())
    }

    @Test fun aeadRefusedSurfacesCodeAndFailsSessionOnce() {
        val s = scenarios().first()
        val fatal = ArrayList<BridgeAeadException>()
        val inner = ArrayList<String>()
        val session = BridgeAeadSession(
            secret = s.string("secret")!!,
            sendText = { true },
            onInnerText = { inner.add(it) },
            onFatal = { fatal.add(it) },
            keyPair = fixedKeyPair(s),
            initiatorNonce = hexBytes(s.string("initiatorNonceHex")!!),
        )
        session.start()
        session.handleWireText("{\"t\":\"aead.refused\",\"code\":\"aead-required\"}")
        session.handleWireText("{\"t\":\"aead.refused\",\"code\":\"handshake-failed\"}")
        assertEquals(1, fatal.size)
        assertEquals("aead-required", fatal[0].refusalCode)
        assertEquals("AEAD handshake refused: aead-required", fatal[0].message)
        assertTrue(session.failed)
        assertFalse(session.ready)
        assertTrue(inner.isEmpty())
    }

    @Test fun independentJcaAndRfc5869CrossCheckMatchesProductionCrypto() {
        val rfcOkm = AeadCrypto.hkdfSha256(
            hexBytes("0b".repeat(22)),
            hexBytes("000102030405060708090a0b0c"),
            hexBytes("f0f1f2f3f4f5f6f7f8f9"),
            42,
        )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            AeadCrypto.toHex(rfcOkm),
        )

        val s = scenarios().first()
        val secret = s.string("secret")!!
        val ikmRid = java.security.MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8))
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(AeadCrypto.PROTOCOL_LABEL.plus("/routing").toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val prk = mac.doFinal(ikmRid)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update("routing-id".toByteArray(Charsets.UTF_8))
        mac.update(1.toByte())
        val expectedRid = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal().copyOf(16))
        assertEquals(expectedRid, AeadCrypto.aeadRoutingId(secret))

        val shared = hexBytes(s.string("sharedSecretHex")!!)
        val pubI = AeadCrypto.base64UrlDecode(s.string("initiatorPublicKeyB64")!!)!!
        val pubR = AeadCrypto.base64UrlDecode(s.string("responderPublicKeyB64")!!)!!
        val keys = AeadCrypto.deriveAeadKeys(shared, secret, pubI, pubR, hexBytes(s.string("initiatorNonceHex")!!), hexBytes(s.string("responderNonceHex")!!))
        val sender = AeadSender(keys.c2sKey, AeadCrypto.DIRECTION_C2S, keys.transcript)
        val label = "dsh-remote-bridge/aead/v1".toByteArray(Charsets.UTF_8)
        s.array("c2sSealed")!!.forEachIndexed { index, el ->
            val counterLong = index.toLong()
            val counterBytes = java.nio.ByteBuffer.allocate(8).putLong(counterLong).array()
            val nonce = ByteArray(4) + counterBytes
            val aad = label + keys.transcript + byteArrayOf(1) + counterBytes
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.c2sKey, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val body = cipher.doFinal((el as JsonObject).string("plaintext")!!.toByteArray(Charsets.UTF_8))
            val referenceSealed = (byteArrayOf(1) + counterBytes) + body
            assertArrayEquals(referenceSealed, sender.sealText(el.string("plaintext")!!))
            assertEquals(el.string("d"), java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(referenceSealed))
        }
    }

    @Test fun sealedEnvelopeIsNotRejectedAtTheFormerWireLimit() {
        val s = scenarios().first()
        val secret = s.string("secret")!!
        val pubI = AeadCrypto.base64UrlDecode(s.string("initiatorPublicKeyB64")!!)!!
        val pubR = AeadCrypto.base64UrlDecode(s.string("responderPublicKeyB64")!!)!!
        val shared = AeadCrypto.sharedSecret(
            AeadCrypto.privateKeyFromBytes(hexBytes(s.string("initiatorPrivateKeyHex")!!.padStart(64, '0'))),
            pubR,
        )
        val keys = AeadCrypto.deriveAeadKeys(
            shared, secret, pubI, pubR,
            hexBytes(s.string("initiatorNonceHex")!!), hexBytes(s.string("responderNonceHex")!!),
        )
        val inner = ArrayList<String>()
        val fatal = ArrayList<BridgeAeadException>()
        val session = BridgeAeadSession(
            secret = secret,
            sendText = { true },
            onInnerText = { inner.add(it) },
            onFatal = { fatal.add(it) },
            keyPair = fixedKeyPair(s),
            initiatorNonce = hexBytes(s.string("initiatorNonceHex")!!),
        )
        session.start()
        session.handleWireText(s.obj("frames")!!.string("accept")!!)

        // Match iOS: the AEAD transport itself does not reject a valid sealed frame merely
        // because AES-GCM and base64url make it larger than the inner protocol-frame threshold.
        val body = "x".repeat(8 * 1024 * 1024)
        val sender = AeadSender(keys.s2cKey, AeadCrypto.DIRECTION_S2C, keys.transcript)
        val d = AeadCrypto.base64UrlEncode(sender.sealText(body))
        val wire = "{\"t\":\"aead\",\"d\":\"" + d + "\"}"
        assertTrue(wire.toByteArray(Charsets.UTF_8).size > ProtocolV1.MAX_FRAME_BYTES)

        session.handleWireText(wire)
        assertEquals(1, inner.size)
        assertEquals(body.length, inner[0].length)
        assertTrue(fatal.isEmpty())
        assertTrue(session.ready)
        assertFalse(session.failed)
    }

    @Test fun localAndPublicHostClassificationMatchesContract() {
        for (host in listOf("localhost", "0.0.0.0", "127.0.0.1", "127.8.9.10", "[::1]", "::1", "myhost.local", "10.1.2.3", "192.168.1.9", "172.16.0.1", "172.31.255.254", "169.254.1.2", "fd12::1", "fc00::2", "fe80::1")) {
            assertTrue("$host should be local/LAN", BridgeClient.isLocalHost(host))
        }
        for (host in listOf("1bb8b6dd3624a967.dsh-market.com", "abc.trycloudflare.com", "example.com", "8.8.8.8", "172.32.0.1", "172.15.0.1", "203.0.113.7", "[2001:4860:4860::8888]")) {
            assertFalse("$host should be public", BridgeClient.isLocalHost(host))
        }
    }
}
