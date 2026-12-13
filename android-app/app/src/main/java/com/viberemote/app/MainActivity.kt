package com.viberemote.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.viberemote.app.audio.AudioRecorder
import com.viberemote.app.audio.MicRuntimeBridge
import com.viberemote.app.audio.MicStreamService
import com.viberemote.app.audio.WirelessMicStreamer
import com.viberemote.app.audio.WirelessSpeakerPlayer
import com.viberemote.app.haptic.HapticHelper
import com.viberemote.app.model.ConfigStore
import com.viberemote.app.model.ConnectionConfig
import com.viberemote.app.model.MicAudioProfile
import com.viberemote.app.model.MicScreenOffPolicy
import com.viberemote.app.model.MicTransportMode
import com.viberemote.app.model.WirelessAudioRole
import com.viberemote.app.network.ConnectionState
import com.viberemote.app.network.RemoteClient
import com.viberemote.app.ui.AppWorkMode
import com.viberemote.app.ui.MainScreen
import com.viberemote.app.ui.VibeRemoteTheme

class MainActivity : ComponentActivity() {
    private lateinit var configStore: ConfigStore
    private lateinit var haptic: HapticHelper
    private lateinit var client: RemoteClient
    private lateinit var audioRecorder: AudioRecorder
    private lateinit var wirelessMicStreamer: WirelessMicStreamer
    private lateinit var wirelessSpeakerPlayer: WirelessSpeakerPlayer

    private val configState = mutableStateOf(ConnectionConfig())
    private val isRecordingState = mutableStateOf(false)
    private val waitingEditState = mutableStateOf(false)
    private val pendingEditTextState = mutableStateOf<String?>(null)
    private val stealthModeState = mutableStateOf(false)
    private val showConnectDialogState = mutableStateOf(false)
    private val isMultiWindowState = mutableStateOf(false)
    private val workModeState = mutableStateOf(AppWorkMode.TOUCHPAD)

    private val isMicStreamingState = mutableStateOf(false)
    private val isSpeakerStreamingState = mutableStateOf(false)
    private val isAudioMutedState = mutableStateOf(false)
    private val localMicLevelState = mutableFloatStateOf(0f)
    private val localSpeakerLevelState = mutableFloatStateOf(0f)
    private val activeMicSampleRateState = mutableIntStateOf(48000)

