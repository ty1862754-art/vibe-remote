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
import androidx.compose.runtime.mutableLongStateOf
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
import com.viberemote.app.model.MicTransportMode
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
    // Default directly to the simplified 2-switch Audio screen (auto-switches to Dual-Pane on tablet landscape)
    private val workModeState = mutableStateOf(AppWorkMode.WIRELESS_MIC)

    // Strictly decoupled per-direction states (starting/stopping one NEVER touches the other!)
    private val isMicActiveState = mutableStateOf(false)
    private val isMicMutedState = mutableStateOf(false)
    private val localMicLevelState = mutableFloatStateOf(0f)

    private val isSpeakerActiveState = mutableStateOf(false)
    private val isSpeakerMutedState = mutableStateOf(false)
    private val localSpeakerLevelState = mutableFloatStateOf(0f)
    private val localSpeakerPacketsState = mutableLongStateOf(0L)

    private var pendingStartMicAfterPermission = false

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val wantMic = pendingStartMicAfterPermission
        pendingStartMicAfterPermission = false
        if (!granted) {
            Toast.makeText(this, "需要麦克风权限才能使用手机当电脑麦克风", Toast.LENGTH_SHORT).show()
        } else if (wantMic) {
            setMicEnabled(true)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Foreground service still works cleanly */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Always route hardware volume keys to Media stream for effortless tablet/phone volume control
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
                val isRec by isRecordingState
                val waitingEdit by waitingEditState
                val pendingEdit by pendingEditTextState
                val stealth by stealthModeState
                val showDlg by showConnectDialogState
                val multiWin by isMultiWindowState
                val mode by workModeState

                val micActive by isMicActiveState
                val micMuted by isMicMutedState
                val micLevel by localMicLevelState
                val spkActive by isSpeakerActiveState
                val spkMuted by isSpeakerMutedState
                val spkLevel by localSpeakerLevelState
                val spkPackets by localSpeakerPacketsState

                // Keep speaker UDP SREG aligned with PC's authoritative stream epoch
                LaunchedEffect(serverStatus.wirelessSpeaker.epoch) {
                    if (serverStatus.wirelessSpeaker.epoch > 0) {
                        wirelessSpeakerPlayer.updateStreamEpoch(serverStatus.wirelessSpeaker.epoch)
                    }
                }

                // If PC rejects mic_start (e.g. conflict interlock or missing VB-Cable), stop local mic cleanly
                LaunchedEffect(serverStatus.virtualMic.error, serverStatus.virtualMic.active) {
                    if (micActive && !serverStatus.virtualMic.active && !serverStatus.virtualMic.error.isNullOrBlank()) {
                        stopMicOnly(notifyServer = false)
                    }
                }

                // If PC rejects speaker_start (e.g. conflict interlock), stop local speaker cleanly
                LaunchedEffect(serverStatus.wirelessSpeaker.error, serverStatus.wirelessSpeaker.active) {
                    if (spkActive && !serverStatus.wirelessSpeaker.active && !serverStatus.wirelessSpeaker.error.isNullOrBlank()) {
                        stopSpeakerOnly(notifyServer = false)
                    }
                }

                // Mirror PC-side independent mute changes cleanly onto each direction
                LaunchedEffect(serverStatus.virtualMic.muted) {
                    if (micActive && serverStatus.virtualMic.muted != micMuted) {
                        isMicMutedState.value = serverStatus.virtualMic.muted
                        wirelessMicStreamer.isMuted = serverStatus.virtualMic.muted
                        if (serverStatus.virtualMic.muted) localMicLevelState.floatValue = 0f
                        syncForegroundService()
                    }
                }

                LaunchedEffect(serverStatus.wirelessSpeaker.muted) {
                    if (spkActive && serverStatus.wirelessSpeaker.muted != spkMuted) {
                        isSpeakerMutedState.value = serverStatus.wirelessSpeaker.muted
                        wirelessSpeakerPlayer.isMuted = serverStatus.wirelessSpeaker.muted
                        if (serverStatus.wirelessSpeaker.muted) localSpeakerLevelState.floatValue = 0f
                        syncForegroundService()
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
                    workMode = mode,
                    onWorkModeChange = { next -> workModeState.value = next },
                    isMicActive = micActive,
                    isMicMuted = micMuted,
                    localMicLevel = micLevel,
                    isSpeakerActive = spkActive,
                    isSpeakerMuted = spkMuted,
                    localSpeakerLevel = spkLevel,
                    localSpeakerPackets = spkPackets,
                    onSetMicEnabled = { enabled -> setMicEnabled(enabled) },
                    onToggleMicMute = { setMicMuted(!isMicMutedState.value) },
                    onSetSpeakerEnabled = { enabled -> setSpeakerEnabled(enabled) },
                    onToggleSpeakerMute = { setSpeakerMuted(!isSpeakerMutedState.value) },
                    onSelectMicDevice = { deviceName ->
                        val next = cfg.copy(preferredMicDevice = deviceName)
                        configState.value = next
                        configStore.save(next)
                        client.sendMicConfig(deviceName = deviceName)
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
                        haptic.tick()
                    },
                    onRefreshSpeakerDevices = {
                        client.requestSpeakerDevices()
                        haptic.tick()
                    },
                    onSelectTransport = { transport -> updateTransport(transport) },
                    onUpdateSpeakerBufferMs = { ms ->
                        val next = cfg.copy(speakerBufferMs = ms)
                        configState.value = next
                        configStore.save(next)
                        wirelessSpeakerPlayer.targetBufferMs = ms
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
                        val prev = configState.value
                        val hostChanged = prev.host != updated.host || prev.token != updated.token || prev.wsPort != updated.wsPort
                        if (hostChanged) {
                            // Never leak old audio sessions to a different PC!
                            stopMicOnly(notifyServer = true)
                            stopSpeakerOnly(notifyServer = true)
                        }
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
            runOnUiThread {
                if (isMicActiveState.value) setMicMuted(!isMicMutedState.value)
                else if (isSpeakerActiveState.value) setSpeakerMuted(!isSpeakerMutedState.value)
            }
        }
        MicRuntimeBridge.onNotificationStop = {
            runOnUiThread {
                stopMicOnly(notifyServer = true)
                stopSpeakerOnly(notifyServer = true)
            }
        }
        MicRuntimeBridge.onScreenOffAutoMute = { muted ->
            runOnUiThread {
                if (isMicActiveState.value) setMicMuted(muted)
                if (isSpeakerActiveState.value) setSpeakerMuted(muted)
            }
        }
        MicRuntimeBridge.onScreenOffAutoStop = {
            runOnUiThread {
                stopMicOnly(notifyServer = true)
                stopSpeakerOnly(notifyServer = true)
            }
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
        val allowBlindVolumeKeys = cfg.volumeKeyBlindMode &&
            workModeState.value == AppWorkMode.TOUCHPAD &&
            !isSpeakerActiveState.value &&
            !isMicActiveState.value
        if (!allowBlindVolumeKeys) {
            return super.onKeyDown(keyCode, event)
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event?.repeatCount == 0) startVoiceCapture()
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
            !isSpeakerActiveState.value &&
            !isMicActiveState.value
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
                if (deviceName.isNotBlank()) {
                    val updated = configState.value.copy(preferredSpeakerDevice = deviceName)
                    configState.value = updated
                    configStore.save(updated)
                }
                if (!isSpeakerActiveState.value) {
                    setSpeakerEnabled(true)
                }
            }
            "speaker_stop" -> {
                if (isSpeakerActiveState.value) {
                    stopSpeakerOnly(notifyServer = false)
                }
            }
        }
    }

    // ================================================================
    // Independent Direction 1: Phone / Tablet as PC Microphone
    // ================================================================
    private fun setMicEnabled(enabled: Boolean) {
        if (!enabled) {
            stopMicOnly(notifyServer = true)
            haptic.recordStop()
            return
        }
        if (isMicActiveState.value) return
        if (client.status.value.connectionState != ConnectionState.CONNECTED) {
            haptic.errorBuzz()
            showConnectDialogState.value = true
            return
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            pendingStartMicAfterPermission = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        requestNotifPermissionIfNeeded()

        if (isRecordingState.value) {
            cancelVoiceCapture()
        }

        val cfg = configState.value
        val transport = cfg.micTransport
        // Start foreground service safely (never crashes if called from restricted state)
        MicStreamService.start(
            context = this,
            muted = isMicMutedState.value,
            deviceName = cfg.preferredMicDevice.ifBlank { client.status.value.virtualMic.deviceName },
            enableMic = true,
            enableSpeaker = isSpeakerActiveState.value,
        )

        // Preserve user's existing mute preference (NEVER silently unmute!)
        wirelessMicStreamer.isMuted = isMicMutedState.value
        val startedRate = wirelessMicStreamer.start(
            profile = MicAudioProfile.VOICE_CLEAN,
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
                    stopMicOnly(notifyServer = true)
                    haptic.errorBuzz()
                    Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                }
            },
        )
        if (startedRate == null) {
            syncForegroundService()
            return
        }

        isMicActiveState.value = true
        client.sendMicStart(
            sampleRate = startedRate,
            transport = transport.wireValue,
            deviceName = cfg.preferredMicDevice,
            gain = cfg.micGain,
            muted = isMicMutedState.value,
            noiseGateEnabled = cfg.micNoiseGateEnabled,
            noiseGateDb = cfg.micNoiseGateDb,
            jitterBufferMs = cfg.micJitterBufferMs,
        )
        syncForegroundService()
        haptic.recordStart()
    }

    private fun stopMicOnly(notifyServer: Boolean) {
        val wasRunning = isMicActiveState.value || wirelessMicStreamer.isStreaming
        isMicActiveState.value = false
        localMicLevelState.floatValue = 0f
        wirelessMicStreamer.stop()
        if (wasRunning && notifyServer) {
            client.sendMicStop()
        }
        syncForegroundService()
    }

    private fun setMicMuted(muted: Boolean) {
        isMicMutedState.value = muted
        wirelessMicStreamer.isMuted = muted
        if (muted) localMicLevelState.floatValue = 0f
        if (isMicActiveState.value) {
            client.sendMicConfig(muted = muted)
            syncForegroundService()
        }
        haptic.tick()
    }

    // ================================================================
    // Independent Direction 2: Phone / Tablet as PC Wireless Speaker
    // ================================================================
    private fun setSpeakerEnabled(enabled: Boolean) {
        if (!enabled) {
            stopSpeakerOnly(notifyServer = true)
            haptic.recordStop()
            return
        }
        if (isSpeakerActiveState.value) return
        if (client.status.value.connectionState != ConnectionState.CONNECTED) {
            haptic.errorBuzz()
            showConnectDialogState.value = true
            return
        }
        requestNotifPermissionIfNeeded()

        val cfg = configState.value
        val transport = cfg.micTransport
        MicStreamService.start(
            context = this,
            muted = isSpeakerMutedState.value,
            deviceName = cfg.preferredSpeakerDevice.ifBlank { client.status.value.wirelessSpeaker.deviceName },
            enableMic = isMicActiveState.value,
            enableSpeaker = true,
        )

        wirelessSpeakerPlayer.isMuted = isSpeakerMutedState.value
        localSpeakerPacketsState.longValue = 0L
        val boundPort = wirelessSpeakerPlayer.start(
            config = cfg,
            transport = transport,
            duplexVoiceMode = isMicActiveState.value,
            bufferMs = cfg.speakerBufferMs,
            onLevel = { lvl -> localSpeakerLevelState.floatValue = lvl },
            onPacketsChanged = { count -> localSpeakerPacketsState.longValue = count },
            onError = { err ->
                runOnUiThread {
                    stopSpeakerOnly(notifyServer = true)
                    haptic.errorBuzz()
                    Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                }
            },
        )
        if (transport == MicTransportMode.UDP && boundPort <= 0) {
            syncForegroundService()
            return
        }

        isSpeakerActiveState.value = true
        client.sendSpeakerStart(
            transport = transport.wireValue,
            udpPort = boundPort,
            channels = 2,
            deviceName = cfg.preferredSpeakerDevice,
            volume = cfg.speakerVolume,
            muted = isSpeakerMutedState.value,
        )
        syncForegroundService()
        haptic.recordStart()
    }

    private fun stopSpeakerOnly(notifyServer: Boolean) {
        val wasRunning = isSpeakerActiveState.value || wirelessSpeakerPlayer.isPlaying
        isSpeakerActiveState.value = false
        localSpeakerLevelState.floatValue = 0f
        localSpeakerPacketsState.longValue = 0L
        wirelessSpeakerPlayer.stop()
        if (wasRunning && notifyServer) {
            client.sendSpeakerStop()
        }
        syncForegroundService()
    }

    private fun setSpeakerMuted(muted: Boolean) {
        isSpeakerMutedState.value = muted
        wirelessSpeakerPlayer.isMuted = muted
        if (muted) localSpeakerLevelState.floatValue = 0f
        if (isSpeakerActiveState.value) {
            client.sendSpeakerConfig(muted = muted)
            syncForegroundService()
        }
        haptic.tick()
    }

    private fun syncForegroundService() {
        val micOn = isMicActiveState.value
        val spkOn = isSpeakerActiveState.value
        if (!micOn && !spkOn) {
            MicStreamService.stop(this)
            return
        }
        val cfg = configState.value
        val dev = when {
            micOn && spkOn -> "麦+音响"
            spkOn -> cfg.preferredSpeakerDevice.ifBlank { client.status.value.wirelessSpeaker.deviceName }
            else -> cfg.preferredMicDevice.ifBlank { client.status.value.virtualMic.deviceName }
        }
        val anyMuted = (micOn && isMicMutedState.value && !spkOn) ||
            (spkOn && isSpeakerMutedState.value && !micOn) ||
            (micOn && spkOn && isMicMutedState.value && isSpeakerMutedState.value)
        MicStreamService.update(
            context = this,
            muted = anyMuted,
            deviceName = dev,
            enableMic = micOn,
            enableSpeaker = spkOn,
        )
    }

    private fun updateTransport(transport: MicTransportMode) {
        if (configState.value.micTransport == transport) return
        val next = configState.value.copy(micTransport = transport)
        configState.value = next
        configStore.save(next)
        haptic.tick()
        // Restart ONLY whichever direction(s) are currently running, preserving their mute states!
        val restartMic = isMicActiveState.value
        val restartSpk = isSpeakerActiveState.value
        if (restartMic) {
            stopMicOnly(notifyServer = true)
            setMicEnabled(true)
        }
        if (restartSpk) {
            stopSpeakerOnly(notifyServer = true)
            setSpeakerEnabled(true)
        }
    }

    private fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val hasNotif = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasNotif) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun startVoiceCapture() {
        if (isRecordingState.value) return
        if (isMicActiveState.value) {
            haptic.errorBuzz()
            Toast.makeText(this, "请先关闭「手机当麦克风」再使用语音转文字", Toast.LENGTH_SHORT).show()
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
        client.sendAudioStart(sampleRate = 16000, autoEnter = cfg.autoEnter, polish = cfg.llmPolish)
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
        stopMicOnly(notifyServer = true)
        stopSpeakerOnly(notifyServer = true)
        client.disconnect()
    }
}
