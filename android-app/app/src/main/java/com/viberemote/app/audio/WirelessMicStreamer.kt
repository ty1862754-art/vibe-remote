package com.viberemote.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import com.viberemote.app.model.MicAudioProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.log10
import kotlin.math.sqrt

class WirelessMicStreamer(
    private val scope: CoroutineScope,
) {
    private var recorder: AudioRecord? = null
    private var readJob: Job? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    @Volatile
    var isStreaming: Boolean = false
        private set

    @Volatile
    var isMuted: Boolean = false

    @Volatile
    var activeSampleRate: Int = 48000
        private set

    @SuppressLint("MissingPermission")
    fun start(
        profile: MicAudioProfile,
        onFrame: (pcmBytes: ByteArray, sampleRate: Int, seq: Int) -> Unit,
        onLevel: (Float) -> Unit,
        onError: (String) -> Unit,
    ): Int? {
        if (isStreaming) return activeSampleRate

        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT

        val candidateRates = listOf(48000, 44100, 16000)
        var initializedRecorder: AudioRecord? = null
        var chosenRate = 48000

        for (sr in candidateRates) {
            val minBuf = AudioRecord.getMinBufferSize(sr, channelConfig, audioFormat)
            if (minBuf <= 0) continue
            val frameBytes = (sr / 100) * 2 // 10ms mono PCM16
            val bufSize = maxOf(minBuf * 2, frameBytes * 8)
            val rec = createRecorder(profile, sr, channelConfig, audioFormat, bufSize)
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                initializedRecorder = rec
                chosenRate = sr
                break
            }
            rec?.release()
        }

        val audioRecord = initializedRecorder
        if (audioRecord == null) {
            onError("无线麦克风初始化失败，请检查录音权限或占用情况")
            return null
        }

        attachEffects(audioRecord.audioSessionId, profile)

        recorder = audioRecord
        activeSampleRate = chosenRate
        isStreaming = true

        runCatching { audioRecord.startRecording() }.onFailure {
            stop()
            onError("启动无线麦克风失败: ${it.message}")
            return null
        }

        // 10ms PCM16 mono frame: 960 bytes @ 48kHz -> fits in a single UDP datagram with zero fragmentation
        val frameBytes = (chosenRate / 100) * 2
        readJob = scope.launch(Dispatchers.IO) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val buf = ByteArray(frameBytes)
            val silence = ByteArray(frameBytes)
            var seq = 0
            var levelCounter = 0

            while (isActive && isStreaming) {
                val readBytes = audioRecord.read(buf, 0, buf.size)
                if (readBytes > 0) {
                    seq += 1
                    if (isMuted) {
                        val silentFrame = if (readBytes == silence.size) silence else ByteArray(readBytes)
                        onFrame(silentFrame, chosenRate, seq)
                        levelCounter += 1
                        if (levelCounter >= 4) {
                            levelCounter = 0
                            onLevel(0f)
                        }
                    } else {
                        val payload = if (readBytes == buf.size) buf.copyOf() else buf.copyOf(readBytes)
                        onFrame(payload, chosenRate, seq)
                        levelCounter += 1
                        if (levelCounter >= 4) {
                            levelCounter = 0
                            onLevel(computeNormalizedLevel(payload))
                        }
                    }
                } else if (readBytes < 0) {
                    break
                }
            }
            onLevel(0f)
        }

        return chosenRate
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(
        profile: MicAudioProfile,
        sampleRate: Int,
        channelConfig: Int,
        audioFormat: Int,
        bufferSize: Int,
    ): AudioRecord? {
        val sources = when (profile) {
            MicAudioProfile.VOICE_CLEAN -> listOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
            )
            MicAudioProfile.RAW_STUDIO -> listOf(
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.MIC,
            )
        }

        for (src in sources) {
            val candidate = runCatching {
                AudioRecord(src, sampleRate, channelConfig, audioFormat, bufferSize)
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                return candidate
            }
            candidate?.release()
        }
        return null
    }

    private fun attachEffects(audioSessionId: Int, profile: MicAudioProfile) {
        releaseEffects()
        if (profile != MicAudioProfile.VOICE_CLEAN) return
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
            }
        }
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true }
            }
        }
    }

    private fun releaseEffects() {
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
    }

    fun stop() {
        isStreaming = false
        readJob?.cancel()
        readJob = null
        releaseEffects()
        recorder?.let { rec ->
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        recorder = null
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