    private var pendingStartWirelessAudioAfterPermission = false

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val wantAudio = pendingStartWirelessAudioAfterPermission
        pendingStartWirelessAudioAfterPermission = false
        if (!granted) {
            Toast.makeText(this, "需要麦克风权限才能使用语音和无线麦克风", Toast.LENGTH_SHORT).show()
        } else if (wantAudio) {
            startWirelessAudio()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Foreground service still functions even if notification permission is declined */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Always route hardware volume keys to Media stream so tablet speaker volume is effortless
        volumeControlStream = AudioManager.STREAM_MUSIC
        isMultiWindowState.value = isInMultiWindowMode

        configStore = ConfigStore(this)
        haptic = HapticHelper(this)
        audioRecorder = AudioRecorder(lifecycleScope)
        wirelessMicStreamer = WirelessMicStreamer(lifecycleScope)
        wirelessSpeakerPlayer = WirelessSpeakerPlayer(lifecycleScope)

        client = RemoteClient(
            scope = lifecycleScope,
            onTranscriptPasted = {
                waitingEditState.value = false
                haptic.successDoublePulse()
            },
            onEditTranscript = { text ->
                runOnUiThread {
                    waitingEditState.value = false
                    pendingEditTextState.value = text
                    haptic.tick()
                }
            },
            onVoiceIdle = {
                waitingEditState.value = false
            },
            onServerError = { msg ->
                waitingEditState.value = false
                haptic.errorBuzz()
                runOnUiThread {
                    Toast.makeText(this, msg.ifBlank { "服务端出错" }, Toast.LENGTH_SHORT).show()
                }
            },
            onSpeakerBinaryPacket = { pkt ->
                wirelessSpeakerPlayer.enqueueWsPacket(pkt)
            },
            onRemoteAudioCommand = { action, devName ->
                runOnUiThread {
                    handleRemoteAudioCommand(action, devName)
                }
            },
        )

        val saved = configStore.load()
        configState.value = saved
        MicRuntimeBridge.screenOffPolicy = saved.micScreenOffPolicy
        bindAudioServiceCallbacks()

        if (saved.isValid) {
            client.connect(saved)
        } else {
            showConnectDialogState.value = true
        }

        setContent {
            VibeRemoteTheme {
                val cfg by configState
                val serverStatus by client.status.collectAsState()
                val screenPower by MicRuntimeBridge.screenPower.collectAsState()
                val isRec by isRecordingState
                val waitingEdit by waitingEditState
                val pendingEdit by pendingEditTextState
                val stealth by stealthModeState
                val showDlg by showConnectDialogState
                val multiWin by isMultiWindowState
                val mode by workModeState
                val micStreaming by isMicStreamingState
                val speakerStreaming by isSpeakerStreamingState
                val audioMuted by isAudioMutedState
                val micLevel by localMicLevelState
                val speakerLevel by localSpeakerLevelState
                val micSr by activeMicSampleRateState

                // Mirror PC-side mute toggle onto Android UI & local audio streams immediately
                LaunchedEffect(serverStatus.virtualMic.muted, serverStatus.wirelessSpeaker.muted) {
                    val pcMuted = when {
                        micStreaming && speakerStreaming ->
                            serverStatus.virtualMic.muted && serverStatus.wirelessSpeaker.muted
                        speakerStreaming -> serverStatus.wirelessSpeaker.muted
                        micStreaming -> serverStatus.virtualMic.muted
                        else -> false
                    }
                    if ((micStreaming || speakerStreaming) && pcMuted != audioMuted) {
                        isAudioMutedState.value = pcMuted
                        wirelessMicStreamer.isMuted = pcMuted
                        wirelessSpeakerPlayer.isMuted = pcMuted
                        if (pcMuted) {
                            localMicLevelState.floatValue = 0f
                            localSpeakerLevelState.floatValue = 0f
                        }
                        updateForegroundServiceNotification()
                    }
                }

                // Re-sync PC virtual mic if Wi-Fi briefly drops & reconnects
                LaunchedEffect(serverStatus.connectionState, serverStatus.virtualMic.active) {
                    if (
                        serverStatus.connectionState == ConnectionState.CONNECTED &&
                        micStreaming &&
                        !serverStatus.virtualMic.active
                    ) {
                        client.sendMicStart(
                            sampleRate = micSr,
                            transport = cfg.micTransport.wireValue,
                            deviceName = cfg.preferredMicDevice,
                            gain = cfg.micGain,
                            muted = audioMuted,
                            noiseGateEnabled = cfg.micNoiseGateEnabled,
                            noiseGateDb = cfg.micNoiseGateDb,
                            jitterBufferMs = cfg.micJitterBufferMs,
                        )
                    }
                }

                // Re-sync PC wireless speaker if Wi-Fi briefly drops & reconnects
                LaunchedEffect(serverStatus.connectionState, serverStatus.wirelessSpeaker.active) {
                    if (
                        serverStatus.connectionState == ConnectionState.CONNECTED &&
                        speakerStreaming &&
                        !serverStatus.wirelessSpeaker.active
                    ) {
                        client.sendSpeakerStart(
                            transport = cfg.micTransport.wireValue,
                            udpPort = wirelessSpeakerPlayer.localUdpPort,
                            channels = cfg.speakerChannels,
                            deviceName = cfg.preferredSpeakerDevice,
                            volume = cfg.speakerVolume,
                            muted = audioMuted,
                        )
                    }
                }

                MainScreen(
                    config = cfg,
                    status = serverStatus,
                    isRecording = isRec,
                    waitingEditTranscript = waitingEdit,
                    pendingEditText = pendingEdit,
                    stealthMode = stealth,
                    isMultiWindow = multiWin,
                    screenPower = screenPower,
                    workMode = mode,
                    onWorkModeChange = { next -> workModeState.value = next },
                    isMicStreaming = micStreaming,
                    isSpeakerStreaming = speakerStreaming,
                    isAudioMuted = audioMuted,
                    localMicLevel = micLevel,
                    localSpeakerLevel = speakerLevel,
                    activeMicSampleRate = micSr,
                    onSelectAudioRole = { role -> selectAudioRole(role) },
                    onStartAudio = { startWirelessAudio() },
                    onStopAudio = { stopWirelessAudio() },
                    onToggleAudioMute = { toggleWirelessAudioMute() },
                    onSelectMicDevice = { deviceName ->
                        val next = cfg.copy(preferredMicDevice = deviceName)
                        configState.value = next
                        configStore.save(next)
                        client.sendMicConfig(deviceName = deviceName)
                        updateForegroundServiceNotification()
                        haptic.tick()
                    },
                    onRefreshMicDevices = {
                        client.requestMicDevices()
                        haptic.tick()
                    },
                    onSelectSpeakerDevice = { deviceName ->
                        val next = cfg.copy(preferredSpeakerDevice = deviceName)
                        configState.value = next
                        configStore.save(next)
                        client.sendSpeakerConfig(deviceName = deviceName)
                        updateForegroundServiceNotification()
                        haptic.tick()
                    },
                    onRefreshSpeakerDevices = {
                        client.requestSpeakerDevices()
                        haptic.tick()
                    },
                    onUpdateMicGain = { gain ->
                        val next = cfg.copy(micGain = gain)
                        configState.value = next
                        configStore.save(next)
                        client.sendMicConfig(gain = gain)
                    },
                    onUpdateMicNoiseGate = { enabled, db ->
                        val next = cfg.copy(micNoiseGateEnabled = enabled, micNoiseGateDb = db)
                        configState.value = next
                        configStore.save(next)
                        client.sendMicConfig(noiseGateEnabled = enabled, noiseGateDb = db)
                    },
                    onUpdateMicJitterBufferMs = { ms ->
                        val next = cfg.copy(micJitterBufferMs = ms)
                        configState.value = next
                        configStore.save(next)
                        client.sendMicConfig(jitterBufferMs = ms)
                    },
                    onUpdateSpeakerVolume = { vol ->
                        val next = cfg.copy(speakerVolume = vol)
                        configState.value = next
                        configStore.save(next)
                        client.sendSpeakerConfig(volume = vol)
                    },
                    onUpdateSpeakerChannels = { ch ->
                        val next = cfg.copy(speakerChannels = ch)
                        configState.value = next
                        configStore.save(next)
                        client.sendSpeakerConfig(channels = ch)
                        haptic.tick()
                    },
                    onUpdateSpeakerBufferMs = { ms ->
                        val next = cfg.copy(speakerBufferMs = ms)
                        configState.value = next
                        configStore.save(next)
                        wirelessSpeakerPlayer.targetBufferMs = ms
                    },
                    onSelectMicAudioProfile = { profile -> updateMicAudioProfile(profile) },
                    onSelectMicTransport = { transport -> updateAudioTransport(transport) },
                    onSelectMicScreenOffPolicy = { policy ->
                        val next = cfg.copy(micScreenOffPolicy = policy)
                        configState.value = next
                        configStore.save(next)
                        MicRuntimeBridge.screenOffPolicy = policy
                        haptic.tick()
                    },
                    onToggleStealth = {
                        stealthModeState.value = !stealthModeState.value
                        applyBrightness(stealthModeState.value)
                        haptic.tick()
                    },
                    onToggleAutoEnter = {
                        val next = cfg.copy(autoEnter = !cfg.autoEnter)
                        configState.value = next
                        configStore.save(next)
                        haptic.tick()
                    },
                    onToggleLlmPolish = {
                        val next = cfg.copy(llmPolish = !cfg.llmPolish)
                        configState.value = next
                        configStore.save(next)
                        haptic.tick()
                    },
                    onOpenConfig = { showConnectDialogState.value = true },
                    showConnectDialog = showDlg,
                    onDismissConnectDialog = { showConnectDialogState.value = false },
                    onDiscoverHosts = { port -> client.discoverLanServers(port) },
                    onSaveAndConnect = { updated ->
                        configState.value = updated
                        configStore.save(updated)
                        MicRuntimeBridge.screenOffPolicy = updated.micScreenOffPolicy
                        showConnectDialogState.value = false
                        client.connect(updated)
                    },
                    onMove = { dx, dy -> client.sendMouseMove(dx, dy) },
                    onScroll = { dx, dy -> client.sendScroll(dx, dy) },
                    onClick = { btn, act -> client.sendClick(btn, act) },
                    onSendKeys = { keys -> client.sendKeys(keys) },
                    onSendText = { text, autoEnter ->
                        client.sendText(text, autoEnter)
                        haptic.tick()
                    },
                    onRequestEditText = { text -> pendingEditTextState.value = text },
                    onDismissEditText = { pendingEditTextState.value = null },
                    onStartRecording = { startVoiceCapture() },
                    onStopRecording = { stopVoiceCapture(editMode = false) },
                    onStopRecordingForEdit = { stopVoiceCapture(editMode = true) },
                    onCancelRecording = { cancelVoiceCapture() },
                    onTapFeedback = { haptic.tick() },
                )
            }
        }
    }

