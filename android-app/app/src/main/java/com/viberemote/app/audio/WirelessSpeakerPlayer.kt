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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.sqrt

private data class DecodedSpeakerChunk(
    val channels: Int,
    val seq: Int,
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

    private val queue = LinkedBlockingQueue<DecodedSpeakerChunk>(64)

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
    private var lastSeq: Long = -1L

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
        lastSeq = -1L
        queue.clear()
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
                        onLevel(0f)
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

        // Dedicated low-latency AudioTrack consumer thread
        playbackJob = scope.launch(Dispatchers.IO) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            var currentRate = 0
            var currentChannels = 0
            var levelTick = 0

            while (isActive && isPlaying) {
                val chunk = try {
                    queue.poll(250, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }
                if (chunk == null) {
                    onLevel(0f)
                    continue
                }

                // Trim oldest packets if Wi-Fi bursts accumulate more than ~3x target latency
                val maxQueuedPackets = maxOf(6, (targetBufferMs / 5) * 2)
                while (queue.size > maxQueuedPackets) {
                    queue.poll()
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
                    runCatching { created.play() }
                }

                val track = audioTrack ?: continue
                if (isMuted) {
                    onLevel(0f)
                    continue
                }
                runCatching {
                    track.write(chunk.pcm16, 0, chunk.pcm16.size, AudioTrack.WRITE_BLOCKING)
                }
                levelTick += 1
                if (levelTick >= 4) {
                    levelTick = 0
                    onLevel(computeNormalizedLevel(chunk.pcm16))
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

        val prev = lastSeq
        if (prev >= 0L) {
            val diff = (seq - prev) and 0xFFFFFFFFL
            if (diff == 0L || diff > 0x80000000L) {
                return // Drop duplicate or stale out-of-order packet
            }
        }
        lastSeq = seq

        val payloadLen = length - 12
        if (payloadLen < channels * 2) return
        val pcm = buf.copyOfRange(12, length)
        val item = DecodedSpeakerChunk(channels, seq.toInt(), sampleRate, pcm)
        if (!queue.offer(item)) {
            queue.poll()
            queue.offer(item)
        }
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
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
                .takeIf { it.state == AudioTrack.STATE_INITIALIZED }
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
        playbackJob?.cancel()
        playbackJob = null
        queue.clear()
        releaseAudioTrack()
        levelCallback?.invoke(0f)
    }

    private fun computeNormalizedLevel(pcm16: ByteArray): Float {
        val sampleCount = pcm16.size / 2
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < pcm16.size) {
            val lo = pcm16[i].toInt() and 0xFF
            val hi = pcm16[i + 1].toInt() shl 8
            val sample = (hi or lo).toShort().toDouble() / 32768.0
            sumSq += sample * sample
            i += 2
        }
        val rms = sqrt(sumSq / sampleCount)
        if (rms <= 1e-6) return 0f
        val db = 20.0 * log10(rms)
        return ((db + 60.0) / 60.0).coerceIn(0.0, 1.0).toFloat()
    }
}
