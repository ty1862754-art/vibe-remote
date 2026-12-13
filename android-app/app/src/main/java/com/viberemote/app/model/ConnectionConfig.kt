package com.viberemote.app.model

import android.content.Context
import android.net.Uri

enum class WirelessAudioRole(val label: String, val shortLabel: String, val desc: String) {
    MIC_ONLY("无线麦克风", "🎙 麦克风", "将手机/平板麦克风作为电脑输入（经 VB-Cable 虚拟声卡）"),
    SPEAKER_ONLY("无线音响", "🔊 音响", "将手机/平板作为电脑无线音响实时播放（免装虚拟声卡）"),
    DUPLEX("双向耳麦", "🎧 麦+音响", "同时开启无线麦克风与无线音响（建议佩戴耳机或调低外放防回声）"),
}

enum class MicScreenOffPolicy(val label: String, val shortLabel: String, val desc: String) {
    KEEP_LIVE("息屏保持运行", "息屏保持", "锁屏或切换其他应用时继续保持麦克风/音响工作"),
    AUTO_MUTE("息屏自动静音", "息屏静音", "息屏时自动静音，亮屏后自动恢复"),
    AUTO_STOP("息屏自动停止", "息屏停止", "息屏时自动关闭无线音频以节省电量"),
}

enum class MicAudioProfile(val label: String, val desc: String) {
    VOICE_CLEAN("人声降噪", "通话降噪与回声消除（推荐会议/语音）"),
    RAW_STUDIO("原始原声", "保留原始声音细节（适合录音/唱歌）"),
}

enum class MicTransportMode(val wireValue: String, val label: String) {
    UDP("udp", "UDP 低延迟"),
    WS("ws", "WS 稳定"),
}

data class ConnectionConfig(
    val host: String = "",
    val wsPort: Int = 8765,
    val udpPort: Int = 8766,
    val token: String = "",
    val sensitivity: Float = 1.6f,
    val naturalScroll: Boolean = true,
    val autoEnter: Boolean = true,
    val llmPolish: Boolean = false,
    val volumeKeyBlindMode: Boolean = false,
    val volumeUpAction: VolumeUpAction = VolumeUpAction.ENTER,
    val githubToken: String = "",
    val audioRole: WirelessAudioRole = WirelessAudioRole.MIC_ONLY,
    val micGain: Float = 1.0f,
    val micNoiseGateEnabled: Boolean = false,
    val micNoiseGateDb: Float = -45f,
    val micJitterBufferMs: Int = 40,
    val micAudioProfile: MicAudioProfile = MicAudioProfile.VOICE_CLEAN,
    val micTransport: MicTransportMode = MicTransportMode.UDP,
    val micScreenOffPolicy: MicScreenOffPolicy = MicScreenOffPolicy.KEEP_LIVE,
    val preferredMicDevice: String = "",
    val speakerVolume: Float = 1.0f,
    val speakerChannels: Int = 2,
    val speakerBufferMs: Int = 80,
    val preferredSpeakerDevice: String = "",
) {
    val isValid: Boolean
        get() = host.isNotBlank() && wsPort in 1..65535 && udpPort in 1..65535 && token.isNotBlank()

    fun wsUrl(): String = "ws://$host:$wsPort/ws?token=${Uri.encode(token)}"

    companion object {
        fun fromQrUri(raw: String): ConnectionConfig? {
            val uri = runCatching { Uri.parse(raw.trim()) }.getOrNull() ?: return null
            if (uri.scheme != "viberemote" || uri.host != "connect") return null
            val host = uri.getQueryParameter("host")?.trim().orEmpty()
            val wsPort = uri.getQueryParameter("port")?.toIntOrNull() ?: 8765
            val udpPort = uri.getQueryParameter("udp")?.toIntOrNull() ?: 8766
            val token = uri.getQueryParameter("token")?.trim().orEmpty()
            if (host.isBlank() || token.isBlank()) return null
            return ConnectionConfig(
                host = host,
                wsPort = wsPort,
                udpPort = udpPort,
                token = token,
            )
        }
    }
}

enum class VolumeUpAction(val label: String, val keys: List<String>) {
    ENTER("Enter 发送", listOf("enter")),
    WIN_TAB("Win+Tab 任务视图", listOf("win", "tab")),
    UNDO("Ctrl+Z 撤销", listOf("ctrl", "z")),
    TAB("Tab 补全", listOf("tab")),
    ESC("Esc 取消", listOf("esc")),
}

data class DiscoveredHost(
    val host: String,
    val wsPort: Int,
    val udpPort: Int,
    val hostname: String,
)

class ConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("viberemote_prefs", Context.MODE_PRIVATE)

    fun load(): ConnectionConfig {
        // One-time v1.0.0 migration: restore native hardware volume keys & smooth 80ms speaker buffer
        val schemaVer = prefs.getInt("prefs_schema_version", 1)
        if (schemaVer < 2) {
            val oldSpkBuf = prefs.getInt("speaker_buffer_ms", 80)
            prefs.edit()
                .putBoolean("volume_blind", false)
                .putInt("speaker_buffer_ms", if (oldSpkBuf < 60) 80 else oldSpkBuf)
                .putInt("prefs_schema_version", 2)
                .apply()
        }

        val actionName = prefs.getString("volume_up_action", VolumeUpAction.ENTER.name)
        val action = VolumeUpAction.entries.firstOrNull { it.name == actionName } ?: VolumeUpAction.ENTER

        val roleName = prefs.getString("audio_role", WirelessAudioRole.MIC_ONLY.name)
        val role = WirelessAudioRole.entries.firstOrNull { it.name == roleName } ?: WirelessAudioRole.MIC_ONLY

        val profileName = prefs.getString("mic_audio_profile", MicAudioProfile.VOICE_CLEAN.name)
        val profile = MicAudioProfile.entries.firstOrNull { it.name == profileName } ?: MicAudioProfile.VOICE_CLEAN

        val transportName = prefs.getString("mic_transport", MicTransportMode.UDP.name)
        val transport = MicTransportMode.entries.firstOrNull { it.name == transportName } ?: MicTransportMode.UDP

        val policyName = prefs.getString("mic_screen_off_policy", MicScreenOffPolicy.KEEP_LIVE.name)
        val policy = MicScreenOffPolicy.entries.firstOrNull { it.name == policyName } ?: MicScreenOffPolicy.KEEP_LIVE

        return ConnectionConfig(
            host = prefs.getString("host", "").orEmpty(),
            wsPort = prefs.getInt("ws_port", 8765),
            udpPort = prefs.getInt("udp_port", 8766),
            token = prefs.getString("token", "").orEmpty(),
            sensitivity = prefs.getFloat("sensitivity", 1.6f),
            naturalScroll = prefs.getBoolean("natural_scroll", true),
            autoEnter = prefs.getBoolean("auto_enter", true),
            llmPolish = prefs.getBoolean("llm_polish", false),
            volumeKeyBlindMode = prefs.getBoolean("volume_blind", false),
            volumeUpAction = action,
            githubToken = prefs.getString("github_token", "").orEmpty(),
            audioRole = role,
            micGain = prefs.getFloat("mic_gain", 1.0f),
            micNoiseGateEnabled = prefs.getBoolean("mic_noise_gate_enabled", false),
            micNoiseGateDb = prefs.getFloat("mic_noise_gate_db", -45f),
            micJitterBufferMs = prefs.getInt("mic_jitter_buffer_ms", 40),
            micAudioProfile = profile,
            micTransport = transport,
            micScreenOffPolicy = policy,
            preferredMicDevice = prefs.getString("preferred_mic_device", "").orEmpty(),
            speakerVolume = prefs.getFloat("speaker_volume", 1.0f),
            speakerChannels = prefs.getInt("speaker_channels", 2),
            speakerBufferMs = prefs.getInt("speaker_buffer_ms", 80),
            preferredSpeakerDevice = prefs.getString("preferred_speaker_device", "").orEmpty(),
        )
    }

    fun save(config: ConnectionConfig) {
        prefs.edit()
            .putString("host", config.host)
            .putInt("ws_port", config.wsPort)
            .putInt("udp_port", config.udpPort)
            .putString("token", config.token)
            .putFloat("sensitivity", config.sensitivity)
            .putBoolean("natural_scroll", config.naturalScroll)
            .putBoolean("auto_enter", config.autoEnter)
            .putBoolean("llm_polish", config.llmPolish)
            .putBoolean("volume_blind", config.volumeKeyBlindMode)
            .putString("volume_up_action", config.volumeUpAction.name)
            .putString("github_token", config.githubToken)
            .putString("audio_role", config.audioRole.name)
            .putFloat("mic_gain", config.micGain)
            .putBoolean("mic_noise_gate_enabled", config.micNoiseGateEnabled)
            .putFloat("mic_noise_gate_db", config.micNoiseGateDb)
            .putInt("mic_jitter_buffer_ms", config.micJitterBufferMs)
            .putString("mic_audio_profile", config.micAudioProfile.name)
            .putString("mic_transport", config.micTransport.name)
            .putString("mic_screen_off_policy", config.micScreenOffPolicy.name)
            .putString("preferred_mic_device", config.preferredMicDevice)
            .putFloat("speaker_volume", config.speakerVolume)
            .putInt("speaker_channels", config.speakerChannels)
            .putInt("speaker_buffer_ms", config.speakerBufferMs)
            .putString("preferred_speaker_device", config.preferredSpeakerDevice)
            .apply()
    }
}
