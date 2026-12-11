package com.example

import android.media.MediaCodec
import com.example.media.CircularMediaBuffer
import com.example.media.EncodedPacket
import com.example.media.MediaTrackType
import com.example.voice.VoiceCommand
import com.example.voice.VoiceCommandListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CircularBufferAndVoiceTest {

    @Test
    fun `circular buffer retains at least 30s aligned to video keyframe`() {
        val buffer = CircularMediaBuffer(targetWindowUs = 30_000_000L)

        // Simula 40 segundos de vídeo com 1 keyframe por segundo
        for (sec in 0 until 40) {
            val ptsUs = sec * 1_000_000L
            buffer.append(
                EncodedPacket(
                    trackType = MediaTrackType.VIDEO,
                    data = ByteArray(1024),
                    ptsUs = ptsUs,
                    flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
                )
            )
            buffer.append(
                EncodedPacket(
                    trackType = MediaTrackType.AUDIO,
                    data = ByteArray(256),
                    ptsUs = ptsUs + 10_000L,
                    flags = 0
                )
            )
        }

        val snapshot = buffer.snapshot()
        assertTrue(snapshot.packets.isNotEmpty())
        assertTrue(snapshot.packets.first().isVideoKeyFrame)
        assertTrue(snapshot.durationMs >= 30_000L)
        // O timestamp inicial deve ser <= 9s (39s - 30s = 9s)
        assertEquals(9_000_000L, snapshot.basePtsUs)
    }

    @Test
    fun `voice parser matches gravar and parar case-insensitively`() {
        assertEquals(VoiceCommand.START_RECORDING, VoiceCommandListener.parseVoiceCommand("Gravar"))
        assertEquals(VoiceCommand.START_RECORDING, VoiceCommandListener.parseVoiceCommand("ok camera gravar agora"))
        assertEquals(VoiceCommand.STOP_RECORDING, VoiceCommandListener.parseVoiceCommand("PARAR"))
        assertEquals(VoiceCommand.STOP_RECORDING, VoiceCommandListener.parseVoiceCommand("parar gravação"))
        assertNull(VoiceCommandListener.parseVoiceCommand("aumentar brilho"))
    }
}
