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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.sqrt

private data class DecodedSpeakerChunk(
    val channels: Int,
    val streamEpoch: Int,
    val seq: Long,
    val sampleRate: Int,
    val pcm16: ByteArray,
)

private class PlaybackSession(
    val sessionId: Long,
    val transport: MicTransportMode,
    val duplexVoiceMode: Boolean,
    val targetBufferMs: Int,
) {
    val stopped = AtomicBoolean(false)
    val streamEpoch = AtomicInteger(0)
    val packetsReceived = AtomicLong(0L)
    val bufferLock = Object()
    val reorderMap = TreeMap<Long, DecodedSpeakerChunk>()

    var activeEpoch: Int = -1
    var expectedSeq: Long = -1L
    var bufferedBytes: Int = 0
    var primed: Boolean = false
    var lastFrameBytes: Int = 960
    var lastSampleL: Short = 0
    var lastSampleR: Short = 0
    var wasSilent: Boolean = true

    @Volatile
    var udpSocket: DatagramSocket? = null
    @Volatile
    var audioTrack: AudioTrack? = null
    @Volatile
    var udpReceiveJob: Job? = null
    @Volatile
    var udpKeepAliveJob: Job? = null
    @Volatile
    var playbackJob: Job? = null

    fun releaseTrackOnly() {
        val tr = audioTrack
        audioTrack = null
        if (tr != null) {
            runCatching { tr.pause() }
            runCatching { tr.flush() }
            runCatching { tr.release() }
        }
    }

    fun close() {
        if (!stopped.compareAndSet(false, true)) return
        udpKeepAliveJob?.cancel()
        udpReceiveJob?.cancel()
        runCatching { udpSocket?.close() }
        udpSocket = null
        synchronized(bufferLock) {
            reorderMap.clear()
            bufferedBytes = 0
            expectedSeq = -1L
            primed = false
            bufferLock.notifyAll()
        }
        playbackJob?.cancel()
        releaseTrackOnly()
    }
}

