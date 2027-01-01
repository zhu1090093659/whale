package dev.dsh.whale.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FramePacketsTest {
    @Test fun compressedHostFrameIsReassembledBeforeEnvelopeDecode() {
        val original = "{\"t\":\"res\",\"id\":1,\"ok\":true,\"r\":{\"text\":\"" +
            "same-shape ".repeat(20_000) + "\"}}"
        val parts = FramePacketEncoder.encode(original)
        assertEquals(1, parts.size)
        assertTrue(parts.single().length < original.length / 4)
        assertTrue(parts.single().contains("\"e\":\"deflate\""))
        assertEquals(original, FramePacketAssembler().accept(parts.single()))
    }

    @Test fun largeUncompressibleFrameKeepsOrderAndUnicodeWithoutSplittingSurrogates() {
        val original = "{\"t\":\"res\",\"id\":2,\"ok\":true,\"r\":{\"text\":\"" +
            "字𠀀 ".repeat(20_000) + "\",\"noise\":\"" + "x".repeat(300_000) + "\"}}"
        val parts = FramePacketEncoder.encode(original, compress = false)
        assertTrue(parts.size > 2)
        assertTrue(parts.all { it.length < 140_000 })
        val receiver = FramePacketAssembler()
        var decoded: String? = null
        for (part in parts) decoded = receiver.accept(part)
        assertEquals(original, decoded)
    }

    @Test fun incompleteOutOfOrderAndExpansionBombAreRejected() {
        val original = "{\"t\":\"res\",\"id\":3,\"ok\":true,\"r\":\"" + "a".repeat(140_000) + "\"}"
        val parts = FramePacketEncoder.encode(original, compress = false)
        assertTrue(parts.size > 1)
        val receiver = FramePacketAssembler()
        assertNull(receiver.accept(parts.first()))
        assertThrows(FramePacketException::class.java) { receiver.accept(parts.last()) }
        receiver.reset()
        val bomb = "{\"t\":\"res\",\"id\":4,\"ok\":true,\"r\":\"" + "a".repeat(ProtocolV1.MAX_FRAME_BYTES) + "\"}"
        assertThrows(FramePacketException::class.java) { FramePacketAssembler().accept(FramePacketEncoder.encode(bomb).single()) }
    }

    @Test fun realHostCompressedPacketIsAcceptedByTheAndroidDecoder() {
        val original = "{\"t\":\"res\",\"id\":9,\"ok\":true,\"r\":{\"text\":\"" + "跨端压缩验证 ".repeat(200) + "\"}}"
        val packet = """{"t":"pkt","v":1,"e":"deflate","id":"jnFFFY4OS5M","i":0,"n":1,"d":"7cq7CYAwFAXQVeTWWcA3jynEQohPEEIKa8U5_BQpbVxHErcQxxBuezgeCoGzHQzqClIatA1EXW8NHMRD7fCVfK7piPcypWt79jnHsSCRSCQSiUQikUgkEuk3hBBe"}"""
        assertEquals(original, FramePacketAssembler().accept(packet))
    }

    @Test fun helloDeclaresThePacketExtensionAndPlainFramesPassThrough() {
        val hello = ProtocolV1.helloPayload
        assertEquals("frame.packet.v1", FramePacketAssembler.CAPABILITY)
        assertTrue(ProtocolV1.clientCapabilities.contains(ProtocolV1.Capability.FRAME_PACKET))
        assertTrue(hello["cap"]?.toString()?.contains("frame.packet.v1") == true)
        val ordinary = "{\"t\":\"res\",\"id\":5,\"ok\":true,\"r\":{}}"
        assertEquals(ordinary, FramePacketAssembler().accept(ordinary))
    }
}
