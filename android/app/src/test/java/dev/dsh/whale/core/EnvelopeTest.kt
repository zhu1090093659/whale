package dev.dsh.whale.core

import java.util.zip.Deflater
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvelopeTest {
    @Test fun requestUsesFrozenShape() {
        val text = Envelope.request(7, "session.list", buildJsonObject { put("cursor", "x") })
        assertEquals("{\"t\":\"req\",\"id\":7,\"m\":\"session.list\",\"p\":{\"cursor\":\"x\"}}", text)
    }

    @Test fun decodesResponseWithoutRoundingLargeId() {
        val frame = Envelope.decode("{\"t\":\"res\",\"id\":9007199254740990,\"ok\":true,\"r\":{\"accepted\":true}}")
        val response = frame as ServerFrame.Response
        assertEquals(9_007_199_254_740_990, response.id)
        assertEquals(true, (response.result as JsonObject).bool("accepted"))
    }

    @Test fun decodesRawDeflate() {
        val text = "{\"t\":\"ev\",\"seq\":1,\"m\":\"session.delta\",\"p\":{\"kind\":\"text\",\"text\":\"鲸\"}}"
        val deflater = Deflater(9, true)
        deflater.setInput(text.toByteArray())
        deflater.finish()
        val output = ByteArray(1024)
        val count = deflater.deflate(output)
        deflater.end()
        val event = Envelope.decodeDeflated(output.copyOf(count)) as ServerFrame.Event
        assertEquals("鲸", (event.payload as JsonObject).string("text"))
    }

    @Test fun rejectsServerRequest() {
        val error = runCatching { Envelope.decode("{\"t\":\"req\",\"id\":1,\"m\":\"hello\",\"p\":{}}") }.exceptionOrNull()
        assertTrue(error is EnvelopeException.DirectionViolation)
    }

    @Test fun measuresCeilingInUtf8Bytes() {
        val oversized = "鲸".repeat(ProtocolV1.MAX_FRAME_BYTES / 3 + 1)
        assertTrue(runCatching { Envelope.decode(oversized) }.exceptionOrNull() is EnvelopeException.TooLarge)
    }
}