    private fun bindAudioServiceCallbacks() {
        MicRuntimeBridge.onNotificationToggleMute = {
            runOnUiThread { toggleWirelessAudioMute() }
        }
        MicRuntimeBridge.onNotificationStop = {
            runOnUiThread { stopWirelessAudio() }
        }
        MicRuntimeBridge.onScreenOffAutoMute = { muted ->
            runOnUiThread { setWirelessAudioMuted(muted, updateServiceNotification = false) }
        }
        MicRuntimeBridge.onScreenOffAutoStop = {
            runOnUiThread { stopWirelessAudio() }
        }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        isMultiWindowState.value = isInMultiWindowMode
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        isMultiWindowState.value = isInMultiWindowMode
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val cfg = configState.value
        // Always preserve native hardware volume keys unless user explicitly enables blind-mode
        // AND is currently on Touchpad-only mode without wireless audio active.
        val allowBlindVolumeKeys = cfg.volumeKeyBlindMode &&
            workModeState.value == AppWorkMode.TOUCHPAD &&
            !isSpeakerStreamingState.value &&
            !isMicStreamingState.value
        if (!allowBlindVolumeKeys) {
            return super.onKeyDown(keyCode, event)
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event?.repeatCount == 0) {
                    startVoiceCapture()
                }
                true
            }

            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (event?.repeatCount == 0) {
                    client.sendKeys(cfg.volumeUpAction.keys)
                    haptic.tick()
                }
                true
            }

            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val cfg = configState.value
        val allowBlindVolumeKeys = cfg.volumeKeyBlindMode &&
            workModeState.value == AppWorkMode.TOUCHPAD &&
            !isSpeakerStreamingState.value &&
            !isMicStreamingState.value
        if (!allowBlindVolumeKeys) {
            return super.onKeyUp(keyCode, event)
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                stopVoiceCapture()
                true
            }

            KeyEvent.KEYCODE_VOLUME_UP -> true
            else -> super.onKeyUp(keyCode, event)
        }
    }

    private fun handleRemoteAudioCommand(action: String, deviceName: String) {
        when (action) {
            "speaker_start" -> {
                val cur = configState.value
                val nextRole = if (isMicStreamingState.value) WirelessAudioRole.DUPLEX else WirelessAudioRole.SPEAKER_ONLY
                val updated = cur.copy(
                    audioRole = nextRole,
                    preferredSpeakerDevice = deviceName.ifBlank { cur.preferredSpeakerDevice },
                )
                configState.value = updated
                configStore.save(updated)
                if (!isSpeakerStreamingState.value) {
                    startWirelessAudio()
                }
            }

            "speaker_stop" -> {
                if (!isSpeakerStreamingState.value) return
                if (isMicStreamingState.value) {
                    // Keep mic running, only stop speaker stream
                    isSpeakerStreamingState.value = false
                    localSpeakerLevelState.floatValue = 0f
                    wirelessSpeakerPlayer.stop()
                    val updated = configState.value.copy(audioRole = WirelessAudioRole.MIC_ONLY)
                    configState.value = updated
                    configStore.save(updated)
                    updateForegroundServiceNotification()
                } else {
                    stopWirelessAudio(silentFeedback = true)
                }
            }
        }
    }

    private fun selectAudioRole(role: WirelessAudioRole) {
        val prev = configState.value.audioRole
        if (prev == role) return
        val wasRunning = isMicStreamingState.value || isSpeakerStreamingState.value
        val next = configState.value.copy(audioRole = role)
        configState.value = next
        configStore.save(next)
        haptic.tick()
        if (wasRunning) {
            stopWirelessAudio(silentFeedback = true)
            startWirelessAudio()
        }
    }

    private fun startWirelessAudio() {
        val cfg = configState.value
        val role = cfg.audioRole
        val wantMic = role == WirelessAudioRole.MIC_ONLY || role == WirelessAudioRole.DUPLEX
        val wantSpeaker = role == WirelessAudioRole.SPEAKER_ONLY || role == WirelessAudioRole.DUPLEX

        if (isMicStreamingState.value || isSpeakerStreamingState.value) {
            stopWirelessAudio(silentFeedback = true)
        }

        if (client.status.value.connectionState != ConnectionState.CONNECTED) {
            haptic.errorBuzz()
            showConnectDialogState.value = true
            return
        }

        if (wantMic) {
            val hasMic = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                pendingStartWirelessAudioAfterPermission = true
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val hasNotif = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasNotif) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        // Stop ASR voice-to-text capture if running so AudioRecord doesn't conflict
        if (wantMic && isRecordingState.value) {
            cancelVoiceCapture()
        }

        val transport = cfg.micTransport
        val displayDevice = when {
            wantMic && wantSpeaker -> "双向耳麦"
            wantSpeaker -> cfg.preferredSpeakerDevice.ifBlank { client.status.value.wirelessSpeaker.deviceName }
            else -> cfg.preferredMicDevice.ifBlank { client.status.value.virtualMic.deviceName }
        }
        MicRuntimeBridge.screenOffPolicy = cfg.micScreenOffPolicy
        MicRuntimeBridge.setAutoMutedByScreenOff(false)

        // Start foreground service with the exact required type(s) before opening mic/speaker
        MicStreamService.start(
            context = this,
            muted = false,
            deviceName = displayDevice,
            enableMic = wantMic,
            enableSpeaker = wantSpeaker,
        )

        isAudioMutedState.value = false
        var micOk = false
        var speakerOk = false

        if (wantMic) {
            wirelessMicStreamer.isMuted = false
            val profile = if (role == WirelessAudioRole.DUPLEX) {
                // Force hardware AEC/NS in duplex mode to prevent speaker-to-mic echo loop
                MicAudioProfile.VOICE_CLEAN
            } else {
                cfg.micAudioProfile
            }
            val startedRate = wirelessMicStreamer.start(
                profile = profile,
                onFrame = { pcm, sr, seq ->
                    if (transport == MicTransportMode.UDP) {
                        client.sendUdpMicFrameDirect(pcm, sr, seq)
                    } else {
                        client.sendMicWsChunk(pcm)
                    }
                },
                onLevel = { lvl -> localMicLevelState.floatValue = lvl },
                onError = { err ->
                    runOnUiThread {
                        stopWirelessAudio()
                        haptic.errorBuzz()
                        Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                    }
                },
            )
            if (startedRate != null) {
                micOk = true
                activeMicSampleRateState.intValue = startedRate
                isMicStreamingState.value = true
                client.sendMicStart(
                    sampleRate = startedRate,
                    transport = transport.wireValue,
                    deviceName = cfg.preferredMicDevice,
                    gain = cfg.micGain,
                    muted = false,
                    noiseGateEnabled = cfg.micNoiseGateEnabled,
                    noiseGateDb = cfg.micNoiseGateDb,
                    jitterBufferMs = cfg.micJitterBufferMs,
                )
            }
        }

        if (wantSpeaker) {
            wirelessSpeakerPlayer.isMuted = false
            val boundUdpPort = wirelessSpeakerPlayer.start(
                config = cfg,
                transport = transport,
                duplexVoiceMode = (role == WirelessAudioRole.DUPLEX),
                bufferMs = cfg.speakerBufferMs,
                onLevel = { lvl -> localSpeakerLevelState.floatValue = lvl },
                onError = { err ->
                    runOnUiThread {
                        haptic.errorBuzz()
                        Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                    }
                },
            )
            if (transport == MicTransportMode.WS || boundUdpPort > 0) {
                speakerOk = true
                isSpeakerStreamingState.value = true
                client.sendSpeakerStart(
                    transport = transport.wireValue,
                    udpPort = boundUdpPort,
                    channels = cfg.speakerChannels,
                    deviceName = cfg.preferredSpeakerDevice,
                    volume = cfg.speakerVolume,
                    muted = false,
                )
            }
        }

        if (!micOk && !speakerOk) {
            MicStreamService.stop(this)
            return
        }
        haptic.recordStart()
    }

    private fun stopWirelessAudio(silentFeedback: Boolean = false) {
        val wasMic = isMicStreamingState.value || wirelessMicStreamer.isStreaming
        val wasSpeaker = isSpeakerStreamingState.value || wirelessSpeakerPlayer.isPlaying

        isMicStreamingState.value = false
        isSpeakerStreamingState.value = false
        isAudioMutedState.value = false
        localMicLevelState.floatValue = 0f
        localSpeakerLevelState.floatValue = 0f
        MicRuntimeBridge.setAutoMutedByScreenOff(false)

        wirelessMicStreamer.stop()
        wirelessSpeakerPlayer.stop()
        MicStreamService.stop(this)

        if (wasMic) {
            client.sendMicStop()
        }
        if (wasSpeaker) {
            client.sendSpeakerStop()
        }
        if ((wasMic || wasSpeaker) && !silentFeedback) {
            haptic.recordStop()
        }
    }

    private fun toggleWirelessAudioMute() {
        if (!isMicStreamingState.value && !isSpeakerStreamingState.value) return
        MicRuntimeBridge.setAutoMutedByScreenOff(false)
        setWirelessAudioMuted(!isAudioMutedState.value, updateServiceNotification = true)
    }

    private fun setWirelessAudioMuted(muted: Boolean, updateServiceNotification: Boolean) {
        val micOn = isMicStreamingState.value
        val spkOn = isSpeakerStreamingState.value
        if (!micOn && !spkOn) return

        isAudioMutedState.value = muted
        if (micOn) {
            wirelessMicStreamer.isMuted = muted
            if (muted) localMicLevelState.floatValue = 0f
            client.sendMicConfig(muted = muted)
        }
        if (spkOn) {
            wirelessSpeakerPlayer.isMuted = muted
            if (muted) localSpeakerLevelState.floatValue = 0f
            client.sendSpeakerConfig(muted = muted)
        }
        if (updateServiceNotification) {
            updateForegroundServiceNotification()
        }
        haptic.tick()
    }

    private fun updateForegroundServiceNotification() {
        val micOn = isMicStreamingState.value
        val spkOn = isSpeakerStreamingState.value
        if (!micOn && !spkOn) return
        val cfg = configState.value
        val dev = when {
            micOn && spkOn -> "双向耳麦"
            spkOn -> cfg.preferredSpeakerDevice.ifBlank { client.status.value.wirelessSpeaker.deviceName }
            else -> cfg.preferredMicDevice.ifBlank { client.status.value.virtualMic.deviceName }
        }
        MicStreamService.update(
            context = this,
            muted = isAudioMutedState.value,
            deviceName = dev,
            enableMic = micOn,
            enableSpeaker = spkOn,
        )
    }

    private fun updateMicAudioProfile(profile: MicAudioProfile) {
        val next = configState.value.copy(micAudioProfile = profile)
        configState.value = next
        configStore.save(next)
        haptic.tick()
        if (isMicStreamingState.value) {
            stopWirelessAudio(silentFeedback = true)
            startWirelessAudio()
        }
    }

    private fun updateAudioTransport(transport: MicTransportMode) {
        val next = configState.value.copy(micTransport = transport)
        configState.value = next
        configStore.save(next)
        haptic.tick()
        if (isMicStreamingState.value || isSpeakerStreamingState.value) {
            stopWirelessAudio(silentFeedback = true)
            startWirelessAudio()
        }
    }

    private fun startVoiceCapture() {
        if (isRecordingState.value) return

        if (isMicStreamingState.value) {
            haptic.errorBuzz()
            Toast.makeText(this, "无线麦克风正在收音，请先停止麦克风再语音转文字", Toast.LENGTH_SHORT).show()
            return
        }

        if (client.status.value.connectionState != ConnectionState.CONNECTED) {
            haptic.errorBuzz()
            showConnectDialogState.value = true
            return
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        val cfg = configState.value
        client.sendAudioStart(
            sampleRate = 16000,
            autoEnter = cfg.autoEnter,
            polish = cfg.llmPolish,
        )
        val started = audioRecorder.start(
            onChunk = { chunk -> client.sendAudioChunk(chunk) },
            onError = { err ->
                runOnUiThread {
                    isRecordingState.value = false
                    haptic.errorBuzz()
                    Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                }
                client.sendAudioCancel()
            },
        )
        if (started) {
            isRecordingState.value = true
            haptic.recordStart()
        }
    }

    private fun stopVoiceCapture(editMode: Boolean = false) {
        if (!isRecordingState.value) return
        isRecordingState.value = false
        audioRecorder.stop()
        if (editMode) {
            waitingEditState.value = true
            client.sendAudioEnd("edit")
        } else {
            client.sendAudioEnd("send")
        }
        haptic.recordStop()
    }

    private fun cancelVoiceCapture() {
        if (!isRecordingState.value) return
        isRecordingState.value = false
        waitingEditState.value = false
        audioRecorder.stop()
        client.sendAudioCancel()
        haptic.tick()
    }

    private fun applyBrightness(dim: Boolean) {
        val lp = window.attributes
        lp.screenBrightness = if (dim) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    override fun onResume() {
        super.onResume()
        isMultiWindowState.value = isInMultiWindowMode
        client.ensureAlive()
    }

    override fun onPause() {
        super.onPause()
        // Only stop push-to-talk ASR on pause; Wireless Audio stays alive via MicStreamService per ScreenOffPolicy
        if (isRecordingState.value) {
            stopVoiceCapture()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        MicRuntimeBridge.onNotificationToggleMute = null
        MicRuntimeBridge.onNotificationStop = null
        MicRuntimeBridge.onScreenOffAutoMute = null
        MicRuntimeBridge.onScreenOffAutoStop = null
        audioRecorder.stop()
        stopWirelessAudio(silentFeedback = true)
        client.disconnect()
    }
}
