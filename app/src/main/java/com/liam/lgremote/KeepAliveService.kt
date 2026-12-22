package com.liam.lgremote

import android.app.KeyguardManager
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
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.VolumeProvider
import android.media.session.PlaybackState
import android.media.session.MediaSession
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock

/**
 * Keeps the app's process (and so the TV connection) alive while the screen is off, holds a Wi-Fi lock,
 * nudges a reconnect the moment the screen turns on or the phone is unlocked, and (screen off, TV connected)
 * makes the phone's volume buttons press the TV's volume.
 */
class KeepAliveService : Service() {

    private var wifiLock: WifiManager.WifiLock? = null
    private var receiverOn = false
    private var session: MediaSession? = null
    private var lastVolAt = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_SCREEN_OFF) TvClient.wakeUp()
            updateSession()
        }
    }

    /** Receives the volume buttons while our session is active. Relative: Android only says up or down. */
    private val volume = object : VolumeProvider(VolumeProvider.VOLUME_CONTROL_RELATIVE, 100, 50) {
        override fun onAdjustVolume(direction: Int) {
            if (direction == 0) return
            val now = SystemClock.uptimeMillis()
            // Holding the button repeats, but no faster than the on-screen volume buttons.
            if (now - lastVolAt < 110) return
            lastVolAt = now
            TvClient.button(if (direction > 0) "VOLUMEUP" else "VOLUMEDOWN")
        }
    }

    private val audio by lazy { getSystemService(AudioManager::class.java) }

    /** Lets go of the buttons when the phone starts playing its own audio. */
    private val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) = updateSession()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        TvClient.setup(applicationContext)
        try {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm?.createWifiLock(mode, "lgremote:keepalive")?.also {
                it.setReferenceCounted(false)
                it.acquire()
            }
        } catch (_: Exception) {
            wifiLock = null
        }
        try {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenReceiver, f)
            }
            receiverOn = true
        } catch (_: Exception) {
        }
        TvClient.onState = { onTvState() }
        audio.registerAudioPlaybackCallback(playback, null)
    }

    /** Screen off + TV connected + switched on in the menu: claim the volume buttons. Otherwise let go of them. */
    fun updateSession() {
        val pm = getSystemService(PowerManager::class.java)
        val want = Prefs.bool(this, "volScreenOff", true) &&
            pm != null && (!pm.isInteractive || getSystemService(KeyguardManager::class.java).isKeyguardLocked) &&
            TvClient.state == TvState.CONNECTED &&
            !audio.isMusicActive && audio.mode == AudioManager.MODE_NORMAL
        if (want && session == null) {
            try {
                val s = MediaSession(this, "LGCTV")
                s.setPlaybackToRemote(volume)
                s.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 0L, 1f).build())
                s.isActive = true
                session = s
            } catch (_: Exception) {
                session = null
            }
        } else if (!want && session != null) {
            releaseSession()
        }
    }

    private fun releaseSession() {
        try {
            session?.isActive = false
            session?.release()
        } catch (_: Exception) {
        }
        session = null
    }

    private fun onTvState() {
        updateSession()
        if (active) {
            try {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
            } catch (_: Exception) {
            }
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, KeepAliveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("LGC TV")
            .setContentText(TvClient.statusLine())
            .setSmallIcon(R.drawable.ic_stat_remote)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stat_remote), "Stop", stop
                ).build()
            )
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "LGC TV connection", NotificationManager.IMPORTANCE_LOW)
            )
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, n)
            }
            active = true
            updateSession()
        } catch (_: Exception) {
            // Couldn't become a foreground service: fall back to the old behaviour (disconnect when the screen goes off).
            active = false
            if (!TvClient.uiVisibleNow()) TvClient.stop()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        active = false
        instance = null
        TvClient.onState = null
        releaseSession()
        audio.unregisterAudioPlaybackCallback(playback)
        if (receiverOn) {
            try {
                unregisterReceiver(screenReceiver)
            } catch (_: Exception) {
            }
            receiverOn = false
        }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wifiLock = null
        TvClient.release()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "lgremote_connection"
        private const val NOTIF_ID = 1
        private const val ACTION_STOP = "com.liam.lgremote.STOP"

        /** True while the service is (or is about to be) holding the connection open. */
        @Volatile
        var active = false

        @Volatile
        private var instance: KeepAliveService? = null

        /** Re-checks whether the volume buttons should be claimed (after the menu switch changes). */
        fun refresh() {
            instance?.updateSession()
        }

        fun start(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, KeepAliveService::class.java))
                active = true
            } catch (_: Exception) {
                active = false
            }
        }
    }
}