class WirelessSpeakerPlayer(
    private val scope: CoroutineScope,
) {
    private val sessionSeq = AtomicLong(0L)

    @Volatile
    private var activeSession: PlaybackSession? = null

    @Volatile
    var isMuted: Boolean = false

    @Volatile
    var targetBufferMs: Int = 65

    @Volatile
    var localUdpPort: Int = 0
        private set

    val isPlaying: Boolean
        get() = activeSession?.stopped?.get() == false

    val receivedPackets: Long
        get() = activeSession?.packetsReceived?.get() ?: 0L

    fun updateStreamEpoch(epoch: Int) {
        if (epoch > 0) {
            activeSession?.streamEpoch?.set(epoch)
        }
    }

    fun start(
        config: ConnectionConfig,
        transport: MicTransportMode,
        duplexVoiceMode: Boolean,
        bufferMs: Int,
        onLevel: (Float) -> Unit,
        onPacketsChanged: (Long) -> Unit = {},
        onError: (String) -> Unit,
    ): Int {
        stop()
        targetBufferMs = bufferMs.coerceIn(40, 180)
        val session = PlaybackSession(
            sessionId = sessionSeq.incrementAndGet(),
            transport = transport,
            duplexVoiceMode = duplexVoiceMode,
            targetBufferMs = targetBufferMs,
        )

        var boundPort = 0
        if (transport == MicTransportMode.UDP) {
            val sock = runCatching {
                DatagramSocket().apply {
                    soTimeout = 350
                    runCatching { receiveBufferSize = 262144 }
                }
            }.getOrElse { exc ->
                session.close()
                onError("无法创建音响接收 UDP 端口: ${exc.message}")
                return 0
            }
            session.udpSocket = sock
            boundPort = sock.localPort
            localUdpPort = boundPort

            session.udpReceiveJob = scope.launch(Dispatchers.IO) {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val rxBuf = ByteArray(4096)
                while (isActive && !session.stopped.get()) {
                    val pkt = DatagramPacket(rxBuf, rxBuf.size)
                    try {
                        sock.receive(pkt)
                        if (pkt.length > 12) {
                            enqueuePacket(session, pkt.data, pkt.length)
                        }
                    } catch (_: SocketTimeoutException) {
                        // Normal idle timeout when PC is silent
                    } catch (_: Exception) {
                        if (session.stopped.get()) break
                    }
                }
            }

            session.udpKeepAliveJob = scope.launch(Dispatchers.IO) {
                val addr = runCatching { InetAddress.getByName(config.host) }.getOrNull() ?: return@launch
                repeat(4) {
                    if (!isActive || session.stopped.get()) return@launch
                    val ep = session.streamEpoch.get()
                    val msg = if (ep > 0) "SREG|${config.token}|$ep" else "SREG|${config.token}"
                    val regBytes = msg.toByteArray(Charsets.UTF_8)
                    runCatching { sock.send(DatagramPacket(regBytes, regBytes.size, addr, config.udpPort)) }
                    delay(120)
                }
                while (isActive && !session.stopped.get()) {
                    delay(3500)
                    val ep = session.streamEpoch.get()
                    val msg = if (ep > 0) "SREG|${config.token}|$ep" else "SREG|${config.token}"
                    val regBytes = msg.toByteArray(Charsets.UTF_8)
                    runCatching { sock.send(DatagramPacket(regBytes, regBytes.size, addr, config.udpPort)) }
                }
            }
        }

        activeSession = session

        session.playbackJob = scope.launch(Dispatchers.IO) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            var currentRate = 48000
            var currentChannels = 2
            var levelTick = 0
            var idleSinceMs = 0L

            try {
                while (isActive && !session.stopped.get()) {
                    val chunk = popNextChunk(
                        session = session,
                        sampleRate = currentRate,
                        channels = currentChannels,
                    )
                    if (chunk == null) {
                        val nowMs = System.currentTimeMillis()
                        if (idleSinceMs == 0L) idleSinceMs = nowMs
                        if (nowMs - idleSinceMs >= 160L) {
                            onLevel(0f)
                            val tr = session.audioTrack
                            if (tr != null && !session.wasSilent) {
                                val fade = buildFadeOutFrame(
                                    currentChannels,
                                    session.lastSampleL,
                                    session.lastSampleR,
                                    frames = 32,
                                )
                                writeAllBytes(session, tr, fade)
                                session.lastSampleL = 0
                                session.lastSampleR = 0
                                session.wasSilent = true
                                synchronized(session.bufferLock) {
                                    session.primed = false
                                }
                            }
                        }
                        continue
                    }
                    idleSinceMs = 0L

                    if (session.audioTrack == null || chunk.sampleRate != currentRate || chunk.channels != currentChannels) {
                        session.releaseTrackOnly()
                        val created = createAudioTrack(
                            sampleRate = chunk.sampleRate,
                            channels = chunk.channels,
                            duplexVoiceMode = session.duplexVoiceMode,
                            bufferMs = session.targetBufferMs,
                        )
                        if (created == null) {
                            onError("手机音响 AudioTrack 初始化失败 (${chunk.sampleRate}Hz)")
                            break
                        }
                        session.audioTrack = created
                        currentRate = chunk.sampleRate
                        currentChannels = chunk.channels
                        session.wasSilent = true
                        runCatching { created.play() }
                    }

                    val track = session.audioTrack ?: continue
                    if (isMuted) {
                        onLevel(0f)
                        session.wasSilent = true
                        continue
                    }

                    val pcm = chunk.pcm16
                    if (session.wasSilent) {
                        applyFadeInInPlace(pcm, currentChannels, fadeFrames = 24)
                        session.wasSilent = false
                    }
                    recordTailSamples(session, pcm, currentChannels)

                    val writeResult = writeAllBytes(session, track, pcm)
                    if (writeResult == AudioTrack.ERROR_DEAD_OBJECT) {
                        // Rebuild AudioTrack seamlessly on audio route change (e.g. headphones plugged/unplugged)
                        session.releaseTrackOnly()
                        val rebuilt = createAudioTrack(
                            sampleRate = currentRate,
                            channels = currentChannels,
                            duplexVoiceMode = session.duplexVoiceMode,
                            bufferMs = session.targetBufferMs,
                        )
                        if (rebuilt == null) {
                            onError("音响设备切换后重建失败")
                            break
                        }
                        session.audioTrack = rebuilt
                        session.wasSilent = true
                        runCatching { rebuilt.play() }
                        continue
                    } else if (writeResult < 0) {
                        onError("音响写入失败 (code=$writeResult)")
                        break
                    }

                    levelTick += 1
                    if (levelTick >= 4) {
                        levelTick = 0
                        onLevel(computeNormalizedLevel(pcm))
                        onPacketsChanged(session.packetsReceived.get())
                    }
                }
            } finally {
                onLevel(0f)
                session.releaseTrackOnly()
                if (activeSession === session) {
                    activeSession = null
                }
            }
        }

        return boundPort
    }

    fun enqueueWsPacket(raw: ByteArray) {
        val session = activeSession ?: return
        if (session.stopped.get() || raw.size <= 12) return
        enqueuePacket(session, raw, raw.size)
    }

    private fun enqueuePacket(session: PlaybackSession, buf: ByteArray, length: Int) {
        if (length <= 12) return
        if (buf[0] != 'V'.code.toByte() || buf[1] != 'S'.code.toByte()) return
        val version = buf[2].toInt() and 0xFF
        val channels = buf[3].toInt() and 0xFF
        if (channels != 1 && channels != 2) return

        val streamEpoch: Int
        val seq: Long
        val sampleRate: Int
        val headerLen: Int
        if (version == 2) {
            if (length <= 14) return
            headerLen = 14
            val bb = ByteBuffer.wrap(buf, 4, 10).order(ByteOrder.BIG_ENDIAN)
            streamEpoch = bb.short.toInt() and 0xFFFF
            seq = bb.int.toLong() and 0xFFFFFFFFL
            sampleRate = bb.int
        } else if (version == 1) {
            headerLen = 12
            val bb = ByteBuffer.wrap(buf, 4, 8).order(ByteOrder.BIG_ENDIAN)
            streamEpoch = 0
            seq = bb.int.toLong() and 0xFFFFFFFFL
            sampleRate = bb.int
        } else {
            return
        }

        if (sampleRate < 8000 || sampleRate > 96000) return
        val payloadLen = length - headerLen
        if (payloadLen < channels * 2) return
        val pcm = buf.copyOfRange(headerLen, length)
        val item = DecodedSpeakerChunk(channels, streamEpoch, seq, sampleRate, pcm)

        synchronized(session.bufferLock) {
            if (session.stopped.get()) return

            // New PC stream epoch (e.g. switched PC output device) -> reset seq cursor immediately!
            if (streamEpoch > 0 && session.activeEpoch >= 0 && streamEpoch != session.activeEpoch) {
                session.reorderMap.clear()
                session.bufferedBytes = 0
                session.primed = false
                session.expectedSeq = seq
                session.activeEpoch = streamEpoch
            } else if (session.activeEpoch < 0) {
                session.activeEpoch = streamEpoch
                session.expectedSeq = seq
            } else if (session.expectedSeq >= 0L) {
                val delta = (seq - session.expectedSeq) and 0xFFFFFFFFL
                if (delta > 0x80000000L) {
                    return // Stale packet behind cursor
                }
                if (delta > 400L) {
                    session.reorderMap.clear()
                    session.bufferedBytes = 0
                    session.primed = false
                    session.expectedSeq = seq
                }
            }

            if (session.reorderMap.put(seq, item) == null) {
                session.bufferedBytes += pcm.size
                session.lastFrameBytes = pcm.size
                session.packetsReceived.incrementAndGet()
            }

            val bytesPerMs = maxOf(1, (sampleRate * channels * 2) / 1000)
            val targetBytes = targetBufferMs.coerceIn(40, 180) * bytesPerMs
            val primeBytes = maxOf(bytesPerMs * 40, targetBytes)
            if (!session.primed && session.bufferedBytes >= primeBytes) {
                session.primed = true
            }

            // Conservative latency cap: only trim if backlog exceeds max(3x target, 220ms)
            val maxBytes = maxOf(targetBytes * 3, 220 * bytesPerMs)
            if (session.bufferedBytes > maxBytes) {
                while (session.bufferedBytes > targetBytes && session.reorderMap.size > 1) {
                    val firstKey = session.reorderMap.firstKey()
                    val dropped = session.reorderMap.remove(firstKey) ?: break
                    session.bufferedBytes = maxOf(0, session.bufferedBytes - dropped.pcm16.size)
                    session.expectedSeq = (firstKey + 1L) and 0xFFFFFFFFL
                }
            }
            session.bufferLock.notifyAll()
        }
    }

    private fun popNextChunk(
        session: PlaybackSession,
        sampleRate: Int,
        channels: Int,
    ): DecodedSpeakerChunk? {
        synchronized(session.bufferLock) {
            if (session.stopped.get()) return null

            // TRUE pre-buffering while-loop: never bypasses on packet #1!
            if (!session.primed) {
                val bytesPerMs = maxOf(1, (sampleRate * channels * 2) / 1000)
                val primeBytes = maxOf(bytesPerMs * 40, targetBufferMs.coerceIn(40, 180) * bytesPerMs)
                val deadlineMs = System.currentTimeMillis() + 260L
                while (!session.stopped.get() && !session.primed && session.bufferedBytes < primeBytes) {
                    val rem = deadlineMs - System.currentTimeMillis()
                    if (rem <= 0L) break
                    runCatching { session.bufferLock.wait(min(rem, 40L)) }
                }
                if (session.stopped.get() || session.reorderMap.isEmpty()) return null
                if (session.bufferedBytes >= primeBytes || System.currentTimeMillis() >= deadlineMs) {
                    session.primed = true
                } else {
                    return null
                }
            }

            if (session.reorderMap.isEmpty()) {
                runCatching { session.bufferLock.wait(50L) }
                if (session.stopped.get() || session.reorderMap.isEmpty()) return null
            }

            val firstKey = session.reorderMap.firstKey()
            if (session.expectedSeq < 0L || firstKey == session.expectedSeq) {
                val chunk = session.reorderMap.remove(firstKey) ?: return null
                session.bufferedBytes = maxOf(0, session.bufferedBytes - chunk.pcm16.size)
                session.expectedSeq = (firstKey + 1L) and 0xFFFFFFFFL
                return chunk
            }

            // Reorder window (seq±6): wait briefly up to 16ms total for the missing sequence number
            val gap = (firstKey - session.expectedSeq) and 0xFFFFFFFFL
            if (gap in 1L..6L && session.reorderMap.size < 8) {
                val waitUntil = System.currentTimeMillis() + 16L
                while (!session.stopped.get() && !session.reorderMap.containsKey(session.expectedSeq)) {
                    val rem = waitUntil - System.currentTimeMillis()
                    if (rem <= 0L) break
                    runCatching { session.bufferLock.wait(rem) }
                }
                if (session.stopped.get() || session.reorderMap.isEmpty()) return null
                if (session.reorderMap.containsKey(session.expectedSeq)) {
                    val exact = session.reorderMap.remove(session.expectedSeq) ?: return null
                    session.bufferedBytes = maxOf(0, session.bufferedBytes - exact.pcm16.size)
                    session.expectedSeq = (session.expectedSeq + 1L) and 0xFFFFFFFFL
                    return exact
                }
            }

            // Fixed-frame PLC: if 1..3 packets are genuinely lost, synthesize one smooth decaying 5ms frame
            // to preserve timeline continuity instead of hard-splicing discontinuous waveforms!
            val postGap = if (session.reorderMap.isNotEmpty()) {
                (session.reorderMap.firstKey() - session.expectedSeq) and 0xFFFFFFFFL
            } else {
                0L
            }
            if (postGap in 1L..3L) {
                val missingSeq = session.expectedSeq
                session.expectedSeq = (missingSeq + 1L) and 0xFFFFFFFFL
                val frameLen = maxOf(channels * 2, session.lastFrameBytes)
                val plcPcm = buildPlcDecayFrame(
                    channels = channels,
                    startL = session.lastSampleL,
                    startR = session.lastSampleR,
                    byteLen = frameLen,
                )
                return DecodedSpeakerChunk(
                    channels = channels,
                    streamEpoch = maxOf(0, session.activeEpoch),
                    seq = missingSeq,
                    sampleRate = sampleRate,
                    pcm16 = plcPcm,
                )
            }

            if (session.reorderMap.isEmpty()) return null
            val nextKey = session.reorderMap.firstKey()
            val next = session.reorderMap.remove(nextKey) ?: return null
            session.bufferedBytes = maxOf(0, session.bufferedBytes - next.pcm16.size)
            session.expectedSeq = (nextKey + 1L) and 0xFFFFFFFFL
            return next
        }
    }

    private fun writeAllBytes(session: PlaybackSession, track: AudioTrack, data: ByteArray): Int {
        var offset = 0
        while (offset < data.size && !session.stopped.get()) {
            val written = runCatching {
                track.write(data, offset, data.size - offset, AudioTrack.WRITE_BLOCKING)
            }.getOrElse { return AudioTrack.ERROR_INVALID_OPERATION }
            if (written > 0) {
                offset += written
            } else if (written < 0) {
                return written
            } else {
                // Zero progress guard
                break
            }
        }
        return offset
    }

    private fun recordTailSamples(session: PlaybackSession, pcm: ByteArray, channels: Int) {
        val frameBytes = channels * 2
        if (pcm.size < frameBytes) return
        val base = pcm.size - frameBytes
        session.lastSampleL = readInt16LE(pcm, base)
        session.lastSampleR = if (channels >= 2) readInt16LE(pcm, base + 2) else session.lastSampleL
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

    private fun buildPlcDecayFrame(channels: Int, startL: Short, startR: Short, byteLen: Int): ByteArray {
        val frameBytes = channels * 2
        val frames = maxOf(1, byteLen / frameBytes)
        val out = ByteArray(frames * frameBytes)
        val decayFrames = min(frames, 48)
        for (i in 0 until decayFrames) {
            val scale = (1.0f - (i.toFloat() / decayFrames.toFloat())) * 0.7f
            val l = (startL * scale).toInt().coerceIn(-32768, 32767).toShort()
            val pos = i * frameBytes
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
        bufferMs: Int,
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

        val targetBytes = (sampleRate * channels * 2 * bufferMs) / 1000
        val bufSize = maxOf(minBuf * 2, targetBytes)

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
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        }.getOrNull()
    }

    fun stop() {
        localUdpPort = 0
        val sess = activeSession
        activeSession = null
        sess?.close()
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
