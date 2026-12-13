package com.viberemote.app.network

import com.viberemote.app.model.ConnectionConfig
import com.viberemote.app.model.DiscoveredHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
}

data class VirtualMicDevice(
    val id: Int,
    val name: String,
    val hostapi: String,
    val defaultSampleRate: Int,
    val isVirtualCable: Boolean,
)

data class VirtualMicStatus(
    val active: Boolean = false,
    val muted: Boolean = false,
    val epoch: Int = 0,
    val transport: String = "udp",
    val vbCableInstalled: Boolean = false,
    val deviceName: String = "",
    val deviceIsVirtualCable: Boolean = false,
    val sampleRate: Int = 48000,
    val gain: Float = 1.0f,
    val noiseGateEnabled: Boolean = false,
    val noiseGateDb: Float = -45f,
    val jitterBufferMs: Int = 40,
    val remoteLevel: Float = 0f,
    val bufferMs: Float = 0f,
    val packetsReceived: Int = 0,
    val packetsDropped: Int = 0,
    val underruns: Int = 0,
    val error: String? = null,
    val devices: List<VirtualMicDevice> = emptyList(),
)

data class WirelessSpeakerDevice(
    val id: Int,
    val name: String,
    val defaultSampleRate: Int,
    val maxInputChannels: Int,
    val isDefault: Boolean,
)

data class WirelessSpeakerStatus(
    val active: Boolean = false,
    val muted: Boolean = false,
    val epoch: Int = 0,
    val transport: String = "udp",
    val loopbackAvailable: Boolean = false,
    val deviceName: String = "",
    val sampleRate: Int = 48000,
    val channels: Int = 2,
    val volume: Float = 1.0f,
    val remoteLevel: Float = 0f,
    val packetsSent: Int = 0,
    val noSignalWarning: Boolean = false,
    val switchedDefaultOutput: Boolean = false,
    val error: String? = null,
    val devices: List<WirelessSpeakerDevice> = emptyList(),
)

data class ServerStatus(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val asrReady: Boolean = false,
    val asrError: String? = null,
    val llmPolishAvailable: Boolean = false,
    val voiceState: String = "idle", // idle, recording, transcribing, error
    val statusMessage: String = "未连接电脑",
    val partialTranscript: String = "",
    val lastTranscript: String = "",
    val lastLatencyMs: Int = 0,
    val history: List<String> = emptyList(),
    val virtualMic: VirtualMicStatus = VirtualMicStatus(),
    val wirelessSpeaker: WirelessSpeakerStatus = WirelessSpeakerStatus(),
)

