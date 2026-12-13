package com.viberemote.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.viberemote.app.audio.ScreenPowerState
import com.viberemote.app.model.ConnectionConfig
import com.viberemote.app.model.DiscoveredHost
import com.viberemote.app.model.MicAudioProfile
import com.viberemote.app.model.MicScreenOffPolicy
import com.viberemote.app.model.MicTransportMode
import com.viberemote.app.model.WirelessAudioRole
import com.viberemote.app.network.ConnectionState
import com.viberemote.app.network.ServerStatus

@Composable
fun MainScreen(
    config: ConnectionConfig,
    status: ServerStatus,
    isRecording: Boolean,
    waitingEditTranscript: Boolean,
    pendingEditText: String?,
    stealthMode: Boolean,
    isMultiWindow: Boolean,
    screenPower: ScreenPowerState,
    workMode: AppWorkMode,
    onWorkModeChange: (AppWorkMode) -> Unit,
    isMicStreaming: Boolean,
    isSpeakerStreaming: Boolean,
    isAudioMuted: Boolean,
    localMicLevel: Float,
    localSpeakerLevel: Float,
    activeMicSampleRate: Int,
    onSelectAudioRole: (WirelessAudioRole) -> Unit,
    onStartAudio: () -> Unit,
    onStopAudio: () -> Unit,
    onToggleAudioMute: () -> Unit,
    onSelectMicDevice: (String) -> Unit,
    onRefreshMicDevices: () -> Unit,
    onSelectSpeakerDevice: (String) -> Unit,
    onRefreshSpeakerDevices: () -> Unit,
    onUpdateMicGain: (Float) -> Unit,
    onUpdateMicNoiseGate: (Boolean, Float) -> Unit,
    onUpdateMicJitterBufferMs: (Int) -> Unit,
    onUpdateSpeakerVolume: (Float) -> Unit,
    onUpdateSpeakerChannels: (Int) -> Unit,
    onUpdateSpeakerBufferMs: (Int) -> Unit,
    onSelectMicAudioProfile: (MicAudioProfile) -> Unit,
    onSelectMicTransport: (MicTransportMode) -> Unit,
    onSelectMicScreenOffPolicy: (MicScreenOffPolicy) -> Unit,
    onToggleStealth: () -> Unit,
    onToggleAutoEnter: () -> Unit,
    onToggleLlmPolish: () -> Unit,
    onOpenConfig: () -> Unit,
    showConnectDialog: Boolean,
    onDismissConnectDialog: () -> Unit,
    onDiscoverHosts: suspend (Int) -> List<DiscoveredHost>,
    onSaveAndConnect: (ConnectionConfig) -> Unit,
    onMove: (Float, Float) -> Unit,
    onScroll: (Float, Float) -> Unit,
    onClick: (String, String) -> Unit,
    onSendKeys: (List<String>) -> Unit,
    onSendText: (String, Boolean) -> Unit,
    onRequestEditText: (String) -> Unit,
    onDismissEditText: () -> Unit,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onStopRecordingForEdit: () -> Unit,
    onCancelRecording: () -> Unit,
    onTapFeedback: () -> Unit,
) {
    var directInput by remember { mutableStateOf("") }
    var showDirectInput by remember { mutableStateOf(false) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var gestureZone by remember { mutableStateOf(VoiceGestureZone.SEND) }
    var lastSupportedDualPane by remember { mutableStateOf<Boolean?>(null) }

    val startRecState by rememberUpdatedState(onStartRecording)
    val stopRecState by rememberUpdatedState(onStopRecording)
    val stopEditState by rememberUpdatedState(onStopRecordingForEdit)
    val cancelRecState by rememberUpdatedState(onCancelRecording)
    val tapFeedbackState by rememberUpdatedState(onTapFeedback)
    val toggleStealthState by rememberUpdatedState(onToggleStealth)

    val dotColor = when (status.connectionState) {
        ConnectionState.CONNECTED -> AccentGreen
        ConnectionState.CONNECTING -> AccentAmber
        ConnectionState.DISCONNECTED -> AccentRed
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val screenState = rememberAdaptiveScreenState(
            maxWidth = maxWidth,
            maxHeight = maxHeight,
            isMultiWindow = isMultiWindow,
        )

        // Automatically adapt work mode when rotating between tablet landscape and portrait/split-screen
        val isAnyAudioActive = isMicStreaming || isSpeakerStreaming
        LaunchedEffect(screenState.supportsDualPane) {
            val prev = lastSupportedDualPane
            lastSupportedDualPane = screenState.supportsDualPane
            if (screenState.supportsDualPane && (prev == null || prev == false)) {
                onWorkModeChange(AppWorkMode.DUAL_PANE)
            } else if (!screenState.supportsDualPane && workMode == AppWorkMode.DUAL_PANE) {
                onWorkModeChange(if (isAnyAudioActive) AppWorkMode.WIRELESS_MIC else AppWorkMode.TOUCHPAD)
            }
        }

        val effectiveMode = if (workMode == AppWorkMode.DUAL_PANE && !screenState.supportsDualPane) {
            if (isAnyAudioActive) AppWorkMode.WIRELESS_MIC else AppWorkMode.TOUCHPAD
        } else {
            workMode
        }

        val isMini = screenState.layoutClass == ScreenLayoutClass.MINI_SPLIT
        val horizontalPad = when (screenState.layoutClass) {
            ScreenLayoutClass.TABLET_LANDSCAPE -> 18.dp
            ScreenLayoutClass.TABLET_PORTRAIT -> 20.dp
            ScreenLayoutClass.MINI_SPLIT -> 8.dp
            else -> 12.dp
        }
        val verticalGap = if (isMini) 5.dp else 8.dp

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(BgDark),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (screenState.layoutClass == ScreenLayoutClass.TABLET_PORTRAIT) {
                            Modifier.widthIn(max = 760.dp)
                        } else {
                            Modifier
                        }
                    )
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = horizontalPad, vertical = if (isMini) 5.dp else 8.dp),
                verticalArrangement = Arrangement.spacedBy(verticalGap),
            ) {
                // 1. Adaptive Top Status Bar + Mode Switcher
                TopStatusHeader(
                    config = config,
                    status = status,
                    dotColor = dotColor,
                    screenState = screenState,
                    effectiveMode = effectiveMode,
                    isMicStreaming = isMicStreaming,
                    isSpeakerStreaming = isSpeakerStreaming,
                    isAudioMuted = isAudioMuted,
                    onWorkModeChange = onWorkModeChange,
                    onToggleAudioMute = onToggleAudioMute,
                    onOpenConfig = onOpenConfig,
                )

                // 2. Main Adaptive Workspace Content
                when (effectiveMode) {
                    AppWorkMode.DUAL_PANE -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            // Left pane: Full Touchpad + Vibe Coding Macro Deck + PTT
                            TouchpadWorkspace(
                                modifier = Modifier
                                    .weight(1.12f)
                                    .fillMaxHeight(),
                                config = config,
                                status = status,
                                screenState = screenState,
                                isRecording = isRecording,
                                stealthMode = stealthMode,
                                showDirectInput = showDirectInput,
                                directInput = directInput,
                                onDirectInputChange = { directInput = it },
                                onToggleDirectInput = { showDirectInput = !showDirectInput },
                                onToggleAutoEnter = onToggleAutoEnter,
                                onToggleLlmPolish = onToggleLlmPolish,
                                onToggleStealth = onToggleStealth,
                                onOpenHistory = { showHistoryDialog = true },
                                onRequestEditText = onRequestEditText,
                                onMove = onMove,
                                onScroll = onScroll,
                                onClick = onClick,
                                onSendKeys = onSendKeys,
                                onSendText = onSendText,
                                onTapFeedback = onTapFeedback,
                                startRecState = startRecState,
                                stopRecState = stopRecState,
                                stopEditState = stopEditState,
                                cancelRecState = cancelRecState,
                                tapFeedbackState = tapFeedbackState,
                                onGestureZoneChange = { gestureZone = it },
                            )

                            // Right pane: Wireless Audio Studio Console (Mic / Speaker / Duplex)
                            WirelessMicPanel(
                                modifier = Modifier
                                    .weight(0.88f)
                                    .fillMaxHeight(),
                                config = config,
                                status = status,
                                screenState = screenState,
                                screenPower = screenPower,
                                isMicStreaming = isMicStreaming,
                                isSpeakerStreaming = isSpeakerStreaming,
                                isAudioMuted = isAudioMuted,
                                localMicLevel = localMicLevel,
                                localSpeakerLevel = localSpeakerLevel,
                                activeSampleRate = activeMicSampleRate,
                                onSelectAudioRole = onSelectAudioRole,
                                onStartAudio = onStartAudio,
                                onStopAudio = onStopAudio,
                                onToggleMute = onToggleAudioMute,
                                onSelectMicDevice = onSelectMicDevice,
                                onRefreshMicDevices = onRefreshMicDevices,
                                onSelectSpeakerDevice = onSelectSpeakerDevice,
                                onRefreshSpeakerDevices = onRefreshSpeakerDevices,
                                onUpdateGain = onUpdateMicGain,
                                onUpdateNoiseGate = onUpdateMicNoiseGate,
                                onUpdateJitterBufferMs = onUpdateMicJitterBufferMs,
                                onUpdateSpeakerVolume = onUpdateSpeakerVolume,
                                onUpdateSpeakerChannels = onUpdateSpeakerChannels,
                                onUpdateSpeakerBufferMs = onUpdateSpeakerBufferMs,
                                onSelectAudioProfile = onSelectMicAudioProfile,
                                onSelectTransport = onSelectMicTransport,
                                onSelectScreenOffPolicy = onSelectMicScreenOffPolicy,
                                onOpenConnectDialog = onOpenConfig,
                            )
                        }
                    }

                    AppWorkMode.WIRELESS_MIC -> {
                        WirelessMicPanel(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            config = config,
                            status = status,
                            screenState = screenState,
                            screenPower = screenPower,
                            isMicStreaming = isMicStreaming,
                            isSpeakerStreaming = isSpeakerStreaming,
                            isAudioMuted = isAudioMuted,
                            localMicLevel = localMicLevel,
                            localSpeakerLevel = localSpeakerLevel,
                            activeSampleRate = activeMicSampleRate,
                            onSelectAudioRole = onSelectAudioRole,
                            onStartAudio = onStartAudio,
                            onStopAudio = onStopAudio,
                            onToggleMute = onToggleAudioMute,
                            onSelectMicDevice = onSelectMicDevice,
                            onRefreshMicDevices = onRefreshMicDevices,
                            onSelectSpeakerDevice = onSelectSpeakerDevice,
                            onRefreshSpeakerDevices = onRefreshSpeakerDevices,
                            onUpdateGain = onUpdateMicGain,
                            onUpdateNoiseGate = onUpdateMicNoiseGate,
                            onUpdateJitterBufferMs = onUpdateMicJitterBufferMs,
                            onUpdateSpeakerVolume = onUpdateSpeakerVolume,
                            onUpdateSpeakerChannels = onUpdateSpeakerChannels,
                            onUpdateSpeakerBufferMs = onUpdateSpeakerBufferMs,
                            onSelectAudioProfile = onSelectMicAudioProfile,
                            onSelectTransport = onSelectMicTransport,
                            onSelectScreenOffPolicy = onSelectMicScreenOffPolicy,
                            onOpenConnectDialog = onOpenConfig,
                        )
                    }

                    AppWorkMode.TOUCHPAD -> {
                        TouchpadWorkspace(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            config = config,
                            status = status,
                            screenState = screenState,
                            isRecording = isRecording,
                            stealthMode = stealthMode,
                            showDirectInput = showDirectInput,
                            directInput = directInput,
                            onDirectInputChange = { directInput = it },
                            onToggleDirectInput = { showDirectInput = !showDirectInput },
                            onToggleAutoEnter = onToggleAutoEnter,
                            onToggleLlmPolish = onToggleLlmPolish,
                            onToggleStealth = onToggleStealth,
                            onOpenHistory = { showHistoryDialog = true },
                            onRequestEditText = onRequestEditText,
                            onMove = onMove,
                            onScroll = onScroll,
                            onClick = onClick,
                            onSendKeys = onSendKeys,
                            onSendText = onSendText,
                            onTapFeedback = onTapFeedback,
                            startRecState = startRecState,
                            stopRecState = stopRecState,
                            stopEditState = stopEditState,
                            cancelRecState = cancelRecState,
                            tapFeedbackState = tapFeedbackState,
                            onGestureZoneChange = { gestureZone = it },
                        )
                    }
                }
            }

            // WeChat-style live transcript + up-left Cancel / up-right Edit overlay
            if ((isRecording || waitingEditTranscript) && !stealthMode) {
                VoiceRecordingOverlay(
                    zone = gestureZone,
                    partialText = status.partialTranscript,
                    isTranscribingForEdit = waitingEditTranscript && !isRecording,
                )
            }

            // Full-black OLED pseudo-sleep overlay: blocks accidental touches while keeping volume keys & mic live
            if (stealthMode) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onDoubleTap = { toggleStealthState() },
                            )
                        }
                        .statusBarsPadding()
                        .padding(24.dp),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val stealthHint = when {
                            isAnyAudioActive && isAudioMuted -> "🔇 无线音频已静音\n双击屏幕任意位置退出黑屏"
                            isMicStreaming && isSpeakerStreaming -> "🎧 双向耳麦黑屏运行中（按音量-切换静音）\n双击屏幕任意位置退出黑屏"
                            isSpeakerStreaming -> "🔊 无线音响黑屏播放中（系统音量键调音量）\n双击屏幕任意位置退出黑屏"
                            isMicStreaming -> "● 无线麦克风黑屏收音中（按音量-一键静音）\n双击屏幕任意位置退出黑屏"
                            isRecording -> "● 正在盲操录音（松开音量-发送）"
                            else -> "黑屏盲操已开启 · 按住「音量-」说话\n双击屏幕任意位置退出"
                        }
                        Text(
                            text = stealthHint,
                            color = when {
                                isRecording -> AccentRed.copy(alpha = 0.85f)
                                isAnyAudioActive && !isAudioMuted -> AccentGreen.copy(alpha = 0.85f)
                                isAnyAudioActive && isAudioMuted -> AccentAmber.copy(alpha = 0.85f)
                                else -> Color(0xFF3A3A3A)
                            },
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                            lineHeight = 18.sp,
                        )
                    }
                }
            }
        }
    }

    if (showConnectDialog) {
        ConnectDialog(
            initialConfig = config,
            onDiscoverHosts = onDiscoverHosts,
            onDismiss = onDismissConnectDialog,
            onApplyAndConnect = onSaveAndConnect,
        )
    }

    if (showHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showHistoryDialog = false },
            containerColor = SurfaceDark,
            title = {
                Text("最近语音历史（点击重新发送到电脑）", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    status.history.forEachIndexed { idx, item ->
                        Surface(
                            color = SurfaceElevated,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSendText(item, config.autoEnter)
                                    showHistoryDialog = false
                                },
                        ) {
                            Text(
                                text = "${idx + 1}. $item",
                                color = TextPrimary,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showHistoryDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }

    if (pendingEditText != null) {
        EditTranscriptDialog(
            initialText = pendingEditText,
            initialAutoEnter = config.autoEnter,
            onDismiss = onDismissEditText,
            onSend = { edited, autoEnter ->
                onSendText(edited, autoEnter)
                onDismissEditText()
            },
        )
    }
}

@Composable
private fun TopStatusHeader(
    config: ConnectionConfig,
    status: ServerStatus,
    dotColor: Color,
    screenState: AdaptiveScreenState,
    effectiveMode: AppWorkMode,
    isMicStreaming: Boolean,
    isSpeakerStreaming: Boolean,
    isAudioMuted: Boolean,
    onWorkModeChange: (AppWorkMode) -> Unit,
    onToggleAudioMute: () -> Unit,
    onOpenConfig: () -> Unit,
) {
    val isMini = screenState.layoutClass == ScreenLayoutClass.MINI_SPLIT
    val isAnyAudioActive = isMicStreaming || isSpeakerStreaming
    val availableModes = if (screenState.supportsDualPane) {
        listOf(AppWorkMode.DUAL_PANE, AppWorkMode.WIRELESS_MIC, AppWorkMode.TOUCHPAD)
    } else {
        listOf(AppWorkMode.TOUCHPAD, AppWorkMode.WIRELESS_MIC)
    }

    Column(verticalArrangement = Arrangement.spacedBy(if (isMini) 4.dp else 6.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(SurfaceDark)
                .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = if (isMini) 5.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable { onOpenConfig() },
            ) {
                Text(
                    text = status.statusMessage,
                    color = TextPrimary,
                    fontSize = if (isMini) 12.sp else 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!isMini) {
                    Text(
                        text = "${screenState.badgeLabel} · " + when {
                            isAnyAudioActive && isAudioMuted -> "无线音频已静音"
                            isMicStreaming && isSpeakerStreaming -> "双向耳麦 LIVE"
                            isSpeakerStreaming -> "无线音响 LIVE"
                            isMicStreaming -> "无线麦 LIVE"
                            config.volumeKeyBlindMode -> "音量-说话 · 音量+${config.volumeUpAction.label.substringBefore(" ")}"
                            else -> "音量键盲操已关"
                        },
                        color = TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Inline mode segmented switcher on wide / tablet screens
            if (screenState.supportsDualPane) {
                Row(
                    modifier = Modifier
                        .padding(horizontal = 8.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(BgDark)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    availableModes.forEach { mode ->
                        val selected = effectiveMode == mode
                        Surface(
                            color = if (selected) AccentBlue else Color.Transparent,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.clickable { onWorkModeChange(mode) },
                        ) {
                            Text(
                                text = mode.label,
                                color = if (selected) Color.White else TextSecondary,
                                fontSize = 11.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }

            if (isAnyAudioActive) {
                val pillColor = when {
                    isAudioMuted -> AccentRed
                    isMicStreaming && isSpeakerStreaming -> Color(0xFF8B5CF6)
                    isSpeakerStreaming -> AccentBlue
                    else -> AccentGreen
                }
                val pillText = when {
                    isAudioMuted -> "🔇 静音"
                    isMicStreaming && isSpeakerStreaming -> "🎧 耳麦"
                    isSpeakerStreaming -> "🔊 音响"
                    else -> "🎙 LIVE"
                }
                Surface(
                    color = pillColor.copy(alpha = 0.2f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .padding(end = 4.dp)
                        .border(1.dp, pillColor.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
                        .clickable { onToggleAudioMute() },
                ) {
                    Text(
                        text = pillText,
                        color = pillColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            IconButton(onClick = onOpenConfig, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.Settings, contentDescription = "设置", tint = TextPrimary)
            }
        }

        // Mode switcher row on non-dual-pane screens (phone / tablet portrait / mini split)
        if (!screenState.supportsDualPane) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(SurfaceDark)
                    .border(1.dp, BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                availableModes.forEach { mode ->
                    val selected = effectiveMode == mode
                    val label = if (mode == AppWorkMode.WIRELESS_MIC && isAnyAudioActive) {
                        when {
                            isAudioMuted -> "麦 / 音响 (静音)"
                            isMicStreaming && isSpeakerStreaming -> "🎧 麦+音响 ● LIVE"
                            isSpeakerStreaming -> "🔊 音响 ● LIVE"
                            else -> "🎙 麦克风 ● LIVE"
                        }
                    } else {
                        mode.label
                    }
                    Surface(
                        color = if (selected) AccentBlue else Color.Transparent,
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier
                            .weight(1f)
                            .clickable { onWorkModeChange(mode) },
                    ) {
                        Text(
                            text = label,
                            color = if (selected) Color.White else TextSecondary,
                            fontSize = if (isMini) 11.sp else 12.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = if (isMini) 5.dp else 7.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TouchpadWorkspace(
    modifier: Modifier,
    config: ConnectionConfig,
    status: ServerStatus,
    screenState: AdaptiveScreenState,
    isRecording: Boolean,
    stealthMode: Boolean,
    showDirectInput: Boolean,
    directInput: String,
    onDirectInputChange: (String) -> Unit,
    onToggleDirectInput: () -> Unit,
    onToggleAutoEnter: () -> Unit,
    onToggleLlmPolish: () -> Unit,
    onToggleStealth: () -> Unit,
    onOpenHistory: () -> Unit,
    onRequestEditText: (String) -> Unit,
    onMove: (Float, Float) -> Unit,
    onScroll: (Float, Float) -> Unit,
    onClick: (String, String) -> Unit,
    onSendKeys: (List<String>) -> Unit,
    onSendText: (String, Boolean) -> Unit,
    onTapFeedback: () -> Unit,
    startRecState: () -> Unit,
    stopRecState: () -> Unit,
    stopEditState: () -> Unit,
    cancelRecState: () -> Unit,
    tapFeedbackState: () -> Unit,
    onGestureZoneChange: (VoiceGestureZone) -> Unit,
) {
    val isCompactLandscape = screenState.layoutClass == ScreenLayoutClass.COMPACT_LANDSCAPE
    val isMini = screenState.layoutClass == ScreenLayoutClass.MINI_SPLIT

    if (isCompactLandscape) {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TouchpadSurface(
                modifier = Modifier
                    .weight(1.15f)
                    .fillMaxHeight(),
                sensitivity = config.sensitivity,
                naturalScroll = config.naturalScroll,
                enabled = !stealthMode,
                isRecording = isRecording,
                onMove = onMove,
                onScroll = onScroll,
                onClick = onClick,
                onTapFeedback = onTapFeedback,
            )
            Column(
                modifier = Modifier
                    .weight(0.85f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ToggleChip("回车", config.autoEnter, AccentBlue, onToggleAutoEnter)
                    ToggleChip("黑屏", stealthMode, AccentAmber, onToggleStealth)
                    ToggleChip("打字", showDirectInput, AccentGreen, onToggleDirectInput)
                }
                MacroDeckSection(
                    compact = true,
                    onClick = onClick,
                    onSendKeys = onSendKeys,
                    onTapFeedback = onTapFeedback,
                )
                Spacer(modifier = Modifier.weight(1f))
                PushToTalkButton(
                    status = status,
                    isRecording = isRecording,
                    heightDp = 48,
                    startRecState = startRecState,
                    stopRecState = stopRecState,
                    stopEditState = stopEditState,
                    cancelRecState = cancelRecState,
                    tapFeedbackState = tapFeedbackState,
                    onGestureZoneChange = onGestureZoneChange,
                )
            }
        }
        return
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(if (isMini) 5.dp else 8.dp),
    ) {
        // Toggle pills bar
        if (!isMini) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ToggleChip(
                    label = "自动回车",
                    active = config.autoEnter,
                    activeColor = AccentBlue,
                    onClick = onToggleAutoEnter,
                )
                ToggleChip(
                    label = if (status.llmPolishAvailable) "AI润色" else "AI润色(未配)",
                    active = config.llmPolish && status.llmPolishAvailable,
                    activeColor = Color(0xFF8B5CF6),
                    onClick = onToggleLlmPolish,
                )
                ToggleChip(
                    label = "黑屏盲操",
                    active = stealthMode,
                    activeColor = AccentAmber,
                    onClick = onToggleStealth,
                )
                ToggleChip(
                    label = "打字框",
                    active = showDirectInput,
                    activeColor = AccentGreen,
                    onClick = onToggleDirectInput,
                )
            }
        }

        // Recent transcript preview + 1-tap Undo + History (last 10)
        if (!isMini && (status.lastTranscript.isNotBlank() || status.history.isNotEmpty())) {
            Surface(
                color = SurfaceElevated.copy(alpha = 0.75f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = status.lastTranscript.ifBlank { status.history.firstOrNull().orEmpty() },
                        color = TextSecondary,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .clickable {
                                val txt = status.lastTranscript.ifBlank { status.history.firstOrNull().orEmpty() }
                                if (txt.isNotBlank()) onRequestEditText(txt)
                            },
                    )
                    MiniActionPill("撤回", AccentRed) {
                        onSendKeys(listOf("ctrl", "z"))
                        onTapFeedback()
                    }
                    if (status.history.isNotEmpty()) {
                        MiniActionPill("历史(${status.history.size})", AccentBlue) {
                            onOpenHistory()
                        }
                    }
                }
            }
        }

        // Large touchpad area
        TouchpadSurface(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            sensitivity = config.sensitivity,
            naturalScroll = config.naturalScroll,
            enabled = !stealthMode,
            isRecording = isRecording,
            onMove = onMove,
            onScroll = onScroll,
            onClick = onClick,
            onTapFeedback = onTapFeedback,
        )

        // Optional direct text input
        if (showDirectInput) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = directInput,
                    onValueChange = onDirectInputChange,
                    placeholder = { Text("可用手机输入法打字/语音后直发电脑", fontSize = 13.sp) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = AccentBlue,
                        unfocusedBorderColor = BorderSubtle,
                    ),
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        if (directInput.isNotBlank()) {
                            onSendText(directInput, config.autoEnter)
                            onDirectInputChange("")
                        }
                    },
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(AccentBlue),
                ) {
                    Icon(Icons.Default.Send, contentDescription = "发送", tint = Color.White)
                }
            }
        }

        // Macro Deck
        if (isMini) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                MacroKeyButton("左键", Modifier.weight(1f), heightDp = 34) { onClick("left", "click"); onTapFeedback() }
                MacroKeyButton("右键", Modifier.weight(1f), heightDp = 34) { onClick("right", "click"); onTapFeedback() }
                MacroKeyButton("Enter", Modifier.weight(1f), highlight = true, heightDp = 34) { onSendKeys(listOf("enter")); onTapFeedback() }
                MacroKeyButton("撤销", Modifier.weight(0.9f), heightDp = 34) { onSendKeys(listOf("ctrl", "z")); onTapFeedback() }
            }
        } else {
            MacroDeckSection(
                compact = false,
                onClick = onClick,
                onSendKeys = onSendKeys,
                onTapFeedback = onTapFeedback,
            )
        }

        // Big thumb Push-to-Talk button
        PushToTalkButton(
            status = status,
            isRecording = isRecording,
            heightDp = if (isMini) 46 else 58,
            startRecState = startRecState,
            stopRecState = stopRecState,
            stopEditState = stopEditState,
            cancelRecState = cancelRecState,
            tapFeedbackState = tapFeedbackState,
            onGestureZoneChange = onGestureZoneChange,
        )
    }
}

@Composable
private fun MacroDeckSection(
    compact: Boolean,
    onClick: (String, String) -> Unit,
    onSendKeys: (List<String>) -> Unit,
    onTapFeedback: () -> Unit,
) {
    val h = if (compact) 34 else 40
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MacroKeyButton("左键", Modifier.weight(1.2f), heightDp = h) { onClick("left", "click"); onTapFeedback() }
            MacroKeyButton("右键", Modifier.weight(1.2f), heightDp = h) { onClick("right", "click"); onTapFeedback() }
            MacroKeyButton("Enter", Modifier.weight(1.1f), highlight = true, heightDp = h) { onSendKeys(listOf("enter")); onTapFeedback() }
            MacroKeyButton("撤销", Modifier.weight(1f), heightDp = h) { onSendKeys(listOf("ctrl", "z")); onTapFeedback() }
            MacroKeyButton("Esc", Modifier.weight(0.9f), heightDp = h) { onSendKeys(listOf("esc")); onTapFeedback() }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MacroKeyButton("Tab", Modifier.weight(1f), heightDp = h) { onSendKeys(listOf("tab")); onTapFeedback() }
            MacroKeyButton("退格", Modifier.weight(1f), heightDp = h) { onSendKeys(listOf("backspace")); onTapFeedback() }
            MacroKeyButton("Win+Tab", Modifier.weight(1.25f), highlight = true, heightDp = h) { onSendKeys(listOf("win", "tab")); onTapFeedback() }
            MacroKeyButton("Alt+Tab", Modifier.weight(1.15f), heightDp = h) { onSendKeys(listOf("alt", "tab")); onTapFeedback() }
            MacroKeyButton("Ctrl+↵", Modifier.weight(1.1f), heightDp = h) { onSendKeys(listOf("ctrl", "enter")); onTapFeedback() }
        }
    }
}

@Composable
private fun PushToTalkButton(
    status: ServerStatus,
    isRecording: Boolean,
    heightDp: Int,
    startRecState: () -> Unit,
    stopRecState: () -> Unit,
    stopEditState: () -> Unit,
    cancelRecState: () -> Unit,
    tapFeedbackState: () -> Unit,
    onGestureZoneChange: (VoiceGestureZone) -> Unit,
) {
    val pttBg = when {
        isRecording -> AccentRed
        status.voiceState == "transcribing" -> AccentAmber
        status.connectionState == ConnectionState.CONNECTED -> AccentBlue
        else -> SurfaceElevated
    }
    val pttText = when {
        isRecording -> "松开发送 · 左上取消 · 右上编辑"
        status.voiceState == "transcribing" -> "正在识别..."
        status.connectionState == ConnectionState.CONNECTED -> "按住说话  (左上取消 · 右上编辑)"
        else -> "未连接电脑 · 点右上角扫码配对"
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(pttBg)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val startPos = down.position
                    var currentZone = VoiceGestureZone.SEND
                    onGestureZoneChange(currentZone)
                    startRecState()

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                break
                            }
                            val dx = change.position.x - startPos.x
                            val dy = change.position.y - startPos.y
                            val nextZone = when {
                                dy < -80f && dx < -30f -> VoiceGestureZone.CANCEL
                                dy < -80f && dx > 30f -> VoiceGestureZone.EDIT
                                else -> VoiceGestureZone.SEND
                            }
                            if (nextZone != currentZone) {
                                currentZone = nextZone
                                onGestureZoneChange(nextZone)
                                tapFeedbackState()
                            }
                            change.consume()
                        }
                    } finally {
                        when (currentZone) {
                            VoiceGestureZone.CANCEL -> cancelRecState()
                            VoiceGestureZone.EDIT -> stopEditState()
                            VoiceGestureZone.SEND -> stopRecState()
                        }
                        onGestureZoneChange(VoiceGestureZone.SEND)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = pttText,
            color = if (status.voiceState == "transcribing") Color(0xFF111827) else Color.White,
            fontSize = if (heightDp < 50) 13.sp else 15.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun MiniActionPill(
    label: String,
    accent: Color,
    onClick: () -> Unit,
) {
    Surface(
        color = accent.copy(alpha = 0.18f),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier
            .border(1.dp, accent.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
            .clickable { onClick() },
    ) {
        Text(
            text = label,
            color = accent,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun ToggleChip(
    label: String,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
) {
    Surface(
        color = if (active) activeColor.copy(alpha = 0.22f) else SurfaceDark,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .border(
                width = 1.dp,
                color = if (active) activeColor else BorderSubtle,
                shape = RoundedCornerShape(10.dp),
            )
            .clickable { onClick() },
    ) {
        Text(
            text = label,
            color = if (active) activeColor else TextSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun MacroKeyButton(
    label: String,
    modifier: Modifier = Modifier,
    highlight: Boolean = false,
    heightDp: Int = 40,
    onClick: () -> Unit,
) {
    Surface(
        color = if (highlight) SurfaceElevated else SurfaceDark,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier
            .height(heightDp.dp)
            .border(
                1.dp,
                if (highlight) AccentBlue.copy(alpha = 0.7f) else BorderSubtle,
                RoundedCornerShape(10.dp),
            )
            .clickable { onClick() },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                color = if (highlight) AccentBlue else TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}
