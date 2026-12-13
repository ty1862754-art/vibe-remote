package com.viberemote.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import com.viberemote.app.model.ConnectionConfig
import com.viberemote.app.model.MicTransportMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.sqrt

private data class DecodedSpeakerChunk(
    val channels: Int,
    val seq: Long,
    val sampleRate: Int,
    val pcm16: ByteArray,
)

class WirelessSpeakerPlayer(
    private val scope: CoroutineScope,
) {
    private var udpSocket: DatagramSocket? = null
    private var udpReceiveJob: Job? = null
    private var udpKeepAliveJob: Job? = null
    private var playbackJob: Job? = null
    private var audioTrack: AudioTrack? = null

    private val bufferLock = Object()
    private val reorderMap = TreeMap<Long, DecodedSpeakerChunk>()
    private var expectedSeq: Long = -1L
    private var bufferedBytes: Int = 0
    private var lastSampleL: Short = 0
    private var lastSampleR: Short = 0
    private var wasSilent: Boolean = true

    @Volatile
    var isPlaying: Boolean = false
        private set

    @Volatile
    var isMuted: Boolean = false

    @Volatile
    var targetBufferMs: Int = 35

    @Volatile
    var localUdpPort: Int = 0
        private set

    @Volatile
    private var levelCallback: ((Float) -> Unit)? = null

    fun start(
        config: ConnectionConfig,
        transport: MicTransportMode,
        duplexVoiceMode: Boolean,
        bufferMs: Int,
        onLevel: (Float) -> Unit,
        onError: (String) -> Unit,
    ): Int {
        stop()
        targetBufferMs = bufferMs.coerceIn(20, 140)
        levelCallback = onLevel
        synchronized(bufferLock) {
            reorderMap.clear()
            expectedSeq = -1L
            bufferedBytes = 0
        }
        lastSampleL = 0
        lastSampleR = 0
        wasSilent = true
        isPlaying = true

        var boundPort = 0
        if (transport == MicTransportMode.UDP) {
            val sock = runCatching {
                DatagramSocket().apply { soTimeout = 400 }
            }.getOrElse { exc ->
                isPlaying = false
                onError("无法创建音响接收 UDP 端口: ${exc.message}")
                return 0
            }
            udpSocket = sock
            boundPort = sock.localPort
            localUdpPort = boundPort

            // Start UDP receiver loop
            udpReceiveJob = scope.launch(Dispatchers.IO) {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val rxBuf = ByteArray(4096)
                while (isActive && isPlaying) {
                    val pkt = DatagramPacket(rxBuf, rxBuf.size)
                    try {
                        sock.receive(pkt)
                        if (pkt.length > 12) {
                            enqueuePacket(pkt.data, pkt.length)
                        }
                    } catch (_: SocketTimeoutException) {
                        // Normal idle timeout when Windows has no audio playing
                    } catch (_: Exception) {
                        if (!isPlaying) break
                    }
                }
            }

            // Periodically punch SREG|<token> so PC always targets this exact socket IP:port
            udpKeepAliveJob = scope.launch(Dispatchers.IO) {
                val addr = runCatching { InetAddress.getByName(config.host) }.getOrNull() ?: return@launch
                val regBytes = "SREG|${config.token}".toByteArray(Charsets.UTF_8)
                repeat(3) {
                    if (!isActive || !isPlaying) return@launch
                    runCatching { sock.send(DatagramPacket(regBytes, regBytes.size, addr, config.udpPort)) }
                    delay(120)
                }
                while (isActive && isPlaying) {
                    delay(4000)
                    runCatching { sock.send(DatagramPacket(regBytes, regBytes.size, addr, config.udpPort)) }
                }
            }
        }

        // Dedicated AudioTrack consumer with seq±4 reorder window, PLC fade, and continuous clock
        playbackJob = scope.launch(Dispatchers.IO) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            var currentRate = 48000
            var currentChannels = 2
            var levelTick = 0
            var silenceFrame = ByteArray((currentRate / 100) * currentChannels * 2)

            while (isActive && isPlaying) {
                val chunk = popNextChunk(waitMs = 12L)
                if (chunk == null) {
                    onLevel(0f)
                    val track = audioTrack
                    if (track != null) {
                        // Keep AudioTrack hardware clock continuous with smooth fade-out -> silence
                        if (!wasSilent) {
                            val fade = buildFadeOutFrame(
                                currentChannels,
                                lastSampleL,
                                lastSampleR,
                                frames = 32,
                            )
                            runCatching { track.write(fade, 0, fade.size, AudioTrack.WRITE_BLOCKING) }
                            lastSampleL = 0
                            lastSampleR = 0
                            wasSilent = true
                        }
                        runCatching {
                            track.write(silenceFrame, 0, silenceFrame.size, AudioTrack.WRITE_BLOCKING)
                        }
                    }
                    continue
                }

                if (audioTrack == null || chunk.sampleRate != currentRate || chunk.channels != currentChannels) {
                    releaseAudioTrack()
                    val created = createAudioTrack(
                        sampleRate = chunk.sampleRate,
                        channels = chunk.channels,
                        duplexVoiceMode = duplexVoiceMode,
                    )
                    if (created == null) {
                        onError("手机音响 AudioTrack 初始化失败 (${chunk.sampleRate}Hz)")
                        break
                    }
                    audioTrack = created
                    currentRate = chunk.sampleRate
                    currentChannels = chunk.channels
                    silenceFrame = ByteArray((currentRate / 100) * currentChannels * 2)
                    wasSilent = true
                    runCatching { created.play() }
                }

                val track = audioTrack ?: continue
                if (isMuted) {
                    onLevel(0f)
                    wasSilent = true
                    runCatching {
                        track.write(silenceFrame, 0, silenceFrame.size, AudioTrack.WRITE_BLOCKING)
                    }
                    continue
                }

                val pcm = chunk.pcm16
                if (wasSilent) {
                    applyFadeInInPlace(pcm, currentChannels, fadeFrames = 24)
                    wasSilent = false
                }
                recordTailSamples(pcm, currentChannels)

                runCatching {
                    track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                }
                levelTick += 1
                if (levelTick >= 4) {
                    levelTick = 0
                    onLevel(computeNormalizedLevel(pcm))
                }
            }
            onLevel(0f)
            releaseAudioTrack()
        }

        return boundPort
    }

    fun enqueueWsPacket(raw: ByteArray) {
        if (!isPlaying || raw.size <= 12) return
        enqueuePacket(raw, raw.size)
    }

    private fun enqueuePacket(buf: ByteArray, length: Int) {
        if (length <= 12) return
        if (buf[0] != 'V'.code.toByte() || buf[1] != 'S'.code.toByte()) return
        if (buf[2].toInt() != 1) return
        val channels = buf[3].toInt() and 0xFF
        if (channels != 1 && channels != 2) return

        val bb = ByteBuffer.wrap(buf, 4, 8).order(ByteOrder.BIG_ENDIAN)
        val seq = bb.int.toLong() and 0xFFFFFFFFL
        val sampleRate = bb.int
        if (sampleRate < 8000 || sampleRate > 96000) return

        val payloadLen = length - 12
        if (payloadLen < channels * 2) return
        val pcm = buf.copyOfRange(12, length)
        val item = DecodedSpeakerChunk(channels, seq, sampleRate, pcm)

        synchronized(bufferLock) {
            // Drop strictly stale packets older than our played cursor (with uint32 wraparound guard)
            if (expectedSeq >= 0L) {
                val delta = (seq - expectedSeq) and 0xFFFFFFFFL
                if (delta > 0x80000000L) {
                    return
                }
                // Huge jump (> 500 packets, e.g. server restarted) -> reset cursor cleanly
                if (delta > 500L) {
                    reorderMap.clear()
                    bufferedBytes = 0
                    expectedSeq = seq
                }
            } else {
                expectedSeq = seq
            }

            if (reorderMap.put(seq, item) == null) {
                bufferedBytes += pcm.size
            }

            // Target-latency aligned trimming: only trim when backlog exceeds max(2.5x target, 90ms)
            val bytesPerMs = maxOf(1, (sampleRate * channels * 2) / 1000)
            val targetBytes = targetBufferMs * bytesPerMs
            val maxBytes = maxOf((targetBytes * 5) / 2, 90 * bytesPerMs)
            if (bufferedBytes > maxBytes) {
                while (bufferedBytes > targetBytes && reorderMap.size > 1) {
                    val firstKey = reorderMap.firstKey()
                    val dropped = reorderMap.remove(firstKey) ?: break
                    bufferedBytes -= dropped.pcm16.size
                    expectedSeq = (firstKey + 1L) and 0xFFFFFFFFL
                }
            }
            bufferLock.notifyAll()
        }
    }

    private fun popNextChunk(waitMs: Long): DecodedSpeakerChunk? {
        synchronized(bufferLock) {
            if (reorderMap.isEmpty()) {
                runCatching { bufferLock.wait(waitMs) }
            }
            if (reorderMap.isEmpty()) return null

            val firstKey = reorderMap.firstKey()
            // Exact in-order packet ready immediately
            if (expectedSeq < 0L || firstKey == expectedSeq) {
                val chunk = reorderMap.remove(firstKey) ?: return null
                bufferedBytes = maxOf(0, bufferedBytes - chunk.pcm16.size)
                expectedSeq = (firstKey + 1L) and 0xFFFFFFFFL
                return chunk
            }

            // Small seq±4 reorder window: if gap <= 4 and queue is small, wait briefly for late packet
            val gap = (firstKey - expectedSeq) and 0xFFFFFFFFL
            if (gap in 1L..4L && reorderMap.size < 4) {
                runCatching { bufferLock.wait(min(waitMs, 10L)) }
                if (reorderMap.containsKey(expectedSeq)) {
                    val exact = reorderMap.remove(expectedSeq) ?: return null
                    bufferedBytes = maxOf(0, bufferedBytes - exact.pcm16.size)
                    expectedSeq = (expectedSeq + 1L) and 0xFFFFFFFFL
                    return exact
                }
            }

            // Late packet didn't arrive in window -> advance to earliest available packet cleanly
            val nextKey = reorderMap.firstKey()
            val next = reorderMap.remove(nextKey) ?: return null
            bufferedBytes = maxOf(0, bufferedBytes - next.pcm16.size)
            expectedSeq = (nextKey + 1L) and 0xFFFFFFFFL
            return next
        }
    }

    private fun recordTailSamples(pcm: ByteArray, channels: Int) {
        val frameBytes = channels * 2
        if (pcm.size < frameBytes) return
        val base = pcm.size - frameBytes
        lastSampleL = readInt16LE(pcm, base)
        lastSampleR = if (channels >= 2) readInt16LE(pcm, base + 2) else lastSampleL
    }

    private fun buildFadeOutFrame(channels: Int, startL: Short, startR: Short, frames: Int): ByteArray {
        val out = ByteArray(frames * channels * 2)
        for (i in 0 until frames) {
            val scale = 1.0f - (i.toFloat() / frames.toFloat())
            val l = (startL * scale).toInt().coerceIn(-32768, 32767).toShort()
            val pos = i * channels * 2
            writeInt16LE(out, pos, l)
            if (channels >= 2) {
                val r = (startR * scale).toInt().coerceIn(-32768, 32767).toShort()
                writeInt16LE(out, pos + 2, r)
            }
        }
        return out
    }

    private fun applyFadeInInPlace(pcm: ByteArray, channels: Int, fadeFrames: Int) {
        val totalFrames = pcm.size / (channels * 2)
        val n = min(totalFrames, fadeFrames)
        for (i in 0 until n) {
            val scale = i.toFloat() / n.toFloat()
            val pos = i * channels * 2
            val l = (readInt16LE(pcm, pos) * scale).toInt().toShort()
            writeInt16LE(pcm, pos, l)
            if (channels >= 2) {
                val r = (readInt16LE(pcm, pos + 2) * scale).toInt().toShort()
                writeInt16LE(pcm, pos + 2, r)
            }
        }
    }

    private fun readInt16LE(buf: ByteArray, offset: Int): Short {
        val lo = buf[offset].toInt() and 0xFF
        val hi = buf[offset + 1].toInt() shl 8
        return (hi or lo).toShort()
    }

    private fun writeInt16LE(buf: ByteArray, offset: Int, value: Short) {
        val v = value.toInt()
        buf[offset] = (v and 0xFF).toByte()
        buf[offset + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun createAudioTrack(
        sampleRate: Int,
        channels: Int,
        duplexVoiceMode: Boolean,
    ): AudioTrack? {
        val channelMask = if (channels >= 2) {
            AudioFormat.CHANNEL_OUT_STEREO
        } else {
            AudioFormat.CHANNEL_OUT_MONO
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return null

        val targetBytes = (sampleRate * channels * 2 * targetBufferMs) / 1000
        val bufSize = maxOf(minBuf, targetBytes)

        val attrs = AudioAttributes.Builder()
            .setUsage(
                if (duplexVoiceMode) {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                } else {
                    AudioAttributes.USAGE_MEDIA
                }
            )
            .setContentType(
                if (duplexVoiceMode) {
                    AudioAttributes.CONTENT_TYPE_SPEECH
                } else {
                    AudioAttributes.CONTENT_TYPE_MUSIC
                }
            )
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        return runCatching {
            val builder = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
            // Avoid combining PERFORMANCE_MODE_LOW_LATENCY with USAGE_VOICE_COMMUNICATION
            // (some tablets/phones route audio to earpiece or degrade voice quality when combined)
            if (!duplexVoiceMode) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            builder.build().takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        }.getOrNull()
    }

    private fun releaseAudioTrack() {
        audioTrack?.let { tr ->
            runCatching { tr.pause() }
            runCatching { tr.flush() }
            runCatching { tr.release() }
        }
        audioTrack = null
    }

    fun stop() {
        isPlaying = false
        localUdpPort = 0
        udpKeepAliveJob?.cancel()
        udpKeepAliveJob = null
        udpReceiveJob?.cancel()
        udpReceiveJob = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        synchronized(bufferLock) {
            reorderMap.clear()
            bufferedBytes = 0
            expectedSeq = -1L
            bufferLock.notifyAll()
        }
        playbackJob?.cancel()
        playbackJob = null
        releaseAudioTrack()
        levelCallback?.invoke(0f)
    }

    private fun computeNormalizedLevel(pcm16: ByteArray): Float {
        val sampleCount = pcm16.size / 2
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < pcm16.size) {
            val sample = readInt16LE(pcm16, i).toDouble() / 32768.0
            sumSq += sample * sample
            i += 2
        }
        val rms = sqrt(sumSq / sampleCount)
        if (rms <= 1e-6) return 0f
        val db = 20.0 * log10(rms)
        return ((db + 60.0) / 60.0).coerceIn(0.0, 1.0).toFloat()
    }
}