class RemoteClient(
    private val scope: CoroutineScope,
    private val onTranscriptPasted: (String) -> Unit,
    private val onEditTranscript: (String) -> Unit,
    private val onVoiceIdle: () -> Unit,
    private val onServerError: (String) -> Unit,
    private val onSpeakerBinaryPacket: (ByteArray) -> Unit = {},
    private val onRemoteAudioCommand: (action: String, deviceName: String) -> Unit = { _, _ -> },
) {
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val _status = MutableStateFlow(ServerStatus())
    val status: StateFlow<ServerStatus> = _status.asStateFlow()

    @Volatile
    private var activeConfig: ConnectionConfig? = null

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null

    @Volatile
    private var micUdpSocket: DatagramSocket? = null

    @Volatile
    private var cachedUdpAddress: InetAddress? = null

    @Volatile
    private var manualDisconnect: Boolean = false

    private val connectionEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null

    fun connect(config: ConnectionConfig) {
        if (!config.isValid) {
            _status.value = _status.value.copy(
                connectionState = ConnectionState.DISCONNECTED,
                statusMessage = "请先扫码或配置电脑 IP 与配对码",
            )
            return
        }
        manualDisconnect = false
        activeConfig = config
        cachedUdpAddress = null
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        closeSocketsOnly()

        scope.launch(Dispatchers.IO) {
            cachedUdpAddress = runCatching { InetAddress.getByName(config.host) }.getOrNull()
            udpSocket = runCatching { DatagramSocket() }.getOrNull()
            micUdpSocket = runCatching { DatagramSocket() }.getOrNull()
        }

        openWebSocket(config)
    }

    fun disconnect() {
        manualDisconnect = true
        connectionEpoch.incrementAndGet()
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        closeSocketsOnly()
        cachedUdpAddress = null
        _status.value = _status.value.copy(
            connectionState = ConnectionState.DISCONNECTED,
            voiceState = "idle",
            statusMessage = "已手动断开",
        )
    }

    private fun closeSocketsOnly() {
        webSocket?.close(1000, "reconnect")
        webSocket = null
        udpSocket?.close()
        udpSocket = null
        micUdpSocket?.close()
        micUdpSocket = null
    }

    private fun openWebSocket(config: ConnectionConfig) {
        val myEpoch = connectionEpoch.incrementAndGet()
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        webSocket?.close(1000, "superseded")
        webSocket = null

        _status.value = _status.value.copy(
            connectionState = ConnectionState.CONNECTING,
            statusMessage = "正在连接 ${config.host}:${config.wsPort}...",
        )

        val request = Request.Builder().url(config.wsUrl()).build()
        webSocket = okHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (connectionEpoch.get() != myEpoch) {
                    webSocket.close(1000, "stale")
                    return
                }
                _status.value = _status.value.copy(
                    connectionState = ConnectionState.CONNECTED,
                    statusMessage = "已连接 ${config.host}",
                )
                startHeartbeat(myEpoch)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (connectionEpoch.get() != myEpoch) return
                handleServerJson(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (connectionEpoch.get() != myEpoch) return
                onSpeakerBinaryPacket(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (connectionEpoch.get() != myEpoch) return
                heartbeatJob?.cancel()
                val badToken = code == 4001
                val errMsg = if (badToken) "配对码 Token 错误，请重新扫码" else "连接已断开"
                _status.value = _status.value.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    voiceState = "idle",
                    statusMessage = errMsg,
                )
                if (!manualDisconnect && !badToken) {
                    scheduleReconnect(myEpoch)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (connectionEpoch.get() != myEpoch) return
                heartbeatJob?.cancel()
                val httpCode = response?.code ?: 0
                val badToken = httpCode == 401 || httpCode == 403
                _status.value = _status.value.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    voiceState = "idle",
                    statusMessage = if (badToken) "配对码错误，请重新扫码" else "连接失败，重试中...",
                )
                if (!manualDisconnect && !badToken) {
                    scheduleReconnect(myEpoch)
                }
            }
        })
    }

    private fun startHeartbeat(expectedEpoch: Long) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive && connectionEpoch.get() == expectedEpoch) {
                delay(8000)
                if (connectionEpoch.get() == expectedEpoch) {
                    sendJson(JSONObject().put("type", "ping"))
                }
            }
        }
    }

    private fun scheduleReconnect(expectedEpoch: Long) {
        reconnectJob?.cancel()
        val cfg = activeConfig ?: return
        reconnectJob = scope.launch(Dispatchers.IO) {
            delay(2000)
            if (!manualDisconnect && connectionEpoch.get() == expectedEpoch) {
                openWebSocket(cfg)
            }
        }
    }

    private fun handleServerJson(raw: String) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "hello" -> {
                val asrReady = obj.optBoolean("asr_ready", false)
                val asrErr = obj.optString("asr_error").takeIf { it.isNotBlank() && it != "null" }
                val llmEnabled = obj.optBoolean("llm_polish_enabled", false)
                val vmicObj = obj.optJSONObject("virtual_mic")
                val vmicStatus = if (vmicObj != null) {
                    parseVirtualMicStatus(vmicObj, _status.value.virtualMic)
                } else {
                    _status.value.virtualMic
                }
                val spkObj = obj.optJSONObject("wireless_speaker")
                val spkStatus = if (spkObj != null) {
                    parseWirelessSpeakerStatus(spkObj, _status.value.wirelessSpeaker)
                } else {
                    _status.value.wirelessSpeaker
                }
                _status.value = _status.value.copy(
                    asrReady = asrReady,
                    asrError = asrErr,
                    llmPolishAvailable = llmEnabled,
                    virtualMic = vmicStatus,
                    wirelessSpeaker = spkStatus,
                    statusMessage = if (asrReady) "已连接 · SenseVoice 就绪" else "已连接 · 模型加载中...",
                )
            }

            "speaker_status" -> {
                val updatedSpk = parseWirelessSpeakerStatus(obj, _status.value.wirelessSpeaker)
                _status.value = _status.value.copy(wirelessSpeaker = updatedSpk)
                val spkErr = updatedSpk.error
                if (!spkErr.isNullOrBlank()) {
                    onServerError(spkErr)
                }
            }

            "speaker_telemetry" -> {
                val prev = _status.value.wirelessSpeaker
                _status.value = _status.value.copy(
                    wirelessSpeaker = prev.copy(
                        remoteLevel = obj.optDouble("level", prev.remoteLevel.toDouble()).toFloat(),
                        packetsSent = obj.optInt("packets_sent", prev.packetsSent),
                        muted = obj.optBoolean("muted", prev.muted),
                        noSignalWarning = obj.optBoolean("no_signal_warning", prev.noSignalWarning),
                    )
                )
            }

            "remote_audio_command" -> {
                val action = obj.optString("action", "")
                val devName = obj.optString("device_name", "")
                if (action.isNotBlank()) {
                    onRemoteAudioCommand(action, devName)
                }
            }

            "mic_status" -> {
                val updatedMic = parseVirtualMicStatus(obj, _status.value.virtualMic)
                _status.value = _status.value.copy(virtualMic = updatedMic)
                val micErr = updatedMic.error
                if (!micErr.isNullOrBlank()) {
                    onServerError(micErr)
                }
            }

            "mic_telemetry" -> {
                val prev = _status.value.virtualMic
                _status.value = _status.value.copy(
                    virtualMic = prev.copy(
                        remoteLevel = obj.optDouble("level", prev.remoteLevel.toDouble()).toFloat(),
                        bufferMs = obj.optDouble("buffer_ms", prev.bufferMs.toDouble()).toFloat(),
                        packetsReceived = obj.optInt("packets_received", prev.packetsReceived),
                        packetsDropped = obj.optInt("packets_dropped", prev.packetsDropped),
                        underruns = obj.optInt("underruns", prev.underruns),
                        muted = obj.optBoolean("muted", prev.muted),
                    )
                )
            }

            "pong" -> {
                val asrReady = obj.optBoolean("asr_ready", _status.value.asrReady)
                if (asrReady != _status.value.asrReady) {
                    _status.value = _status.value.copy(
                        asrReady = asrReady,
                        statusMessage = if (asrReady) "已连接 · SenseVoice 就绪" else _status.value.statusMessage,
                    )
                }
            }

            "partial_transcript" -> {
                val preview = obj.optString("text", "")
                if (preview.isNotBlank()) {
                    _status.value = _status.value.copy(partialTranscript = preview)
                }
            }

            "status" -> {
                val state = obj.optString("state", "idle")
                val msg = obj.optString("message", "")
                _status.value = _status.value.copy(
                    voiceState = state,
                    partialTranscript = if (state == "idle" || state == "error") "" else _status.value.partialTranscript,
                    statusMessage = msg.ifBlank { _status.value.statusMessage },
                )
                if (state == "error") {
                    onServerError(msg)
                } else if (state == "idle") {
                    onVoiceIdle()
                }
            }

            "transcript" -> {
                val mode = obj.optString("mode", "send")
                val finalText = obj.optString("final_text", "")
                val latency = obj.optInt("latency_ms", 0)
                val updatedHistory = if (finalText.isNotBlank()) {
                    (listOf(finalText) + _status.value.history.filterNot { it == finalText }).take(10)
                } else {
                    _status.value.history
                }
                if (mode == "edit") {
                    _status.value = _status.value.copy(
                        voiceState = "idle",
                        partialTranscript = "",
                        lastLatencyMs = latency,
                        history = updatedHistory,
                        statusMessage = "已识别，请编辑后发送",
                    )
                    if (finalText.isNotBlank()) {
                        onEditTranscript(finalText)
                    }
                } else {
                    _status.value = _status.value.copy(
                        voiceState = "idle",
                        partialTranscript = "",
                        lastTranscript = finalText,
                        lastLatencyMs = latency,
                        history = updatedHistory,
                        statusMessage = if (latency > 0) "已上屏 (${latency}ms)" else "已上屏",
                    )
                    if (finalText.isNotBlank()) {
                        onTranscriptPasted(finalText)
                    }
                }
            }
        }
    }

    private fun parseVirtualMicStatus(obj: JSONObject, fallback: VirtualMicStatus): VirtualMicStatus {
        val devArray = obj.optJSONArray("devices")
        val devices = if (devArray != null) {
            buildList {
                for (i in 0 until devArray.length()) {
                    val d = devArray.optJSONObject(i) ?: continue
                    add(
                        VirtualMicDevice(
                            id = d.optInt("id", i),
                            name = d.optString("name", ""),
                            hostapi = d.optString("hostapi", ""),
                            defaultSampleRate = d.optInt("default_samplerate", 48000),
                            isVirtualCable = d.optBoolean("is_virtual_cable", false),
                        )
                    )
                }
            }
        } else {
            fallback.devices
        }
        val errRaw = obj.optString("error", "")
        val err = errRaw.takeIf { it.isNotBlank() && it != "null" }
        return VirtualMicStatus(
            active = obj.optBoolean("active", fallback.active),
            muted = obj.optBoolean("muted", fallback.muted),
            epoch = obj.optInt("epoch", fallback.epoch),
            transport = obj.optString("transport", fallback.transport),
            vbCableInstalled = obj.optBoolean("vb_cable_installed", fallback.vbCableInstalled),
            deviceName = obj.optString("device_name", fallback.deviceName),
            deviceIsVirtualCable = obj.optBoolean("device_is_virtual_cable", fallback.deviceIsVirtualCable),
            sampleRate = obj.optInt("sample_rate", fallback.sampleRate),
            gain = obj.optDouble("gain", fallback.gain.toDouble()).toFloat(),
            noiseGateEnabled = obj.optBoolean("noise_gate_enabled", fallback.noiseGateEnabled),
            noiseGateDb = obj.optDouble("noise_gate_db", fallback.noiseGateDb.toDouble()).toFloat(),
            jitterBufferMs = obj.optInt("jitter_buffer_ms", fallback.jitterBufferMs),
            remoteLevel = obj.optDouble("level", fallback.remoteLevel.toDouble()).toFloat(),
            bufferMs = obj.optDouble("buffer_ms", fallback.bufferMs.toDouble()).toFloat(),
            packetsReceived = obj.optInt("packets_received", fallback.packetsReceived),
            packetsDropped = obj.optInt("packets_dropped", fallback.packetsDropped),
            underruns = obj.optInt("underruns", fallback.underruns),
            error = err,
            devices = devices,
        )
    }

    private fun parseWirelessSpeakerStatus(
        obj: JSONObject,
        fallback: WirelessSpeakerStatus,
    ): WirelessSpeakerStatus {
        val devArray = obj.optJSONArray("devices")
        val devices = if (devArray != null) {
            buildList {
                for (i in 0 until devArray.length()) {
                    val d = devArray.optJSONObject(i) ?: continue
                    add(
                        WirelessSpeakerDevice(
                            id = d.optInt("id", i),
                            name = d.optString("name", ""),
                            defaultSampleRate = d.optInt("default_samplerate", 48000),
                            maxInputChannels = d.optInt("max_input_channels", 2),
                            isDefault = d.optBoolean("is_default", false),
                        )
                    )
                }
            }
        } else {
            fallback.devices
        }
        val errRaw = obj.optString("error", "")
        val err = errRaw.takeIf { it.isNotBlank() && it != "null" }
        return WirelessSpeakerStatus(
            active = obj.optBoolean("active", fallback.active),
            muted = obj.optBoolean("muted", fallback.muted),
            epoch = obj.optInt("epoch", fallback.epoch),
            transport = obj.optString("transport", fallback.transport),
            loopbackAvailable = obj.optBoolean("loopback_available", fallback.loopbackAvailable),
            deviceName = obj.optString("device_name", fallback.deviceName),
            sampleRate = obj.optInt("sample_rate", fallback.sampleRate),
            channels = obj.optInt("channels", fallback.channels),
            volume = obj.optDouble("volume", fallback.volume.toDouble()).toFloat(),
            remoteLevel = obj.optDouble("level", fallback.remoteLevel.toDouble()).toFloat(),
            packetsSent = obj.optInt("packets_sent", fallback.packetsSent),
            noSignalWarning = obj.optBoolean("no_signal_warning", fallback.noSignalWarning),
            switchedDefaultOutput = obj.optBoolean("switched_default_output", fallback.switchedDefaultOutput),
            error = err,
            devices = devices,
        )
    }

    fun sendSpeakerStart(
        transport: String,
        udpPort: Int = 0,
        channels: Int = 2,
        deviceName: String = "",
        volume: Float = 1.0f,
        muted: Boolean = false,
    ) {
        val obj = JSONObject()
            .put("type", "speaker_start")
            .put("transport", transport)
            .put("channels", channels)
            .put("volume", volume.toDouble())
            .put("muted", muted)
        if (udpPort in 1..65535) {
            obj.put("udp_port", udpPort)
        }
        if (deviceName.isNotBlank()) {
            obj.put("device_name", deviceName)
        }
        sendJson(obj)
    }

    fun sendSpeakerStop() {
        sendJson(JSONObject().put("type", "speaker_stop"))
    }

    fun sendSpeakerConfig(
        muted: Boolean? = null,
        volume: Float? = null,
        channels: Int? = null,
        deviceName: String? = null,
    ) {
        val obj = JSONObject().put("type", "speaker_config")
        if (muted != null) obj.put("muted", muted)
        if (volume != null) obj.put("volume", volume.toDouble())
        if (channels != null) obj.put("channels", channels)
        if (deviceName != null) obj.put("device_name", deviceName)
        sendJson(obj)
    }

    fun requestSpeakerDevices() {
        sendJson(JSONObject().put("type", "speaker_devices"))
    }

    fun sendMicStart(
        sampleRate: Int,
        transport: String,
        deviceName: String = "",
        gain: Float = 1.0f,
        muted: Boolean = false,
        noiseGateEnabled: Boolean = false,
        noiseGateDb: Float = -45f,
        jitterBufferMs: Int = 40,
    ) {
        val obj = JSONObject()
            .put("type", "mic_start")
            .put("sample_rate", sampleRate)
            .put("transport", transport)
            .put("gain", gain.toDouble())
            .put("muted", muted)
            .put("noise_gate_enabled", noiseGateEnabled)
            .put("noise_gate_db", noiseGateDb.toDouble())
            .put("jitter_buffer_ms", jitterBufferMs)
        if (deviceName.isNotBlank()) {
            obj.put("device_name", deviceName)
        }
        sendJson(obj)
    }

    fun sendMicStop() {
        sendJson(JSONObject().put("type", "mic_stop"))
    }

    fun sendMicConfig(
        muted: Boolean? = null,
        gain: Float? = null,
        noiseGateEnabled: Boolean? = null,
        noiseGateDb: Float? = null,
        jitterBufferMs: Int? = null,
        deviceName: String? = null,
    ) {
        val obj = JSONObject().put("type", "mic_config")
        if (muted != null) obj.put("muted", muted)
        if (gain != null) obj.put("gain", gain.toDouble())
        if (noiseGateEnabled != null) obj.put("noise_gate_enabled", noiseGateEnabled)
        if (noiseGateDb != null) obj.put("noise_gate_db", noiseGateDb.toDouble())
        if (jitterBufferMs != null) obj.put("jitter_buffer_ms", jitterBufferMs)
        if (deviceName != null) obj.put("device_name", deviceName)
        sendJson(obj)
    }

    fun requestMicDevices() {
        sendJson(JSONObject().put("type", "mic_devices"))
    }

    fun sendMicWsChunk(pcmBytes: ByteArray) {
        webSocket?.send(pcmBytes.toByteString(0, pcmBytes.size))
    }

    /**
     * Blocking send intended to run directly on the dedicated IO audio-capture thread
     * for minimal latency (100 packets/sec @ 10ms frame size).
     */
    fun sendUdpMicFrameDirect(pcmBytes: ByteArray, sampleRate: Int, seq: Int) {
        // Privacy guard: NEVER send raw microphone PCM over UDP when disconnected from PC!
        if (_status.value.connectionState != ConnectionState.CONNECTED) return
        val cfg = activeConfig ?: return
        var addr = cachedUdpAddress
        if (addr == null) {
            addr = runCatching { InetAddress.getByName(cfg.host) }.getOrNull() ?: return
            cachedUdpAddress = addr
        }
        var sock = micUdpSocket
        if (sock == null || sock.isClosed) {
            sock = runCatching { DatagramSocket() }.getOrNull() ?: return
            micUdpSocket = sock
        }
        val tokenBytes = cfg.token.toByteArray(Charsets.UTF_8)
        if (tokenBytes.isEmpty() || tokenBytes.size > 64) return
        val packetBytes = ByteBuffer
            .allocate(4 + tokenBytes.size + 8 + pcmBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put('V'.code.toByte())
            .put('M'.code.toByte())
            .put(1.toByte())
            .put(tokenBytes.size.toByte())
            .put(tokenBytes)
            .putInt(seq)
            .putInt(sampleRate)
            .put(pcmBytes)
            .array()

        runCatching {
            sock.send(DatagramPacket(packetBytes, packetBytes.size, addr, cfg.udpPort))
        }.onFailure {
            runCatching { sock.close() }
            micUdpSocket = runCatching { DatagramSocket() }.getOrNull()
        }
    }

    fun sendMouseMove(dx: Float, dy: Float) {
        val cfg = activeConfig ?: return
        if (dx == 0f && dy == 0f) return
        val payload = String.format(Locale.US, "M|%s|%.2f|%.2f", cfg.token, dx, dy)
        sendUdpOrFallback(payload) {
            sendJson(JSONObject().put("type", "move").put("dx", dx.toDouble()).put("dy", dy.toDouble()))
        }
    }

    fun sendScroll(dx: Float, dy: Float) {
        val cfg = activeConfig ?: return
        if (dx == 0f && dy == 0f) return
        val payload = String.format(Locale.US, "W|%s|%.2f|%.2f", cfg.token, dx, dy)
        sendUdpOrFallback(payload) {
            sendJson(JSONObject().put("type", "scroll").put("dx", dx.toDouble()).put("dy", dy.toDouble()))
        }
    }

    fun ensureAlive() {
        val cfg = activeConfig ?: return
        if (manualDisconnect || !cfg.isValid) return
        scope.launch(Dispatchers.IO) {
            if (udpSocket == null || udpSocket?.isClosed == true) {
                cachedUdpAddress = runCatching { InetAddress.getByName(cfg.host) }.getOrNull()
                udpSocket = runCatching { DatagramSocket() }.getOrNull()
            }
        }
        if (_status.value.connectionState == ConnectionState.DISCONNECTED) {
            openWebSocket(cfg)
        }
    }

    private fun sendUdpOrFallback(payload: String, fallback: () -> Unit) {
        val cfg = activeConfig ?: return
        val sock = udpSocket
        val addr = cachedUdpAddress
        if (sock == null || addr == null || sock.isClosed) {
            fallback()
            scope.launch(Dispatchers.IO) {
                cachedUdpAddress = runCatching { InetAddress.getByName(cfg.host) }.getOrNull()
                udpSocket = runCatching { DatagramSocket() }.getOrNull()
            }
            return
        }
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val bytes = payload.toByteArray(Charsets.UTF_8)
                sock.send(DatagramPacket(bytes, bytes.size, addr, cfg.udpPort))
            }
            if (result.isFailure) {
                runCatching { sock.close() }
                udpSocket = runCatching { DatagramSocket() }.getOrNull()
                fallback()
            }
        }
    }

    fun sendClick(button: String = "left", action: String = "click") {
        sendJson(JSONObject().put("type", "click").put("button", button).put("action", action))
    }

    fun sendKeys(keys: List<String>) {
        val arr = JSONArray()
        keys.forEach { arr.put(it) }
        sendJson(JSONObject().put("type", "key").put("keys", arr))
    }

    fun sendText(text: String, autoEnter: Boolean) {
        if (text.isBlank()) return
        sendJson(JSONObject().put("type", "text").put("text", text).put("auto_enter", autoEnter))
    }

    fun sendAudioStart(sampleRate: Int = 16000, autoEnter: Boolean, polish: Boolean) {
        _status.value = _status.value.copy(partialTranscript = "")
        sendJson(
            JSONObject()
                .put("type", "audio_start")
                .put("sample_rate", sampleRate)
                .put("auto_enter", autoEnter)
                .put("polish", polish)
        )
    }

    fun sendAudioChunk(pcmBytes: ByteArray) {
        webSocket?.send(pcmBytes.toByteString(0, pcmBytes.size))
    }

    fun sendAudioEnd(mode: String = "send") {
        sendJson(JSONObject().put("type", "audio_end").put("mode", mode))
    }

    fun sendAudioCancel() {
        _status.value = _status.value.copy(partialTranscript = "", voiceState = "idle")
        sendJson(JSONObject().put("type", "audio_cancel"))
    }

    private fun sendJson(obj: JSONObject) {
        webSocket?.send(obj.toString())
    }

    suspend fun discoverLanServers(udpPort: Int = 8766, timeoutMs: Int = 1200): List<DiscoveredHost> =
        withContext(Dispatchers.IO) {
            val found = linkedMapOf<String, DiscoveredHost>()
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket()
                sock.broadcast = true
                sock.soTimeout = 350
                val probe = "DISCOVER".toByteArray(Charsets.UTF_8)
                val broadcastAddr = InetAddress.getByName("255.255.255.255")
                sock.send(DatagramPacket(probe, probe.size, broadcastAddr, udpPort))

                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(256)
                while (System.currentTimeMillis() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                        val reply = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                        val parts = reply.split("|")
                        if (parts.size >= 4 && parts[0] == "VIBEREMOTE") {
                            val ip = pkt.address.hostAddress ?: continue
                            val wsPort = parts[1].toIntOrNull() ?: 8765
                            val uPort = parts[2].toIntOrNull() ?: udpPort
                            val hostname = parts[3]
                            found[ip] = DiscoveredHost(ip, wsPort, uPort, hostname)
                        }
                    } catch (_: SocketTimeoutException) {
                        // continue until deadline
                    }
                }
            } catch (_: Exception) {
                // ignore network error
            } finally {
                sock?.close()
            }
            found.values.toList()
        }
}
