package dev.dsh.whale.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebRtcFramingTest {
    @Test fun roundTripsShortUtf8AndLargeW1Messages() {
        for (text in listOf("W1.small.1.x", "W1.中文.1." + "汉字".repeat(25_000), "W1.large.1." + "a".repeat(180_123))) {
            val frames = encodeWebRtcFrames(text)
            assertTrue(frames.isNotEmpty())
            val assembler = WebRtcFrameAssembler()
            var result: String? = null
            for (frame in frames) result = assembler.accept(frame) ?: result
            assertEquals(text, result)
            assertFalse(assembler.broken)
        }
    }

    @Test fun rejectsMalformedFramesUntilReset() {
        val assembler = WebRtcFrameAssembler()
        assertNull(assembler.accept(byteArrayOf(2, 65)))
        assertNull(assembler.accept(byteArrayOf(1, 65)))
        assertNull(assembler.accept(byteArrayOf(0, 66)))
        assertTrue(assembler.broken)
        assembler.reset()
        assertEquals("B", assembler.accept(byteArrayOf(0, 66)))
    }

    @Test fun boundsPendingAndRejectsInvalidUtf8() {
        val assembler = WebRtcFrameAssembler()
        val chunk = ByteArray(WEBRTC_CHUNK_BYTES) { 65 }
        val partial = byteArrayOf(1) + chunk
        repeat(180) { assembler.accept(partial) }
        assertTrue(assembler.broken)
        assembler.reset()
        assertNull(assembler.accept(byteArrayOf(0, 0xc3.toByte(), 0x28)))
        assertTrue(assembler.broken)
    }

    @Test fun publicStunDefaultsStayDistinctAndIncludeTheExpandedPool() {
        assertEquals(12, DEFAULT_STUN_SERVERS.size)
        assertEquals(DEFAULT_STUN_SERVERS.size, DEFAULT_STUN_SERVERS.distinct().size)
        assertTrue(("stun.nextcloud.com" to 443) in DEFAULT_STUN_SERVERS)
        assertTrue(("stun.douyucdn.cn" to 18000) in DEFAULT_STUN_SERVERS)
        assertTrue(("stun.chat.bilibili.com" to 3478) in DEFAULT_STUN_SERVERS)
    }
}
