package com.viberemote.app.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.viberemote.app.MainActivity
import com.viberemote.app.R
import com.viberemote.app.model.MicScreenOffPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ScreenPowerState(
    val isScreenOn: Boolean = true,
    val autoMutedByScreenOff: Boolean = false,
)

/**
 * In-process bridge between MainActivity (which owns RemoteClient/WirelessMicStreamer) and
 * MicStreamService (which holds the Android microphone ForegroundService, WakeLock, WifiLock,
 * notification actions, and screen on/off BroadcastReceiver).
 */
object MicRuntimeBridge {
    private val _screenPower = MutableStateFlow(ScreenPowerState())
    val screenPower: StateFlow<ScreenPowerState> = _screenPower.asStateFlow()

    @Volatile
    var screenOffPolicy: MicScreenOffPolicy = MicScreenOffPolicy.KEEP_LIVE

    @Volatile
    var onNotificationToggleMute: (() -> Unit)? = null

    @Volatile
    var onNotificationStop: (() -> Unit)? = null

    @Volatile
    var onScreenOffAutoMute: ((Boolean) -> Unit)? = null

    @Volatile
    var onScreenOffAutoStop: (() -> Unit)? = null

    fun setScreenOn(isOn: Boolean) {
        _screenPower.value = _screenPower.value.copy(isScreenOn = isOn)
    }

    fun setAutoMutedByScreenOff(autoMuted: Boolean) {
        _screenPower.value = _screenPower.value.copy(autoMutedByScreenOff = autoMuted)
    }
}

class MicStreamService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var isMuted: Boolean = false
    private var targetDeviceName: String = ""
    private var receiverRegistered: Boolean = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    MicRuntimeBridge.setScreenOn(false)
                    when (MicRuntimeBridge.screenOffPolicy) {
                        MicScreenOffPolicy.KEEP_LIVE -> {
                            updateNotification("息屏后台收音中")
                        }
                        MicScreenOffPolicy.AUTO_MUTE -> {
                            if (!isMuted) {
                                MicRuntimeBridge.setAutoMutedByScreenOff(true)
                                MicRuntimeBridge.onScreenOffAutoMute?.invoke(true)
                                isMuted = true
                                updateNotification("息屏已自动静音")
                            }
                        }
                        MicScreenOffPolicy.AUTO_STOP -> {
                            MicRuntimeBridge.onScreenOffAutoStop?.invoke()
                            stopSelf()
                        }
                    }
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    MicRuntimeBridge.setScreenOn(true)
                    if (MicRuntimeBridge.screenPower.value.autoMutedByScreenOff) {
                        MicRuntimeBridge.setAutoMutedByScreenOff(false)
                        MicRuntimeBridge.onScreenOffAutoMute?.invoke(false)
                        isMuted = false
                        updateNotification("已亮屏恢复收音")
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
        acquireLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_MIC -> {
                MicRuntimeBridge.onNotificationStop?.invoke()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                MicRuntimeBridge.setAutoMutedByScreenOff(false)
                MicRuntimeBridge.onNotificationToggleMute?.invoke()
                return START_STICKY
            }
            ACTION_UPDATE -> {
                isMuted = intent.getBooleanExtra(EXTRA_MUTED, isMuted)
                targetDeviceName = intent.getStringExtra(EXTRA_DEVICE_NAME).orEmpty().ifBlank { targetDeviceName }
                updateNotification()
                return START_STICKY
            }
            else -> {
                isMuted = intent?.getBooleanExtra(EXTRA_MUTED, false) ?: false
                targetDeviceName = intent?.getStringExtra(EXTRA_DEVICE_NAME).orEmpty()
                val notification = buildNotification()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }
        releaseLocks()
        MicRuntimeBridge.setAutoMutedByScreenOff(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VibeRemote::WirelessMicWakeLock").apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L) // up to 4 hours per active session
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(lockMode, "VibeRemote::WirelessMicWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "无线麦克风后台收音",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "将手机/平板麦克风作为电脑无线麦克风输入时保持后台连接"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(customHint: String? = null) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(customHint))
    }

    private fun buildNotification(customHint: String? = null): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val muteIntent = Intent(this, MicStreamService::class.java).apply { action = ACTION_TOGGLE_MUTE }
        val mutePending = PendingIntent.getService(
            this,
            101,
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, MicStreamService::class.java).apply { action = ACTION_STOP_MIC }
        val stopPending = PendingIntent.getService(
            this,
            102,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (isMuted) "VibeRemote 无线麦克风（已静音）" else "VibeRemote 无线麦克风收音中"
        val dest = if (targetDeviceName.isNotBlank()) " -> $targetDeviceName" else ""
        val content = customHint ?: if (isMuted) "麦克风已静音$dest" else "正在向电脑传输声音$dest"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, if (isMuted) "取消静音" else "静音", mutePending)
            .addAction(0, "停止", stopPending)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "viberemote_wireless_mic"
        private const val NOTIFICATION_ID = 4102

        const val ACTION_START = "com.viberemote.app.action.MIC_START"
        const val ACTION_UPDATE = "com.viberemote.app.action.MIC_UPDATE"
        const val ACTION_TOGGLE_MUTE = "com.viberemote.app.action.MIC_TOGGLE_MUTE"
        const val ACTION_STOP_MIC = "com.viberemote.app.action.MIC_STOP"

        const val EXTRA_MUTED = "extra_muted"
        const val EXTRA_DEVICE_NAME = "extra_device_name"

        fun start(context: Context, muted: Boolean, deviceName: String) {
            val intent = Intent(context, MicStreamService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MUTED, muted)
                putExtra(EXTRA_DEVICE_NAME, deviceName)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun update(context: Context, muted: Boolean, deviceName: String) {
            val intent = Intent(context, MicStreamService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_MUTED, muted)
                putExtra(EXTRA_DEVICE_NAME, deviceName)
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, MicStreamService::class.java)) }
        }
    }
}
