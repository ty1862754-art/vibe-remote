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
    isMicMuted: Boolean,
    localMicLevel: Float,
    activeSampleRate: Int,
    onStartMic: () -> Unit,
    onStopMic: () -> Unit,
    onToggleMute: () -> Unit,
    onSelectDevice: (String) -> Unit,
    onRefreshDevices: () -> Unit,
    onUpdateGain: (Float) -> Unit,
    onUpdateNoiseGate: (Boolean, Float) -> Unit,
    onUpdateJitterBufferMs: (Int) -> Unit,
    onSelectAudioProfile: (MicAudioProfile) -> Unit,
    onSelectTransport: (MicTransportMode) -> Unit,
    onSelectScreenOffPolicy: (MicScreenOffPolicy) -> Unit,
    onOpenConnectDialog: () -> Unit,
) {
    var showDevicePicker by remember { mutableStateOf(false) }
    var showAdvanced by remember(screenState.isTablet, screenState.layoutClass) {
        mutableStateOf(screenState.layoutClass == ScreenLayoutClass.TABLET_PORTRAIT || screenState.layoutClass == ScreenLayoutClass.TABLET_LANDSCAPE)
    }

    val vmic = status.virtualMic
    val connected = status.connectionState == ConnectionState.CONNECTED
    val displayLevel = if (isMicStreaming && !isMicMuted) maxOf(localMicLevel, vmic.remoteLevel) else 0f
    val isMini = screenState.layoutClass == ScreenLayoutClass.MINI_SPLIT
    val isCompactLandscape = screenState.layoutClass == ScreenLayoutClass.COMPACT_LANDSCAPE

    if (isCompactLandscape) {
        Row(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MicHeroCard(
                modifier = Modifier.weight(0.95f),
                connected = connected,
                isMicStreaming = isMicStreaming,
                isMicMuted = isMicMuted,
                displayLevel = displayLevel,
                activeSampleRate = activeSampleRate,
                config = config,
                status = status,
                compact = true,
                onStartMic = onStartMic,
                onStopMic = onStopMic,
                onToggleMute = onToggleMute,
                onOpenConnectDialog = onOpenConnectDialog,
            )
            Column(
                modifier = Modifier
                    .weight(1.05f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PcDeviceRouteCard(
                    status = status,
                    connected = connected,
                    onOpenPicker = { showDevicePicker = true },
                    onRefresh = onRefreshDevices,
                )
                ScreenStatePolicyCard(
                    config = config,
                    screenState = screenState,
                    screenPower = screenPower,
                    onSelectPolicy = onSelectScreenOffPolicy,
                )
                MicAudioTuningCard(
                    config = config,
                    expanded = true,
                    onToggleExpanded = null,
                    onUpdateGain = onUpdateGain,
                    onUpdateNoiseGate = onUpdateNoiseGate,
                    onUpdateJitterBufferMs = onUpdateJitterBufferMs,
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
            // 1. Main Mic Studio Hero Card
            MicHeroCard(
                modifier = Modifier.fillMaxWidth(),
                connected = connected,
                isMicStreaming = isMicStreaming,
                isMicMuted = isMicMuted,
                displayLevel = displayLevel,
                activeSampleRate = activeSampleRate,
                config = config,
                status = status,
                compact = isMini,
                onStartMic = onStartMic,
                onStopMic = onStopMic,
                onToggleMute = onToggleMute,
                onOpenConnectDialog = onOpenConnectDialog,
            )

            // 2. PC VB-Cable Route Card
            PcDeviceRouteCard(
                status = status,
                connected = connected,
                onOpenPicker = { showDevicePicker = true },
                onRefresh = onRefreshDevices,
            )

            // 3. Screen-State Auto Policy Card (Screen-Off / Tablet / Split-Screen awareness)
            ScreenStatePolicyCard(
                config = config,
                screenState = screenState,
                screenPower = screenPower,
                onSelectPolicy = onSelectScreenOffPolicy,
            )

            // 4. Audio Tuning Card (Gain, Noise Gate, Jitter Buffer, Profile, Transport)
            if (!isMini) {
                MicAudioTuningCard(
                    config = config,
                    expanded = showAdvanced,
                    onToggleExpanded = { showAdvanced = !showAdvanced },
                    onUpdateGain = onUpdateGain,
                    onUpdateNoiseGate = onUpdateNoiseGate,
                    onUpdateJitterBufferMs = onUpdateJitterBufferMs,
                    onSelectAudioProfile = onSelectAudioProfile,
                    onSelectTransport = onSelectTransport,
                )
            }
        }
    }

    if (showDevicePicker) {
        AlertDialog(
            onDismissRequest = { showDevicePicker = false },
            containerColor = SurfaceDark,
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("选择电脑音频输出设备", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    IconButton(onClick = onRefreshDevices, modifier = Modifier.size(32.dp)) {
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
                                text = "电脑端尚未检测到 VB-Cable。请在电脑端「无线麦克风」标签点击下载安装免费 VB-Cable，并在微信/会议里将麦克风选为 CABLE Output。",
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
                                        onSelectDevice(dev.name)
                                        showDevicePicker = false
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
                                            Text(
                                                text = "虚拟麦",
                                                color = AccentGreen,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                            )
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
                TextButton(onClick = { showDevicePicker = false }) {
                    Text("关闭")
                }
            },
        )
    }
}

@Composable
private fun MicHeroCard(
    modifier: Modifier,
    connected: Boolean,
    isMicStreaming: Boolean,
    isMicMuted: Boolean,
    displayLevel: Float,
    activeSampleRate: Int,
    config: ConnectionConfig,
    status: ServerStatus,
    compact: Boolean,
    onStartMic: () -> Unit,
    onStopMic: () -> Unit,
    onToggleMute: () -> Unit,
    onOpenConnectDialog: () -> Unit,
) {
    val vmic = status.virtualMic
    val pulseTransition = rememberInfiniteTransition(label = "mic_pulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "mic_pulse_scale",
    )

    val orbColor = when {
        !connected -> BorderSubtle
        isMicStreaming && isMicMuted -> AccentRed
        isMicStreaming -> AccentGreen
        else -> AccentBlue
    }

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.border(
            width = 1.dp,
            color = if (isMicStreaming) orbColor.copy(alpha = 0.65f) else BorderSubtle,
            shape = RoundedCornerShape(16.dp),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = if (compact) 10.dp else 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
        ) {
            // Top live status label
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val stateLabel = when {
                    !connected -> "未连接电脑"
                    isMicStreaming && isMicMuted -> "● 已静音（连接保持中）"
                    isMicStreaming -> "● 无线麦克风 LIVE 收音中"
                    else -> "● 无线麦克风就绪"
                }
                Text(
                    text = stateLabel,
                    color = if (isMicStreaming) orbColor else TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "${activeSampleRate / 1000}kHz · ${config.micTransport.wireValue.uppercase()}",
                    color = TextSecondary,
                    fontSize = 11.sp,
                )
            }

            // Center Orb with custom drawn Mic glyph
            val orbSize = if (compact) 74.dp else 104.dp
            val coreSize = if (compact) 54.dp else 74.dp
            Box(
                modifier = Modifier
                    .size(orbSize)
                    .clickable {
                        when {
                            !connected -> onOpenConnectDialog()
                            isMicStreaming -> onToggleMute()
                            else -> onStartMic()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (isMicStreaming && !isMicMuted) {
                    val dynamicScale = pulse + (displayLevel * 0.22f)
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
                    Canvas(modifier = Modifier.size(if (compact) 26.dp else 34.dp)) {
                        val w = size.width
                        val h = size.height
                        val stroke = Stroke(width = w * 0.095f, cap = StrokeCap.Round)
                        // Capsule body
                        drawRoundRect(
                            color = Color.White,
                            topLeft = Offset(w * 0.32f, h * 0.10f),
                            size = Size(w * 0.36f, h * 0.48f),
                            cornerRadius = CornerRadius(w * 0.18f, w * 0.18f),
                        )
                        // Stand U-arc
                        drawArc(
                            color = Color.White,
                            startAngle = 0f,
                            sweepAngle = 180f,
                            useCenter = false,
                            topLeft = Offset(w * 0.18f, h * 0.26f),
                            size = Size(w * 0.64f, h * 0.44f),
                            style = stroke,
                        )
                        // Stem & base
                        drawLine(
                            color = Color.White,
                            start = Offset(w * 0.5f, h * 0.70f),
                            end = Offset(w * 0.5f, h * 0.88f),
                            strokeWidth = w * 0.095f,
                            cap = StrokeCap.Round,
                        )
                        drawLine(
                            color = Color.White,
                            start = Offset(w * 0.30f, h * 0.88f),
                            end = Offset(w * 0.70f, h * 0.88f),
                            strokeWidth = w * 0.095f,
                            cap = StrokeCap.Round,
                        )
                        // Mute diagonal slash
                        if (isMicMuted) {
                            drawLine(
                                color = Color(0xFF1F2937),
                                start = Offset(w * 0.14f, h * 0.14f),
                                end = Offset(w * 0.86f, h * 0.86f),
                                strokeWidth = w * 0.15f,
                                cap = StrokeCap.Round,
                            )
                            drawLine(
                                color = Color.White,
                                start = Offset(w * 0.14f, h * 0.14f),
                                end = Offset(w * 0.86f, h * 0.86f),
                                strokeWidth = w * 0.085f,
                                cap = StrokeCap.Round,
                            )
                        }
                    }
                }
            }

            // Real-time 20-segment VU Meter
            MicVuMeterBar(
                level = displayLevel,
                isMuted = isMicMuted,
                isActive = isMicStreaming,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (compact) 14.dp else 18.dp),
            )

            // Telemetry line
            if (isMicStreaming) {
                Text(
                    text = String.format(
                        Locale.US,
                        "缓冲 %.0fms · 收包 %d · 丢包 %d · 音量键-可一键静音",
                        vmic.bufferMs,
                        vmic.packetsReceived,
                        vmic.packetsDropped,
                    ),
                    color = TextSecondary,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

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
                } else if (!isMicStreaming) {
                    Button(
                        modifier = Modifier.weight(1f).height(46.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                        onClick = onStartMic,
                    ) {
                        Text("开启无线麦克风", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Button(
                        modifier = Modifier.weight(1f).height(44.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isMicMuted) AccentAmber else SurfaceElevated,
                        ),
                        onClick = onToggleMute,
                    ) {
                        Text(
                            text = if (isMicMuted) "取消静音" else "一键静音",
                            color = if (isMicMuted) Color(0xFF111827) else TextPrimary,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Button(
                        modifier = Modifier.weight(1f).height(44.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AccentRed),
                        onClick = onStopMic,
                    ) {
                        Text("停止麦克风", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun MicVuMeterBar(
    level: Float,
    isMuted: Boolean,
    isActive: Boolean,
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
                else -> AccentGreen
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
private fun PcDeviceRouteCard(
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
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (vmic.vbCableInstalled) "电脑虚拟麦路由 (VB-Cable 就绪)" else "电脑音频输出设备（建议装 VB-Cable）",
                    color = accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = vmic.deviceName.ifBlank { if (connected) "点击选择电脑输出设备" else "连接电脑后自动检测 CABLE Input" },
                    color = TextPrimary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (vmic.vbCableInstalled && vmic.deviceIsVirtualCable) {
                    Text(
                        text = "电脑端微信 / 腾讯会议 / 游戏麦克风请选择「CABLE Output」",
                        color = TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (connected) {
                OutlinedButton(
                    onClick = onOpenPicker,
                    modifier = Modifier.height(34.dp),
                ) {
                    Text("切换", fontSize = 12.sp)
                }
                Spacer(modifier = Modifier.width(4.dp))
                IconButton(onClick = onRefresh, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "刷新设备", tint = TextSecondary)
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
private fun MicAudioTuningCard(
    config: ConnectionConfig,
    expanded: Boolean,
    onToggleExpanded: (() -> Unit)?,
    onUpdateGain: (Float) -> Unit,
    onUpdateNoiseGate: (Boolean, Float) -> Unit,
    onUpdateJitterBufferMs: (Int) -> Unit,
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
                // Audio capture profile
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

                // Gain slider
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

                // Noise gate toggle + threshold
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

                // Jitter buffer latency slider
                Column {
                    Text(
                        text = "抗抖动缓冲延迟: ${config.micJitterBufferMs} ms（越低越跟手，卡顿时适当调高）",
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
