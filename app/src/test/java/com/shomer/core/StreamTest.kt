package com.shomer.core

import com.shomer.core.camera.AudioIngest
import com.shomer.core.remote.DeviceMac
import com.shomer.core.stream.Fmp4
import com.shomer.core.stream.Frame
import com.shomer.core.stream.HevcConfig
import com.shomer.core.stream.Wire
import com.shomer.core.stream.WsCodec
import com.shomer.core.web.WebModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamTest {
    @Test fun audioPortDoesNotCollideWithTheTunnel() {
        assertEquals(8091, AudioIngest.PORT)
        assertEquals(8081, WebModule.TUNNEL_PORT)
        assertFalse(AudioIngest.PORT == WebModule.TUNNEL_PORT)
    }

    @Test fun fmp4InitHasFtypAndMoov() {
        val init = Fmp4.initSegment(Wire.CODEC_HEVC, 2560, 1920, byteArrayOf(1, 2, 3, 4))
        val boxes = Fmp4.boxes(init).map { it.first }
        assertTrue(boxes.contains("ftyp"))
        assertTrue(boxes.contains("moov"))
    }

    @Test fun annexBStartCodesAreNotAnHvcCRecord() {
        val annexB = byteArrayOf(0, 0, 0, 1, 0x40, 0x01, 0x0c)
        assertFalse(HevcConfig.looksLikeRecord(annexB))
        assertTrue(HevcConfig.looksLikeRecord(byteArrayOf(1, 1, 0x60)))
    }

    @Test fun wireRoundTrip() {
        val payload = byteArrayOf(9, 8, 7)
        val encoded = Wire.encode(Frame(Wire.VIDEO, Wire.FLAG_KEY, Wire.CAM_GRID, Wire.CODEC_HEVC, 1234, payload))
        val (frame, used) = Wire.tryDecode(encoded)!!
        assertEquals(encoded.size, used)
        assertEquals(Wire.VIDEO, frame.type)
        assertTrue(payload.contentEquals(frame.payload))
    }

    @Test fun websocketAcceptMatchesRfc() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WsCodec.accept("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test fun deviceMacChangesWithNonce() {
        val token = ByteArray(16) { 7 }
        val a = DeviceMac.sign(token, "shomer", 1L, "n1")
        val b = DeviceMac.sign(token, "shomer", 1L, "n2")
        assertEquals(64, a.length)
        assertFalse(a == b)
    }
}
