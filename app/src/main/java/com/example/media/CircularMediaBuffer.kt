package com.example.media

import android.media.MediaCodec
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class MediaTrackType {
    VIDEO,
    AUDIO
}

/**
 * Representa um pacote codificado (H.264 ou AAC) mantido em memória RAM.
 */
data class EncodedPacket(
    val trackType: MediaTrackType,
    val data: ByteArray,
    val ptsUs: Long,
    val flags: Int
) {
    val isVideoKeyFrame: Boolean
        get() = trackType == MediaTrackType.VIDEO &&
            (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedPacket) return false
        return trackType == other.trackType &&
            ptsUs == other.ptsUs &&
            flags == other.flags &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = trackType.hashCode()
        result = 31 * result + data.contentHashCode()
        result = 31 * result + ptsUs.hashCode()
        result = 31 * result + flags
        return result
    }
}

data class BufferSnapshot(
    val packets: List<EncodedPacket>,
    val basePtsUs: Long,
    val durationMs: Long
)

/**
 * Buffer Circular (Ring Buffer) em RAM para pré-gravação retroativa de até 30 segundos.
 *
 * Estratégia de zero perda de quadros e reprodução válida:
 * 1. Todos os pacotes H.264 e AAC entram continuamente nesta fila com seus timestamps monotônicos.
 * 2. Sempre que um pacote de vídeo excede a janela de 30s (`targetWindowUs`), descartamos pacotes
 *    antigos somente até o Keyframe (IDR / Sync Frame) mais recente que ainda preserve >= 30s,
 *    garantindo que o início do buffer seja sempre um quadro-chave decodificável.
 * 3. Ao acionar "gravar", `snapshot()` copia a lista em < 1 ms iniciando exatamente no primeiro
 *    Keyframe disponível e continua alimentando o buffer circular em paralelo para a próxima sessão.
 */
class CircularMediaBuffer(
    private val targetWindowUs: Long = 30_000_000L,
    private val hardMaxBytes: Long = 110L * 1024L * 1024L
) {
    private val lock = ReentrantLock()
    private val packets = ArrayDeque<EncodedPacket>()
    private var totalBytes: Long = 0L

    fun append(packet: EncodedPacket) {
        lock.withLock {
            packets.addLast(packet)
            totalBytes += packet.data.size
            trimToWindowLocked()
        }
    }

    fun getBufferedDurationMs(): Long {
        lock.withLock {
            val firstVideo = packets.firstOrNull { it.trackType == MediaTrackType.VIDEO } ?: return 0L
            val lastVideo = packets.lastOrNull { it.trackType == MediaTrackType.VIDEO } ?: return 0L
            return ((lastVideo.ptsUs - firstVideo.ptsUs) / 1000L).coerceAtLeast(0L)
        }
    }

    /**
     * Retorna uma fotografia consistente do buffer começando no primeiro Keyframe de vídeo,
     * acompanhada de todos os pacotes de áudio a partir daquele instante.
     */
    fun snapshot(): BufferSnapshot {
        lock.withLock {
            val firstKeyFrameIndex = packets.indexOfFirst { it.isVideoKeyFrame }
            if (firstKeyFrameIndex < 0) {
                return BufferSnapshot(emptyList(), 0L, 0L)
            }
            val basePtsUs = packets[firstKeyFrameIndex].ptsUs
            val result = ArrayList<EncodedPacket>(packets.size - firstKeyFrameIndex)
            for (i in firstKeyFrameIndex until packets.size) {
                val p = packets[i]
                if (p.ptsUs >= basePtsUs) {
                    result.add(p)
                }
            }
            val lastPts = result.lastOrNull { it.trackType == MediaTrackType.VIDEO }?.ptsUs ?: basePtsUs
            val durationMs = ((lastPts - basePtsUs) / 1000L).coerceAtLeast(0L)
            return BufferSnapshot(result, basePtsUs, durationMs)
        }
    }

    fun clear() {
        lock.withLock {
            packets.clear()
            totalBytes = 0L
        }
    }

    private fun trimToWindowLocked() {
        val latestVideoPts = packets.lastOrNull { it.trackType == MediaTrackType.VIDEO }?.ptsUs ?: return
        val cutoffPts = latestVideoPts - targetWindowUs

        // Encontra o keyframe mais recente que ainda seja <= cutoffPts para manter >= 30s intactos.
        var trimTargetIndex = -1
        for (i in packets.indices) {
            val packet = packets[i]
            if (packet.isVideoKeyFrame && packet.ptsUs <= cutoffPts) {
                trimTargetIndex = i
            } else if (packet.ptsUs > cutoffPts) {
                break
            }
        }

        if (trimTargetIndex > 0) {
            val targetPts = packets[trimTargetIndex].ptsUs
            while (packets.isNotEmpty()) {
                val head = packets.first()
                if (head.ptsUs < targetPts) {
                    packets.removeFirst()
                    totalBytes -= head.data.size
                } else {
                    break
                }
            }
        }

        // Proteção de memória caso algum dispositivo atrase keyframes
        while (totalBytes > hardMaxBytes && packets.size > 2) {
            val nextKeyIndex = (1 until packets.size).firstOrNull { packets[it].isVideoKeyFrame }
            if (nextKeyIndex != null && nextKeyIndex > 0) {
                val nextKeyPts = packets[nextKeyIndex].ptsUs
                while (packets.isNotEmpty() && packets.first().ptsUs < nextKeyPts) {
                    val removed = packets.removeFirst()
                    totalBytes -= removed.data.size
                }
            } else {
                break
            }
        }
    }
}
