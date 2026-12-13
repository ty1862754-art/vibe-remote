package com.viberemote.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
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
import com.viberemote.app.haptic.HapticHelper
import com.viberemote.app.model.ConfigStore
import com.viberemote.app.model.ConnectionConfig
import com.viberemote.app.model.MicAudioProfile
import com.viberemote.app.model.MicScreenOffPolicy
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

    private val configState = mutableStateOf(ConnectionConfig())
    private val isRecordingState = mutableStateOf(false)
    private val waitingEditState = mutableStateOf(false)
    private val pendingEditTextState = mutableStateOf<String?>(null)
    private val stealthModeState = mutableStateOf(false)
    private val showConnectDialogState = mutableStateOf(false)
    private val isMultiWindowState = mutableStateOf(false)
    private val workModeState = mutableStateOf(AppWorkMode.TOUCHPAD)

    private val isMicStreamingState = mutableStateOf(false)
    private val isMicMutedState = mutableStateOf(false)
    private val localMicLevelState = mutableFloatStateOf(0f)
    private val activeMicSampleRateState = mutableIntStateOf(48000)

    private var pendingStartWirelessMicAfterPermission = false

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val wantWirelessMic = pendingStartWirelessMicAfterPermission
        pendingStartWirelessMicAfterPermission = false
        if (!granted) {
            Toast.makeText(this, "需要麦克风权限才能使用语音和无线麦克风", Toast.LENGTH_SHORT).show()
        } else if (wantWirelessMic) {
            startWirelessMic()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Foreground service still functions even if notification permission is declined */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        isMultiWindowState.value = isInMultiWindowMode

        configStore = ConfigStore(this)
        haptic = HapticHelper(this)
        audioRecorder = AudioRecorder(lifecycleScope)
        wirelessMicStreamer = WirelessMicStreamer(lifecycleScope)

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
        )

        val saved = configStore.load()
        configState.value = saved
        MicRuntimeBridge.screenOffPolicy = saved.micScreenOffPolicy
        bindMicServiceCallbacks()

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
                val micMuted by isMicMutedState
                val micLevel by localMicLevelState
                val micSr by activeMicSampleRateState

                // If Wi-Fi briefly drops and reconnects while wireless mic is active, re-sync PC stream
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
                            muted = micMuted,
                            noiseGateEnabled = cfg.micNoiseGateEnabled,
                            noiseGateDb = cfg.micNoiseGateDb,
                            jitterBufferMs = cfg.micJitterBufferMs,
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
                    isMicMuted = micMuted,
                    localMicLevel = micLevel,
                    activeMicSampleRate = micSr,
                    onStartMic = { startWirelessMic() },
                    onStopMic = { stopWirelessMic() },
                    onToggleMicMute = { toggleWirelessMicMute() },
                    onSelectMicDevice = { deviceName ->
                        val next = cfg.copy(preferredMicDevice = deviceName)
                        configState.value = next
                        configStore.save(next)
                        client.sendMicConfig(deviceName = deviceName)
                        if (isMicStreamingState.value) {
                            MicStreamService.update(this, isMicMutedState.value, deviceName)
                        }
                        haptic.tick()
                    },
                    onRefreshMicDevices = {
                        client.requestMicDevices()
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
                    onSelectMicAudioProfile = { profile ->
                        updateMicAudioProfile(profile)
                    },
                    onSelectMicTransport = { transport ->
                        updateMicTransport(transport)
                    },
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

    private fun bindMicServiceCallbacks() {
        MicRuntimeBridge.onNotificationToggleMute = {
            runOnUiThread { toggleWirelessMicMute() }
        }
        MicRuntimeBridge.onNotificationStop = {
            runOnUiThread { stopWirelessMic() }
        }
        MicRuntimeBridge.onScreenOffAutoMute = { muted ->
            runOnUiThread { setWirelessMicMuted(muted, updateServiceNotification = false) }
        }
        MicRuntimeBridge.onScreenOffAutoStop = {
            runOnUiThread { stopWirelessMic() }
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
        // When wireless mic is active, Volume-Down acts as an instant tactile mute toggle
        if (isMicStreamingState.value && keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event?.repeatCount == 0) {
                toggleWirelessMicMute()
            }
            return true
        }
        if (!cfg.volumeKeyBlindMode) {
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
        if (isMicStreamingState.value && keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return true
        }
        val cfg = configState.value
        if (!cfg.volumeKeyBlindMode) {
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

    private fun startWirelessMic() {
        if (isMicStreamingState.value) return

        if (client.status.value.connectionState != ConnectionState.CONNECTED) {
            haptic.errorBuzz()
            showConnectDialogState.value = true
            return
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            pendingStartWirelessMicAfterPermission = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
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
        if (isRecordingState.value) {
            cancelVoiceCapture()
        }

        val cfg = configState.value
        val transport = cfg.micTransport
        val targetDevice = cfg.preferredMicDevice.ifBlank { client.status.value.virtualMic.deviceName }
        MicRuntimeBridge.screenOffPolicy = cfg.micScreenOffPolicy
        MicRuntimeBridge.setAutoMutedByScreenOff(false)

        // Start foreground microphone service before starting AudioRecord for Android 14+ compliance
        MicStreamService.start(this, muted = false, deviceName = targetDevice)

        wirelessMicStreamer.isMuted = false
        val startedRate = wirelessMicStreamer.start(
            profile = cfg.micAudioProfile,
            onFrame = { pcm, sr, seq ->
                if (transport == MicTransportMode.UDP) {
                    client.sendUdpMicFrameDirect(pcm, sr, seq)
                } else {
                    client.sendMicWsChunk(pcm)
                }
            },
            onLevel = { lvl ->
                localMicLevelState.floatValue = lvl
            },
            onError = { err ->
                runOnUiThread {
                    stopWirelessMic()
                    haptic.errorBuzz()
                    Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                }
            },
        )

        if (startedRate == null) {
            MicStreamService.stop(this)
            return
        }

        activeMicSampleRateState.intValue = startedRate
        isMicStreamingState.value = true
        isMicMutedState.value = false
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
        haptic.recordStart()
    }

    private fun stopWirelessMic() {
        val wasStreaming = isMicStreamingState.value || wirelessMicStreamer.isStreaming
        isMicStreamingState.value = false
        isMicMutedState.value = false
        localMicLevelState.floatValue = 0f
        MicRuntimeBridge.setAutoMutedByScreenOff(false)
        wirelessMicStreamer.stop()
        MicStreamService.stop(this)
        if (wasStreaming) {
            client.sendMicStop()
            haptic.recordStop()
        }
    }

    private fun toggleWirelessMicMute() {
        if (!isMicStreamingState.value) return
        MicRuntimeBridge.setAutoMutedByScreenOff(false)
        setWirelessMicMuted(!isMicMutedState.value, updateServiceNotification = true)
    }

    private fun setWirelessMicMuted(muted: Boolean, updateServiceNotification: Boolean) {
        if (!isMicStreamingState.value) return
        isMicMutedState.value = muted
        wirelessMicStreamer.isMuted = muted
        if (muted) {
            localMicLevelState.floatValue = 0f
        }
        client.sendMicConfig(muted = muted)
        if (updateServiceNotification) {
            val dev = configState.value.preferredMicDevice.ifBlank { client.status.value.virtualMic.deviceName }
            MicStreamService.update(this, muted = muted, deviceName = dev)
        }
        haptic.tick()
    }

    private fun updateMicAudioProfile(profile: MicAudioProfile) {
        val next = configState.value.copy(micAudioProfile = profile)
        configState.value = next
        configStore.save(next)
        haptic.tick()
        if (isMicStreamingState.value) {
            stopWirelessMic()
            startWirelessMic()
        }
    }

    private fun updateMicTransport(transport: MicTransportMode) {
        val next = configState.value.copy(micTransport = transport)
        configState.value = next
        configStore.save(next)
        haptic.tick()
        if (isMicStreamingState.value) {
            stopWirelessMic()
            startWirelessMic()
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
        // Only stop push-to-talk ASR on pause; Wireless Mic stays alive via MicStreamService per ScreenOffPolicy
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
        stopWirelessMic()
        client.disconnect()
    }
}
