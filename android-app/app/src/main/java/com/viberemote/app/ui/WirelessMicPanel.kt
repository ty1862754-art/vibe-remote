package com.viberemote.app.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.viberemote.app.audio.ScreenPowerState
import com.viberemote.app.model.ConnectionConfig
import com.viberemote.app.model.MicAudioProfile
import com.viberemote.app.model.MicScreenOffPolicy
import com.viberemote.app.model.MicTransportMode
import com.viberemote.app.model.WirelessAudioRole
import com.viberemote.app.network.ConnectionState
import com.viberemote.app.network.ServerStatus
import java.util.Locale

@Composable
fun WirelessMicPanel(
    modifier: Modifier = Modifier,
    config: ConnectionConfig,
    status: ServerStatus,
    screenState: AdaptiveScreenState,
    screenPower: ScreenPowerState,
    isMicStreaming: Boolean,
    isSpeakerStreaming: Boolean,
    isAudioMuted: Boolean,
    localMicLevel: Float,
    localSpeakerLevel: Float,
    activeSampleRate: Int,
    onSelectAudioRole: (WirelessAudioRole) -> Unit,
    onStartAudio: () -> Unit,
    onStopAudio: () -> Unit,
    onToggleMute: () -> Unit,
    onSelectMicDevice: (String) -> Unit,
    onRefreshMicDevices: () -> Unit,
    onSelectSpeakerDevice: (String) -> Unit,
    onRefreshSpeakerDevices: () -> Unit,
    onUpdateGain: (Float) -> Unit,
    onUpdateNoiseGate: (Boolean, Float) -> Unit,
    onUpdateJitterBufferMs: (Int) -> Unit,
    onUpdateSpeakerVolume: (Float) -> Unit,
    onUpdateSpeakerChannels: (Int) -> Unit,
    onUpdateSpeakerBufferMs: (Int) -> Unit,
    onSelectAudioProfile: (MicAudioProfile) -> Unit,
    onSelectTransport: (MicTransportMode) -> Unit,
    onSelectScreenOffPolicy: (MicScreenOffPolicy) -> Unit,
    onOpenConnectDialog: () -> Unit,
) {
    var showMicDevicePicker by remember { mutableStateOf(false) }
    var showSpeakerDevicePicker by remember { mutableStateOf(false) }
    var showAdvanced by remember(screenState.isTablet, screenState.layoutClass) {
        mutableStateOf(
            screenState.layoutClass == ScreenLayoutClass.TABLET_PORTRAIT ||
                screenState.layoutClass == ScreenLayoutClass.TABLET_LANDSCAPE
        )
    }

    val vmic = status.virtualMic
    val spk = status.wirelessSpeaker
    val connected = status.connectionState == ConnectionState.CONNECTED
    val isAnyActive = isMicStreaming || isSpeakerStreaming
    val role = config.audioRole
    val wantsMic = role == WirelessAudioRole.MIC_ONLY || role == WirelessAudioRole.DUPLEX
    val wantsSpeaker = role == WirelessAudioRole.SPEAKER_ONLY || role == WirelessAudioRole.DUPLEX

    val displayMicLevel = if (isMicStreaming && !isAudioMuted) maxOf(localMicLevel, vmic.remoteLevel) else 0f
    val displaySpkLevel = if (isSpeakerStreaming && !isAudioMuted) maxOf(localSpeakerLevel, spk.remoteLevel) else 0f
    val isMini = screenState.layoutClass == ScreenLayoutClass.MINI_SPLIT
    val isCompactLandscape = screenState.layoutClass == ScreenLayoutClass.COMPACT_LANDSCAPE

    if (isCompactLandscape) {
        Row(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(0.95f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AudioRoleSwitcher(
                    role = role,
                    compact = true,
                    onSelectRole = onSelectAudioRole,
                )
                AudioHeroCard(
                    modifier = Modifier.fillMaxWidth(),
                    role = role,
                    connected = connected,
                    isAnyActive = isAnyActive,
                    isMicStreaming = isMicStreaming,
                    isSpeakerStreaming = isSpeakerStreaming,
                    isAudioMuted = isAudioMuted,
                    micLevel = displayMicLevel,
                    speakerLevel = displaySpkLevel,
                    activeSampleRate = activeSampleRate,
                    config = config,
                    status = status,
                    compact = true,
                    onStartAudio = onStartAudio,
                    onStopAudio = onStopAudio,
                    onToggleMute = onToggleMute,
                    onOpenConnectDialog = onOpenConnectDialog,
                )
            }
            Column(
                modifier = Modifier
                    .weight(1.05f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (wantsMic) {
                    PcMicRouteCard(
                        status = status,
                        connected = connected,
                        onOpenPicker = { showMicDevicePicker = true },
                        onRefresh = onRefreshMicDevices,
                    )
                }
                if (wantsSpeaker) {
                    PcSpeakerRouteCard(
                        status = status,
                        connected = connected,
                        onOpenPicker = { showSpeakerDevicePicker = true },
                        onRefresh = onRefreshSpeakerDevices,
                    )
                }
                ScreenStatePolicyCard(
                    config = config,
                    screenState = screenState,
                    screenPower = screenPower,
                    onSelectPolicy = onSelectScreenOffPolicy,
                )
                AudioTuningCard(
                    config = config,
                    wantsMic = wantsMic,
                    wantsSpeaker = wantsSpeaker,
                    expanded = true,
                    onToggleExpanded = null,
                    onUpdateGain = onUpdateGain,
                    onUpdateNoiseGate = onUpdateNoiseGate,
                    onUpdateJitterBufferMs = onUpdateJitterBufferMs,
                    onUpdateSpeakerVolume = onUpdateSpeakerVolume,
                    onUpdateSpeakerChannels = onUpdateSpeakerChannels,
                    onUpdateSpeakerBufferMs = onUpdateSpeakerBufferMs,
                    onSelectAudioProfile = onSelectAudioProfile,
                    onSelectTransport = onSelectTransport,
                )
            }
        }
    } else {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(if (isMini) 6.dp else 10.dp),
        ) {
            // 0. 3-way Role Switcher: Mic / Speaker / Duplex
            AudioRoleSwitcher(
                role = role,
                compact = isMini,
                onSelectRole = onSelectAudioRole,
            )

            // 1. Main Audio Studio Hero Card
            AudioHeroCard(
                modifier = Modifier.fillMaxWidth(),
                role = role,
                connected = connected,
                isAnyActive = isAnyActive,
                isMicStreaming = isMicStreaming,
                isSpeakerStreaming = isSpeakerStreaming,
                isAudioMuted = isAudioMuted,
                micLevel = displayMicLevel,
                speakerLevel = displaySpkLevel,
                activeSampleRate = activeSampleRate,
                config = config,
                status = status,
                compact = isMini,
                onStartAudio = onStartAudio,
                onStopAudio = onStopAudio,
                onToggleMute = onToggleMute,
                onOpenConnectDialog = onOpenConnectDialog,
            )

            // 2. PC Device Routing Cards
            if (wantsMic) {
                PcMicRouteCard(
                    status = status,
                    connected = connected,
                    onOpenPicker = { showMicDevicePicker = true },
                    onRefresh = onRefreshMicDevices,
                )
            }
            if (wantsSpeaker) {
                PcSpeakerRouteCard(
                    status = status,
                    connected = connected,
                    onOpenPicker = { showSpeakerDevicePicker = true },
                    onRefresh = onRefreshSpeakerDevices,
                )
            }

            // 3. Screen-State Auto Policy Card
            ScreenStatePolicyCard(
                config = config,
                screenState = screenState,
                screenPower = screenPower,
                onSelectPolicy = onSelectScreenOffPolicy,
            )

            // 4. Audio Tuning Card
            if (!isMini) {
                AudioTuningCard(
                    config = config,
                    wantsMic = wantsMic,
                    wantsSpeaker = wantsSpeaker,
                    expanded = showAdvanced,
                    onToggleExpanded = { showAdvanced = !showAdvanced },
                    onUpdateGain = onUpdateGain,
                    onUpdateNoiseGate = onUpdateNoiseGate,
                    onUpdateJitterBufferMs = onUpdateJitterBufferMs,
                    onUpdateSpeakerVolume = onUpdateSpeakerVolume,
                    onUpdateSpeakerChannels = onUpdateSpeakerChannels,
                    onUpdateSpeakerBufferMs = onUpdateSpeakerBufferMs,
                    onSelectAudioProfile = onSelectAudioProfile,
                    onSelectTransport = onSelectTransport,
                )
            }
        }
    }

    if (showMicDevicePicker) {
        AlertDialog(
            onDismissRequest = { showMicDevicePicker = false },
            containerColor = SurfaceDark,
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("选择电脑虚拟麦输出设备", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    IconButton(onClick = onRefreshMicDevices, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = AccentBlue)
                    }
                }
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!vmic.vbCableInstalled) {
                        Surface(
                            color = AccentAmber.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, AccentAmber.copy(alpha = 0.5f), RoundedCornerShape(10.dp)),
                        ) {
                            Text(
                                text = "电脑端尚未检测到虚拟声卡。建议在电脑端点击下载免费 VB-Cable，并在微信/会议里将麦克风选为 CABLE Output。",
                                color = AccentAmber,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                modifier = Modifier.padding(10.dp),
                            )
                        }
                    }

                    if (vmic.devices.isEmpty()) {
                        Text("暂无可用设备，请确认电脑已连接并点击右上角刷新。", color = TextSecondary, fontSize = 13.sp)
                    } else {
                        vmic.devices.forEach { dev ->
                            val selected = dev.name.equals(vmic.deviceName, ignoreCase = true)
                            Surface(
                                color = if (selected) AccentBlue.copy(alpha = 0.2f) else SurfaceElevated,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(
                                        1.dp,
                                        if (selected) AccentBlue else BorderSubtle,
                                        RoundedCornerShape(10.dp),
                                    )
                                    .clickable {
                                        onSelectMicDevice(dev.name)
                                        showMicDevicePicker = false
                                    },
                            ) {
                                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = if (dev.isVirtualCable) "🎙 ${dev.name}" else dev.name,
                                            color = if (selected) AccentBlue else TextPrimary,
                                            fontSize = 13.sp,
                                            fontWeight = if (dev.isVirtualCable || selected) FontWeight.SemiBold else FontWeight.Normal,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (dev.isVirtualCable) {
                                            Text("虚拟麦", color = AccentGreen, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                    Text(
                                        text = "${dev.hostapi} · ${dev.defaultSampleRate}Hz",
                                        color = TextSecondary,
                                        fontSize = 11.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showMicDevicePicker = false }) { Text("关闭") }
            },
        )
    }

    if (showSpeakerDevicePicker) {
        AlertDialog(
            onDismissRequest = { showSpeakerDevicePicker = false },
            containerColor = SurfaceDark,
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("选择电脑采集声源 (Loopback)", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    IconButton(onClick = onRefreshSpeakerDevices, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = AccentBlue)
                    }
                }
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (spk.devices.isEmpty()) {
                        Text("未检测到 Windows 系统回采设备，请点击右上角刷新。", color = TextSecondary, fontSize = 13.sp)
                    } else {
                        spk.devices.forEach { dev ->
                            val selected = dev.name.equals(spk.deviceName, ignoreCase = true)
                            Surface(
                                color = if (selected) AccentBlue.copy(alpha = 0.2f) else SurfaceElevated,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(
                                        1.dp,
                                        if (selected) AccentBlue else BorderSubtle,
                                        RoundedCornerShape(10.dp),
                                    )
                                    .clickable {
                                        onSelectSpeakerDevice(dev.name)
                                        showSpeakerDevicePicker = false
                                    },
                            ) {
                                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = "🔊 ${dev.name}",
                                            color = if (selected) AccentBlue else TextPrimary,
                                            fontSize = 13.sp,
                                            fontWeight = if (dev.isDefault || selected) FontWeight.SemiBold else FontWeight.Normal,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (dev.isDefault) {
                                            Text("系统默认", color = AccentBlue, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                    Text(
                                        text = "${dev.defaultSampleRate}Hz · ${dev.maxInputChannels}ch",
                                        color = TextSecondary,
                                        fontSize = 11.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSpeakerDevicePicker = false }) { Text("关闭") }
            },
        )
    }
}

@Composable
private fun AudioRoleSwitcher(
    role: WirelessAudioRole,
    compact: Boolean,
    onSelectRole: (WirelessAudioRole) -> Unit,
) {
    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, BorderSubtle, RoundedCornerShape(12.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            WirelessAudioRole.entries.forEach { item ->
                val selected = item == role
                val accent = when (item) {
                    WirelessAudioRole.MIC_ONLY -> AccentGreen
                    WirelessAudioRole.SPEAKER_ONLY -> AccentBlue
                    WirelessAudioRole.DUPLEX -> Color(0xFF8B5CF6)
                }
                Surface(
                    color = if (selected) accent.copy(alpha = 0.24f) else Color.Transparent,
                    shape = RoundedCornerShape(9.dp),
                    modifier = Modifier
                        .weight(1f)
                        .border(
                            width = if (selected) 1.dp else 0.dp,
                            color = if (selected) accent else Color.Transparent,
                            shape = RoundedCornerShape(9.dp),
                        )
                        .clickable { onSelectRole(item) },
                ) {
                    Text(
                        text = item.shortLabel,
                        color = if (selected) accent else TextSecondary,
                        fontSize = if (compact) 11.sp else 12.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = if (compact) 6.dp else 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AudioHeroCard(
    modifier: Modifier,
    role: WirelessAudioRole,
    connected: Boolean,
    isAnyActive: Boolean,
    isMicStreaming: Boolean,
    isSpeakerStreaming: Boolean,
    isAudioMuted: Boolean,
    micLevel: Float,
    speakerLevel: Float,
    activeSampleRate: Int,
    config: ConnectionConfig,
    status: ServerStatus,
    compact: Boolean,
    onStartAudio: () -> Unit,
    onStopAudio: () -> Unit,
    onToggleMute: () -> Unit,
    onOpenConnectDialog: () -> Unit,
) {
    val vmic = status.virtualMic
    val spk = status.wirelessSpeaker
    val pulseTransition = rememberInfiniteTransition(label = "audio_pulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "audio_pulse_scale",
    )

    val activeAccent = when (role) {
        WirelessAudioRole.MIC_ONLY -> AccentGreen
        WirelessAudioRole.SPEAKER_ONLY -> AccentBlue
        WirelessAudioRole.DUPLEX -> Color(0xFF8B5CF6)
    }

    val orbColor = when {
        !connected -> BorderSubtle
        isAnyActive && isAudioMuted -> AccentRed
        isAnyActive -> activeAccent
        else -> AccentBlue
    }
    val combinedLevel = maxOf(micLevel, speakerLevel)

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.border(
            width = 1.dp,
            color = if (isAnyActive) orbColor.copy(alpha = 0.65f) else BorderSubtle,
            shape = RoundedCornerShape(16.dp),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = if (compact) 10.dp else 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compact) 7.dp else 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val stateLabel = when {
                    !connected -> "未连接电脑"
                    isAnyActive && isAudioMuted -> "● 已静音（连接保持中）"
                    isMicStreaming && isSpeakerStreaming -> "● 双向耳麦 LIVE（麦 + 音响）"
                    isSpeakerStreaming -> "● 无线音响 LIVE（播放电脑声音）"
                    isMicStreaming -> "● 无线麦克风 LIVE（收音中）"
                    else -> "● ${role.label}就绪"
                }
                Text(
                    text = stateLabel,
                    color = if (isAnyActive) orbColor else TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val srDisplay = if (role == WirelessAudioRole.SPEAKER_ONLY) spk.sampleRate else activeSampleRate
                Text(
                    text = "${srDisplay / 1000}kHz · ${config.micTransport.wireValue.uppercase()}",
                    color = TextSecondary,
                    fontSize = 11.sp,
                )
            }

            // Center Orb with custom drawn Mic / Speaker / Headset glyph
            val orbSize = if (compact) 68.dp else 96.dp
            val coreSize = if (compact) 50.dp else 68.dp
            Box(
                modifier = Modifier
                    .size(orbSize)
                    .clickable {
                        when {
                            !connected -> onOpenConnectDialog()
                            isAnyActive -> onToggleMute()
                            else -> onStartAudio()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (isAnyActive && !isAudioMuted) {
                    val dynamicScale = pulse + (combinedLevel * 0.22f)
                    Box(
                        modifier = Modifier
                            .size(orbSize)
                            .graphicsLayer {
                                scaleX = dynamicScale
                                scaleY = dynamicScale
                            }
                            .clip(CircleShape)
                            .background(
                                Brush.radialGradient(
                                    colors = listOf(
                                        orbColor.copy(alpha = 0.42f),
                                        orbColor.copy(alpha = 0.0f),
                                    )
                                )
                            ),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(coreSize)
                        .clip(CircleShape)
                        .background(orbColor.copy(alpha = if (connected) 1f else 0.45f)),
                    contentAlignment = Alignment.Center,
                ) {
                    AudioGlyphCanvas(
                        role = role,
                        muted = isAudioMuted,
                        modifier = Modifier.size(if (compact) 25.dp else 32.dp),
                    )
                }
            }

            // VU Meter(s)
            if (role == WirelessAudioRole.DUPLEX) {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("🎙 麦", color = TextSecondary, fontSize = 10.sp, modifier = Modifier.width(34.dp))
                        AudioVuMeterBar(
                            level = micLevel,
                            isMuted = isAudioMuted,
                            isActive = isMicStreaming,
                            baseColor = AccentGreen,
                            modifier = Modifier.weight(1f).height(11.dp),
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("🔊 声", color = TextSecondary, fontSize = 10.sp, modifier = Modifier.width(34.dp))
                        AudioVuMeterBar(
                            level = speakerLevel,
                            isMuted = isAudioMuted,
                            isActive = isSpeakerStreaming,
                            baseColor = AccentBlue,
                            modifier = Modifier.weight(1f).height(11.dp),
                        )
                    }
                }
            } else {
                AudioVuMeterBar(
                    level = if (role == WirelessAudioRole.SPEAKER_ONLY) speakerLevel else micLevel,
                    isMuted = isAudioMuted,
                    isActive = isAnyActive,
                    baseColor = activeAccent,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (compact) 13.dp else 16.dp),
                )
            }

            // Role hint or live telemetry
            val subHint = when {
                isMicStreaming && isSpeakerStreaming -> String.format(
                    Locale.US,
                    "麦缓冲 %.0fms · 丢包 %d | 音响收包 %d · 建议戴耳机防回声",
                    vmic.bufferMs,
                    vmic.packetsDropped,
                    spk.packetsSent,
                )
                isSpeakerStreaming -> if (spk.noSignalWarning) {
                    "⚠ 当前电脑声源无声音信号，可点下方「切换」选择其他播放设备"
                } else {
                    String.format(
                        Locale.US,
                        "%s · 缓冲 %dms · 已收 %d 包%s",
                        if (config.speakerChannels >= 2) "立体声" else "单声道",
                        config.speakerBufferMs,
                        spk.packetsSent,
                        if (spk.switchedDefaultOutput) " · 已自动切默认输出" else " · 系统音量键调音量",
                    )
                }
                isMicStreaming -> String.format(
                    Locale.US,
                    "缓冲 %.0fms · 收包 %d · 丢包 %d · 实体音量键正常调音量",
                    vmic.bufferMs,
                    vmic.packetsReceived,
                    vmic.packetsDropped,
                )
                else -> role.desc
            }
            Text(
                text = subHint,
                color = TextSecondary,
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            // Primary Action Buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!connected) {
                    Button(
                        modifier = Modifier.weight(1f).height(44.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                        onClick = onOpenConnectDialog,
                    ) {
                        Text("扫码连接电脑", fontWeight = FontWeight.Bold)
                    }
                } else if (!isAnyActive) {
                    val startLabel = when (role) {
                        WirelessAudioRole.MIC_ONLY -> "开启无线麦克风"
                        WirelessAudioRole.SPEAKER_ONLY -> "开启无线音响"
                        WirelessAudioRole.DUPLEX -> "开启双向耳麦（麦+音响）"
                    }
                    Button(
                        modifier = Modifier.weight(1f).height(46.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = activeAccent),
                        onClick = onStartAudio,
                    ) {
                        Text(startLabel, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                } else {
                    Button(
                        modifier = Modifier.weight(1f).height(44.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isAudioMuted) AccentAmber else SurfaceElevated,
                        ),
                        onClick = onToggleMute,
                    ) {
                        Text(
                            text = if (isAudioMuted) "取消静音" else "一键静音",
                            color = if (isAudioMuted) Color(0xFF111827) else TextPrimary,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Button(
                        modifier = Modifier.weight(1f).height(44.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AccentRed),
                        onClick = onStopAudio,
                    ) {
                        Text("停止", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioGlyphCanvas(
    role: WirelessAudioRole,
    muted: Boolean,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = w * 0.095f, cap = StrokeCap.Round)

        when (role) {
            WirelessAudioRole.MIC_ONLY -> {
                drawRoundRect(
                    color = Color.White,
                    topLeft = Offset(w * 0.32f, h * 0.10f),
                    size = Size(w * 0.36f, h * 0.48f),
                    cornerRadius = CornerRadius(w * 0.18f, w * 0.18f),
                )
                drawArc(
                    color = Color.White,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.18f, h * 0.26f),
                    size = Size(w * 0.64f, h * 0.44f),
                    style = stroke,
                )
                drawLine(Color.White, Offset(w * 0.5f, h * 0.70f), Offset(w * 0.5f, h * 0.88f), w * 0.095f, StrokeCap.Round)
                drawLine(Color.White, Offset(w * 0.30f, h * 0.88f), Offset(w * 0.70f, h * 0.88f), w * 0.095f, StrokeCap.Round)
            }

            WirelessAudioRole.SPEAKER_ONLY -> {
                val cone = Path().apply {
                    moveTo(w * 0.12f, h * 0.36f)
                    lineTo(w * 0.32f, h * 0.36f)
                    lineTo(w * 0.56f, h * 0.16f)
                    lineTo(w * 0.56f, h * 0.84f)
                    lineTo(w * 0.32f, h * 0.64f)
                    lineTo(w * 0.12f, h * 0.64f)
                    close()
                }
                drawPath(cone, color = Color.White)
                drawArc(
                    color = Color.White,
                    startAngle = -45f,
                    sweepAngle = 90f,
                    useCenter = false,
                    topLeft = Offset(w * 0.50f, h * 0.28f),
                    size = Size(w * 0.26f, h * 0.44f),
                    style = stroke,
                )
                drawArc(
                    color = Color.White,
                    startAngle = -50f,
                    sweepAngle = 100f,
                    useCenter = false,
                    topLeft = Offset(w * 0.54f, h * 0.14f),
                    size = Size(w * 0.38f, h * 0.72f),
                    style = stroke,
                )
            }

            WirelessAudioRole.DUPLEX -> {
                // Headset arc + earcups + boom mic
                drawArc(
                    color = Color.White,
                    startAngle = 180f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.14f, h * 0.14f),
                    size = Size(w * 0.72f, h * 0.64f),
                    style = stroke,
                )
                drawRoundRect(
                    color = Color.White,
                    topLeft = Offset(w * 0.08f, h * 0.44f),
                    size = Size(w * 0.18f, h * 0.32f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                )
                drawRoundRect(
                    color = Color.White,
                    topLeft = Offset(w * 0.74f, h * 0.44f),
                    size = Size(w * 0.18f, h * 0.32f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                )
                drawLine(Color.White, Offset(w * 0.80f, h * 0.74f), Offset(w * 0.54f, h * 0.88f), w * 0.085f, StrokeCap.Round)
            }
        }

        if (muted) {
            drawLine(Color(0xFF1F2937), Offset(w * 0.14f, h * 0.14f), Offset(w * 0.86f, h * 0.86f), w * 0.15f, StrokeCap.Round)
            drawLine(Color.White, Offset(w * 0.14f, h * 0.14f), Offset(w * 0.86f, h * 0.86f), w * 0.085f, StrokeCap.Round)
        }
    }
}

@Composable
private fun AudioVuMeterBar(
    level: Float,
    isMuted: Boolean,
    isActive: Boolean,
    baseColor: Color,
    modifier: Modifier = Modifier,
) {
    val segments = 22
    val clamped = level.coerceIn(0f, 1f)
    Canvas(modifier = modifier) {
        val gap = 4.dp.toPx()
        val segWidth = ((size.width - gap * (segments - 1)) / segments).coerceAtLeast(2f)
        val activeCount = if (isActive && !isMuted) (clamped * segments).toInt() else 0
        for (i in 0 until segments) {
            val lit = i < activeCount
            val color = when {
                !lit -> SurfaceElevated
                i >= (segments * 0.85f).toInt() -> AccentRed
                i >= (segments * 0.65f).toInt() -> AccentAmber
                else -> baseColor
            }
            val x = i * (segWidth + gap)
            drawRoundRect(
                color = color,
                topLeft = Offset(x, 0f),
                size = Size(segWidth, size.height),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
            )
        }
    }
}

@Composable
private fun PcMicRouteCard(
    status: ServerStatus,
    connected: Boolean,
    onOpenPicker: () -> Unit,
    onRefresh: () -> Unit,
) {
    val vmic = status.virtualMic
    val accent = when {
        !connected -> TextSecondary
        vmic.vbCableInstalled && vmic.deviceIsVirtualCable -> AccentGreen
        else -> AccentAmber
    }
    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp))
            .clickable(enabled = connected) { onOpenPicker() },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (vmic.vbCableInstalled) "🎙 电脑虚拟麦路由 (虚拟声卡就绪)" else "🎙 电脑虚拟麦路由（请先装 VB-Cable）",
                    color = accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = vmic.deviceName.ifBlank { if (connected) "点击选择电脑虚拟声卡输出" else "连接电脑后自动检测虚拟声卡" },
                    color = TextPrimary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (connected) {
                OutlinedButton(onClick = onOpenPicker, modifier = Modifier.height(32.dp)) {
                    Text("切换", fontSize = 11.sp)
                }
                Spacer(modifier = Modifier.width(4.dp))
                IconButton(onClick = onRefresh, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = TextSecondary)
                }
            }
        }
    }
}

@Composable
private fun PcSpeakerRouteCard(
    status: ServerStatus,
    connected: Boolean,
    onOpenPicker: () -> Unit,
    onRefresh: () -> Unit,
) {
    val spk = status.wirelessSpeaker
    val accent = when {
        !connected -> TextSecondary
        spk.loopbackAvailable -> AccentBlue
        else -> AccentAmber
    }
    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp))
            .clickable(enabled = connected) { onOpenPicker() },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (spk.loopbackAvailable) "🔊 电脑采集声源 (WASAPI Loopback 就绪)" else "🔊 电脑采集声源（未检测到回采设备）",
                    color = accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = spk.deviceName.ifBlank { if (connected) "默认采集当前 Windows 播放声音" else "连接电脑后自动获取默认播放设备" },
                    color = TextPrimary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (connected) {
                OutlinedButton(onClick = onOpenPicker, modifier = Modifier.height(32.dp)) {
                    Text("切换", fontSize = 11.sp)
                }
                Spacer(modifier = Modifier.width(4.dp))
                IconButton(onClick = onRefresh, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = TextSecondary)
                }
            }
        }
    }
}

@Composable
private fun ScreenStatePolicyCard(
    config: ConnectionConfig,
    screenState: AdaptiveScreenState,
    screenPower: ScreenPowerState,
    onSelectPolicy: (MicScreenOffPolicy) -> Unit,
) {
    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "屏幕状态自适应策略",
                    color = TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Surface(
                    color = AccentBlue.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        text = "${screenState.badgeLabel} · ${screenState.widthDp}×${screenState.heightDp}",
                        color = AccentBlue,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MicScreenOffPolicy.entries.forEach { policy ->
                    val selected = config.micScreenOffPolicy == policy
                    Surface(
                        color = if (selected) AccentBlue.copy(alpha = 0.22f) else SurfaceElevated,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .border(
                                1.dp,
                                if (selected) AccentBlue else BorderSubtle,
                                RoundedCornerShape(10.dp),
                            )
                            .clickable { onSelectPolicy(policy) },
                    ) {
                        Text(
                            text = policy.shortLabel,
                            color = if (selected) AccentBlue else TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 7.dp, horizontal = 4.dp),
                        )
                    }
                }
            }

            val powerNote = if (screenPower.autoMutedByScreenOff) {
                "当前状态：已因息屏自动静音，亮屏后将自动恢复。"
            } else {
                config.micScreenOffPolicy.desc
            }
            Text(
                text = powerNote,
                color = TextSecondary,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            )
        }
    }
}

@Composable
private fun AudioTuningCard(
    config: ConnectionConfig,
    wantsMic: Boolean,
    wantsSpeaker: Boolean,
    expanded: Boolean,
    onToggleExpanded: (() -> Unit)?,
    onUpdateGain: (Float) -> Unit,
    onUpdateNoiseGate: (Boolean, Float) -> Unit,
    onUpdateJitterBufferMs: (Int) -> Unit,
    onUpdateSpeakerVolume: (Float) -> Unit,
    onUpdateSpeakerChannels: (Int) -> Unit,
    onUpdateSpeakerBufferMs: (Int) -> Unit,
    onSelectAudioProfile: (MicAudioProfile) -> Unit,
    onSelectTransport: (MicTransportMode) -> Unit,
) {
    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = onToggleExpanded != null) { onToggleExpanded?.invoke() },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "音质 · 降噪 · 低延迟参数",
                    color = TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (onToggleExpanded != null) {
                    Text(
                        text = if (expanded) "收起 ▲" else "展开 ▼",
                        color = AccentBlue,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            if (expanded) {
                // Transport mode (UDP vs WS fallback)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MicTransportMode.entries.forEach { mode ->
                        val sel = config.micTransport == mode
                        Surface(
                            color = if (sel) AccentBlue.copy(alpha = 0.18f) else SurfaceElevated,
                            shape = RoundedCornerShape(9.dp),
                            modifier = Modifier
                                .weight(1f)
                                .border(1.dp, if (sel) AccentBlue else BorderSubtle, RoundedCornerShape(9.dp))
                                .clickable { onSelectTransport(mode) },
                        ) {
                            Text(
                                text = mode.label,
                                color = if (sel) AccentBlue else TextSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(vertical = 7.dp),
                            )
                        }
                    }
                }

                if (wantsSpeaker) {
                    // Stereo vs Mono
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(2 to "立体声 (Hi-Fi 推荐)", 1 to "单声道 (省流量)").forEach { (ch, label) ->
                            val sel = config.speakerChannels == ch
                            Surface(
                                color = if (sel) AccentBlue.copy(alpha = 0.18f) else SurfaceElevated,
                                shape = RoundedCornerShape(9.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .border(1.dp, if (sel) AccentBlue else BorderSubtle, RoundedCornerShape(9.dp))
                                    .clickable { onUpdateSpeakerChannels(ch) },
                            ) {
                                Text(
                                    text = label,
                                    color = if (sel) AccentBlue else TextSecondary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(vertical = 7.dp),
                                )
                            }
                        }
                    }

                    Column {
                        Text(
                            text = String.format(Locale.US, "音响音量倍率: %.2fx", config.speakerVolume),
                            color = TextSecondary,
                            fontSize = 12.sp,
                        )
                        Slider(
                            value = config.speakerVolume,
                            onValueChange = onUpdateSpeakerVolume,
                            valueRange = 0.0f..2.0f,
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "音响播放缓冲: ${config.speakerBufferMs} ms（流畅推荐 80ms，卡顿选 140ms）",
                            color = TextSecondary,
                            fontSize = 11.sp,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(45 to "低延迟 45ms", 80 to "流畅 80ms", 140 to "超稳 140ms").forEach { (ms, lbl) ->
                                val sel = config.speakerBufferMs == ms
                                Surface(
                                    color = if (sel) AccentBlue.copy(alpha = 0.2f) else SurfaceElevated,
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .border(1.dp, if (sel) AccentBlue else BorderSubtle, RoundedCornerShape(8.dp))
                                        .clickable { onUpdateSpeakerBufferMs(ms) },
                                ) {
                                    Text(
                                        text = lbl,
                                        color = if (sel) AccentBlue else TextSecondary,
                                        fontSize = 10.sp,
                                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(vertical = 5.dp),
                                    )
                                }
                            }
                        }
                        Slider(
                            value = config.speakerBufferMs.toFloat(),
                            onValueChange = { onUpdateSpeakerBufferMs(it.toInt()) },
                            valueRange = 30f..180f,
                        )
                    }
                }

                if (wantsMic) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        MicAudioProfile.entries.forEach { profile ->
                            val sel = config.micAudioProfile == profile
                            Surface(
                                color = if (sel) AccentGreen.copy(alpha = 0.18f) else SurfaceElevated,
                                shape = RoundedCornerShape(9.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .border(1.dp, if (sel) AccentGreen else BorderSubtle, RoundedCornerShape(9.dp))
                                    .clickable { onSelectAudioProfile(profile) },
                            ) {
                                Text(
                                    text = profile.label,
                                    color = if (sel) AccentGreen else TextSecondary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(vertical = 7.dp),
                                )
                            }
                        }
                    }

                    Column {
                        Text(
                            text = String.format(Locale.US, "麦克风增益: %.2fx", config.micGain),
                            color = TextSecondary,
                            fontSize = 12.sp,
                        )
                        Slider(
                            value = config.micGain,
                            onValueChange = onUpdateGain,
                            valueRange = 0.2f..3.0f,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("电脑端降噪门限", color = TextPrimary, fontSize = 13.sp)
                            Text("自动截断环境风扇/键盘底噪", color = TextSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = config.micNoiseGateEnabled,
                            onCheckedChange = { onUpdateNoiseGate(it, config.micNoiseGateDb) },
                        )
                    }

                    if (config.micNoiseGateEnabled) {
                        Column {
                            Text(
                                text = String.format(Locale.US, "降噪门限阈值: %.0f dB", config.micNoiseGateDb),
                                color = TextSecondary,
                                fontSize = 12.sp,
                            )
                            Slider(
                                value = config.micNoiseGateDb,
                                onValueChange = { onUpdateNoiseGate(true, it) },
                                valueRange = -60f..-20f,
                            )
                        }
                    }

                    Column {
                        Text(
                            text = "麦克风抗抖动缓冲: ${config.micJitterBufferMs} ms",
                            color = TextSecondary,
                            fontSize = 11.sp,
                        )
                        Slider(
                            value = config.micJitterBufferMs.toFloat(),
                            onValueChange = { onUpdateJitterBufferMs(it.toInt()) },
                            valueRange = 20f..120f,
                        )
                    }
                }
            }
        }
    }
}
