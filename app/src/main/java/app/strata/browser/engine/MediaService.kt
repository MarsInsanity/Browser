package app.strata.browser.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import app.strata.browser.BrowserActivity
import app.strata.browser.R
import app.strata.browser.StrataApp
import app.strata.browser.util.Urls

/**
 * Keeps the browser alive while a page plays audio in the background and exposes play/pause on
 * the lock screen, in the notification shade and to headset buttons.
 */
class MediaService : Service() {
    private var session: MediaSessionCompat? = null
    private var tabId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Media playback", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        }
        session = MediaSessionCompat(this, "StrataMedia").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                // Cars, earbuds and the system controls send an explicit Play: never a toggle.
                override fun onPlay() = command("play")
                override fun onPause() = command("pause")
                override fun onStop() = command("pause")
            })
            isActive = true
        }
    }

    private fun command(cmd: String) {
        val id = tabId ?: return
        (application as StrataApp).engine.mediaCommand(id, cmd)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.getStringExtra(EXTRA_TAB)?.let { if (intent.action != ACTION_STOP) tabId = it }
        val app = application as StrataApp
        val s = tabId?.let { app.engine.peekSession(it) }
        // Always enter the foreground first: a service started with startForegroundService() that
        // stops before calling startForeground() crashes the app.
        val enteredForeground = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(s),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        }.isSuccess
        trackedTab = tabId
        running = true
        when (intent?.action) {
            ACTION_TOGGLE -> command("toggle")
            ACTION_STOP -> {
                val stopFor = intent.getStringExtra(EXTRA_TAB)
                if (stopFor == null || stopFor == tabId) {
                    if (stopFor == null) command("pause")
                    shutdown()
                    return START_NOT_STICKY
                }
            }
        }
        if (s == null || !s.media.has || !enteredForeground) {
            shutdown()
            return START_NOT_STICKY
        }
        if (!s.media.playing) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        return START_NOT_STICKY
    }

    private fun shutdown() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        running = false
        trackedTab = null
        stopSelf()
    }

    private fun buildNotification(s: TabSession?): Notification {
        val title = s?.let { it.media.title.ifBlank { it.title.ifBlank { Urls.displayHost(it.url) } } } ?: "Strata"
        val host = s?.let { Urls.displayHost(it.url) } ?: ""
        val playing = s?.media?.playing == true
        session?.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, host)
                .apply { s?.favicon?.let { putBitmap(MediaMetadataCompat.METADATA_KEY_ART, it) } }
                .build(),
        )
        session?.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_STOP)
                .setState(if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build(),
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val toggle = PendingIntent.getService(this, 1, Intent(this, MediaService::class.java).setAction(ACTION_TOGGLE), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, MediaService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(host)
            .setLargeIcon(s?.favicon)
            .setContentIntent(open)
            .setDeleteIntent(stop)
            .setOngoing(playing)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play, if (playing) "Pause" else "Play", toggle)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop)
            .setStyle(MediaStyle().setMediaSession(session?.sessionToken).setShowActionsInCompactView(0, 1))
            .build()
    }

    override fun onDestroy() {
        running = false
        trackedTab = null
        session?.release()
        session = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "media"
        private const val NOTIFICATION_ID = 41
        private const val EXTRA_TAB = "tab"
        private const val ACTION_TOGGLE = "app.strata.browser.media.TOGGLE"
        private const val ACTION_STOP = "app.strata.browser.media.STOP"

        @Volatile private var running = false
        @Volatile private var trackedTab: String? = null

        /** Called when a tab's media state changes; starts, updates or stops the service. */
        fun update(context: Context, session: TabSession, appInForeground: Boolean) {
            val intent = Intent(context, MediaService::class.java).putExtra(EXTRA_TAB, session.tabId)
            when {
                session.media.playing && !session.audioMuted ->
                    // Starting is only allowed while the app is visible; later updates go to the running service.
                    if (appInForeground) runCatching { ContextCompat.startForegroundService(context, intent) }
                    else if (running) runCatching { context.startService(intent) }
                session.media.has -> if (running && (trackedTab == null || trackedTab == session.tabId)) runCatching { context.startService(intent) }
                else -> if (running && trackedTab == session.tabId) {
                    runCatching { context.startService(intent.setAction(ACTION_STOP)) }
                        .onFailure { if (trackedTab == session.tabId) context.stopService(Intent(context, MediaService::class.java)) }
                }
            }
        }
    }
}
