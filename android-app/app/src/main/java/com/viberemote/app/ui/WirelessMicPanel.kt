package com.viberemote.app.ui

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
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.viberemote.app.model.ConnectionConfig
import com.viberemote.app.model.MicTransportMode
import com.viberemote.app.network.ConnectionState
import com.viberemote.app.network.ServerStatus

@Composable
fun WirelessMicPanel(
    modifier: Modifier = Modifier,
    config: ConnectionConfig,
    status: ServerStatus,
    screenState: AdaptiveScreenState,
    isMicActive: Boolean,
    isMicMuted: Boolean,
    localMicLevel: Float,
    isSpeakerActive: Boolean,
    isSpeakerMuted: Boolean,
    localSpeakerLevel: Float,
    localSpeakerPackets: Long,
    onSetMicEnabled: (Boolean) -> Unit,
    onToggleMicMute: () -> Unit,
    onSetSpeakerEnabled: (Boolean) -> Unit,
    onToggleSpeakerMute: () -> Unit,
    onSelectMicDevice: (String) -> Unit,
    onRefreshMicDevices: () -> Unit,
    onSelectSpeakerDevice: (String) -> Unit,
    onRefreshSpeakerDevices: () -> Unit,
    onSelectTransport: (MicTransportMode) -> Unit,
    onUpdateSpeakerBufferMs: (Int) -> Unit,
    onOpenConnectDialog: () -> Unit,
) {
    var showAdvanced by remember { mutableStateOf(false) }
    var showMicDevicePicker by remember { mutableStateOf(false) }
    var showSpeakerDevicePicker by remember { mutableStateOf(false) }

    val connected = status.connectionState == ConnectionState.CONNECTED
    val vmic = status.virtualMic
    val spk = status.wirelessSpeaker
    val isMini = screenState.layoutClass == ScreenLayoutClass.MINI_SPLIT

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(if (isMini) 8.dp else 12.dp),
    ) {
        // Connection banner when disconnected
        if (!connected) {
            Surface(
                color = AccentAmber.copy(alpha = 0.14f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, AccentAmber.copy(alpha = 0.5f), RoundedCornerShape(14.dp)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (status.connectionState == ConnectionState.CONNECTING) "正在连接电脑..." else "未连接电脑",
                            color = AccentAmber,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = if (isMicActive) "已自动暂停麦克风发送，安全保护隐私" else "点击右侧扫码或配置电脑 IP",
                            color = TextSecondary,
                            fontSize = 11.sp,
                        )
                    }
                    Button(
                        onClick = onOpenConnectDialog,
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                        modifier = Modifier.height(34.dp),
                    ) {
                        Text("连接电脑", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // ============================================================
        // Card 1: 🎙 手机 / 平板当麦克风 (Independent Switch)
        // ============================================================
        val micSubtitle = when {
            isMicActive && !connected -> "连接断开 · 已自动暂停发送"
            isMicActive && isMicMuted -> "已静音（仅麦克风静音，不影响音响）"
            isMicActive -> "正在向电脑传输声音 · 会议软件请选择 CABLE Output"
            connected && !vmic.vbCableInstalled -> "电脑未检测到虚拟声卡，请先在电脑端安装免费 VB-Cable"
            else -> "开启后，手机/平板可直接作为电脑麦克风使用"
        }
        AudioDirectionCard(
            iconText = "🎙",
            title = "手机当麦克风",
            subtitle = micSubtitle,
            accentColor = AccentGreen,
            active = isMicActive,
            connected = connected,
            muted = isMicMuted,
            level = if (isMicActive && connected && !isMicMuted) localMicLevel else 0f,
            compact = isMini,
            onToggleEnabled = { wantOn ->
                if (wantOn && !connected) {
                    onOpenConnectDialog()
                } else {
                    onSetMicEnabled(wantOn)
                }
            },
            onToggleMute = onToggleMicMute,
        )

        // ============================================================
        // Card 2: 🔊 手机 / 平板当音响 (Independent Switch)
        // ============================================================
        val speakerSubtitle = when {
            isSpeakerActive && !connected -> "连接断开 · 等待重新连接电脑"
            isSpeakerActive && isSpeakerMuted -> "已静音（仅音响静音，不影响麦克风）"
            isSpeakerActive && localSpeakerPackets > 0 && localSpeakerLevel > 0.01f ->
                "正在播放电脑声音 · 直接按实体音量键调音量"
            isSpeakerActive && spk.noSignalWarning ->
                "已连接，等待电脑播放声音（确认电脑正在播放音频）"
            isSpeakerActive -> "已连接，等待电脑声音传入 · 实体音量键可直接调音量"
            else -> "开启后，电脑声音将实时传到手机/平板播放"
        }
        AudioDirectionCard(
            iconText = "🔊",
            title = "手机当音响",
            subtitle = speakerSubtitle,
            accentColor = AccentBlue,
            active = isSpeakerActive,
            connected = connected,
            muted = isSpeakerMuted,
            level = if (isSpeakerActive && connected && !isSpeakerMuted) localSpeakerLevel else 0f,
            compact = isMini,
            onToggleEnabled = { wantOn ->
                if (wantOn && !connected) {
                    onOpenConnectDialog()
                } else {
                    onSetSpeakerEnabled(wantOn)
                }
            },
            onToggleMute = onToggleSpeakerMute,
        )

        // Duplex friendly tip when both switches are ON
        if (isMicActive && isSpeakerActive) {
            Surface(
                color = SurfaceElevated.copy(alpha = 0.7f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "💡 麦克风和音响已同时开启（两路独立运行）。外放时如听到回声，建议佩戴耳机或适当降低音量。",
                    color = TextSecondary,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        // ============================================================
        // Collapsed Advanced & Troubleshooting Drawer
        // ============================================================
        if (!isMini) {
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
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showAdvanced = !showAdvanced },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "高级设置与故障排查",
                            color = TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (showAdvanced) "收起 ▲" else "展开 ▼",
                            color = AccentBlue,
                            fontSize = 11.sp,
                        )
                    }

                    if (showAdvanced) {
                        // Transport selector (UDP vs WS)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MicTransportMode.entries.forEach { mode ->
                                val sel = config.micTransport == mode
                                Surface(
                                    color = if (sel) AccentBlue.copy(alpha = 0.2f) else SurfaceElevated,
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

                        // Simple 2-option buffer preset (Smooth 65ms vs Extra Stable 120ms)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf(65 to "音响缓冲: 流畅 (65ms)", 120 to "音响缓冲: 超稳 (120ms)").forEach { (ms, label) ->
                                val sel = (ms == 65 && config.speakerBufferMs < 95) || (ms == 120 && config.speakerBufferMs >= 95)
                                Surface(
                                    color = if (sel) AccentBlue.copy(alpha = 0.2f) else SurfaceElevated,
                                    shape = RoundedCornerShape(9.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .border(1.dp, if (sel) AccentBlue else BorderSubtle, RoundedCornerShape(9.dp))
                                        .clickable { onUpdateSpeakerBufferMs(ms) },
                                ) {
                                    Text(
                                        text = label,
                                        color = if (sel) AccentBlue else TextSecondary,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(vertical = 7.dp),
                                    )
                                }
                            }
                        }

                        // PC Device Routers
                        if (connected) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("电脑麦克风设备", color = TextSecondary, fontSize = 11.sp)
                                    Text(
                                        text = vmic.deviceName.ifBlank { "未检测到虚拟声卡" },
                                        color = TextPrimary,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                OutlinedButton(onClick = { showMicDevicePicker = true }, modifier = Modifier.height(32.dp)) {
                                    Text("切换", fontSize = 11.sp)
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("电脑声音来源", color = TextSecondary, fontSize = 11.sp)
                                    Text(
                                        text = spk.deviceName.ifBlank { "系统默认播放设备" },
                                        color = TextPrimary,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                OutlinedButton(onClick = { showSpeakerDevicePicker = true }, modifier = Modifier.height(32.dp)) {
                                    Text("切换", fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showMicDevicePicker) {
        SimpleDevicePickerDialog(
            title = "选择电脑虚拟麦克风设备",
            items = vmic.devices.map { Triple(it.name, "${it.hostapi} · ${it.defaultSampleRate}Hz", it.isVirtualCable) },
            selectedName = vmic.deviceName,
            tagLabel = "虚拟声卡",
            onRefresh = onRefreshMicDevices,
            onSelect = {
                onSelectMicDevice(it)
                showMicDevicePicker = false
            },
            onDismiss = { showMicDevicePicker = false },
        )
    }

    if (showSpeakerDevicePicker) {
        SimpleDevicePickerDialog(
            title = "选择电脑声音采集来源",
            items = spk.devices.map { Triple(it.name, "${it.defaultSampleRate}Hz · ${it.maxInputChannels}ch", it.isDefault) },
            selectedName = spk.deviceName,
            tagLabel = "系统默认",
            onRefresh = onRefreshSpeakerDevices,
            onSelect = {
                onSelectSpeakerDevice(it)
                showSpeakerDevicePicker = false
            },
            onDismiss = { showSpeakerDevicePicker = false },
        )
    }
}

@Composable
private fun AudioDirectionCard(
    iconText: String,
    title: String,
    subtitle: String,
    accentColor: Color,
    active: Boolean,
    connected: Boolean,
    muted: Boolean,
    level: Float,
    compact: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleMute: () -> Unit,
) {
    val borderColor = when {
        active && !connected -> AccentAmber.copy(alpha = 0.65f)
        active && muted -> AccentRed.copy(alpha = 0.65f)
        active -> accentColor.copy(alpha = 0.75f)
        else -> BorderSubtle
    }

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, borderColor, RoundedCornerShape(18.dp)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = if (compact) 11.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(if (compact) 38.dp else 44.dp)
                        .clip(CircleShape)
                        .background(
                            if (active && !muted) accentColor.copy(alpha = 0.22f)
                            else SurfaceElevated
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = iconText, fontSize = if (compact) 18.sp else 21.sp)
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        color = TextPrimary,
                        fontSize = if (compact) 15.sp else 17.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = subtitle,
                        color = if (active && muted) AccentRed else TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Switch(
                    checked = active,
                    onCheckedChange = onToggleEnabled,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = accentColor,
                    ),
                )
            }

            // Live VU Bar + Independent Mute button (only shown when this direction is ON)
            if (active) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SimpleVuBar(
                        level = level,
                        active = active && connected && !muted,
                        accentColor = accentColor,
                        modifier = Modifier
                            .weight(1f)
                            .height(12.dp),
                    )
                    Surface(
                        color = if (muted) AccentRed.copy(alpha = 0.22f) else SurfaceElevated,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .border(
                                1.dp,
                                if (muted) AccentRed else BorderSubtle,
                                RoundedCornerShape(10.dp),
                            )
                            .clickable { onToggleMute() },
                    ) {
                        Text(
                            text = if (muted) "取消静音" else "静音",
                            color = if (muted) AccentRed else TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SimpleVuBar(
    level: Float,
    active: Boolean,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val segments = 20
    val clamped = level.coerceIn(0f, 1f)
    Canvas(modifier = modifier) {
        val gap = 4.dp.toPx()
        val segW = ((size.width - gap * (segments - 1)) / segments).coerceAtLeast(2f)
        val litCount = if (active) (clamped * segments).toInt() else 0
        for (i in 0 until segments) {
            val lit = i < litCount
            val color = when {
                !lit -> SurfaceElevated
                i >= (segments * 0.85f).toInt() -> AccentRed
                i >= (segments * 0.65f).toInt() -> AccentAmber
                else -> accentColor
            }
            drawRoundRect(
                color = color,
                topLeft = Offset(i * (segW + gap), 0f),
                size = Size(segW, size.height),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
            )
        }
    }
}

@Composable
private fun SimpleDevicePickerDialog(
    title: String,
    items: List<Triple<String, String, Boolean>>,
    selectedName: String,
    tagLabel: String,
    onRefresh: () -> Unit,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceDark,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                IconButton(onClick = onRefresh, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = AccentBlue)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (items.isEmpty()) {
                    Text("暂无可用设备，请点击右上角刷新。", color = TextSecondary, fontSize = 13.sp)
                } else {
                    items.forEach { (name, detail, isTagged) ->
                        val selected = name.equals(selectedName, ignoreCase = true)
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
                                .clickable { onSelect(name) },
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = name,
                                        color = if (selected) AccentBlue else TextPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = if (selected || isTagged) FontWeight.SemiBold else FontWeight.Normal,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (isTagged) {
                                        Text(tagLabel, color = AccentGreen, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                Text(detail, color = TextSecondary, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}
