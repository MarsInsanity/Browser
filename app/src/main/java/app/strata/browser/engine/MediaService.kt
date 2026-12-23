package app.strata.browser.engine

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
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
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
 * the lock screen, in the notification shade and to headset buttons. The tab it is for is
 * [TabEngine.mediaOwner]; the engine calls [sync] whenever media changes.
 */
class MediaService : Service() {
    private var session: MediaSessionCompat? = null
    private var tabId: String? = null
    private val main = Handler(Looper.getMainLooper())
    /** Uptime the tracked tab was first seen not playing (0 while it plays). */
    private var pausedAt = 0L
    private var inForeground = false
    private val demote = Runnable { refresh() }

    /** Headphones unplugged or Bluetooth gone: pause, as media apps do, rather than carry on through the speaker. */
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) (application as StrataApp).engine.pauseAudibleMedia(tabId)
        }
    }
    private var listeningForNoisy = false

    private fun listenForNoisy(on: Boolean) {
        if (on == listeningForNoisy) return
        listeningForNoisy = on
        if (on) ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        else runCatching { unregisterReceiver(noisy) }
    }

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
                override fun onPlay() {
                    command("play")
                    playRequested()
                    refresh()
                }
                override fun onPause() = command("pause")
                override fun onStop() = command("pause")
            })
            isActive = true
        }
        instance = this
    }

    private fun command(cmd: String, id: String? = tabId) {
        (application as StrataApp).engine.mediaCommand(id ?: return, cmd)
    }

    /** Into the foreground right away, while the button press allows it: playback starts a moment later. */
    private fun playRequested() {
        pausedAt = 0
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requested = intent?.getStringExtra(EXTRA_TAB)
        // A new instance (the system stopped the paused service) learns its tab from the button pressed.
        if (tabId == null) tabId = requested
        when (intent?.action) {
            ACTION_PLAY -> {
                command("play", requested ?: tabId)
                playRequested()
            }
            ACTION_PAUSE -> command("pause", requested ?: tabId)
            ACTION_STOP -> {
                (application as StrataApp).engine.pauseAudibleMedia(requested ?: tabId)
                shutdown()
                return START_NOT_STICKY
            }
        }
        refresh()
        return START_NOT_STICKY
    }

    /**
     * Shows the owner's state. In the foreground while it plays and for a while after it stops:
     * the next track or autoplay video starts a moment later, and a service that has left the
     * foreground may not enter it again from the background.
     */
    private fun refresh() {
        main.removeCallbacks(demote)
        val s = (application as StrataApp).engine.mediaOwner(tabId)
        if (s == null) {
            shutdown()
            return
        }
        if (s.tabId != tabId) pausedAt = 0
        tabId = s.tabId
        val playing = s.media.playing && !s.audioMuted
        val now = SystemClock.uptimeMillis()
        if (playing) pausedAt = 0 else if (pausedAt == 0L) pausedAt = now
        listenForNoisy(playing)
        val hold = playing || now - pausedAt < PAUSE_HOLD_MS
        val notification = buildNotification(s, playing)
        if ((hold || promotePending) && enterForeground(notification)) {
            if (!hold) leaveForeground()
            else if (!playing) main.postAtTime(demote, pausedAt + PAUSE_HOLD_MS)
        } else {
            // Not allowed back into the foreground from the background: keep the controls current.
            leaveForeground()
            runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification) }
        }
    }

    private fun enterForeground(notification: Notification): Boolean {
        val ok = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification,
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        }.isSuccess
        promotePending = false
        inForeground = inForeground || ok
        return ok
    }

    private fun leaveForeground() {
        if (!inForeground) return
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        inForeground = false
    }

    private fun shutdown() {
        // A service started with startForegroundService() that stops before calling startForeground() crashes the app.
        if (promotePending) enterForeground(buildNotification(null, false))
        main.removeCallbacks(demote)
        listenForNoisy(false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID) // a detached one stays otherwise
        inForeground = false
        tabId = null
        if (instance === this) instance = null
        stopSelf()
    }

    private fun buildNotification(s: TabSession?, playing: Boolean): Notification {
        // Private browsing leaves no trace: nothing of the page on the lock screen, in the shade or
        // in the session metadata that cars, headphones and watches read. Nor of a Space with a lock,
        // which is locked whenever Strata isn't in front (as its windows are left out of Recents).
        val engine = (application as StrataApp).engine
        val private = s != null && engine.isPrivate(s.tabId)
        val hidden = private || (s != null && engine.hasLock(s.tabId))
        val title = if (private) "Private tab" else if (hidden) "Locked tab" else s?.let { it.media.title.ifBlank { it.title.ifBlank { Urls.displayHost(it.url) } } } ?: "Strata"
        val host = if (hidden) "" else s?.let { Urls.displayHost(it.url) } ?: ""
        val art = if (hidden) null else s?.favicon
        session?.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, host)
                .apply { art?.let { putBitmap(MediaMetadataCompat.METADATA_KEY_ART, it) } }
                .build(),
        )
        session?.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_STOP)
                .setState(if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build(),
        )
        // Tapping the notification (or the lock-screen player) shows the playing tab. A Custom Tab page has none to show.
        val shown = s?.tabId?.takeIf { (application as StrataApp).store.current.tab(it)?.hidden == false }
        val show = Intent(this, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply { if (shown != null) setAction(BrowserActivity.ACTION_SHOW_TAB).putExtra(BrowserActivity.EXTRA_TAB, shown) }
        val open = PendingIntent.getActivity(this, 0, show, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        session?.setSessionActivity(open)
        // The buttons name the tab (a restarted service has no other way to know it) and say what they show.
        fun button(action: String, code: Int) = PendingIntent.getService(this, code,
            Intent(this, MediaService::class.java).setAction(action).putExtra(EXTRA_TAB, s?.tabId), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val toggle = if (playing) button(ACTION_PAUSE, 1) else button(ACTION_PLAY, 3)
        val stop = button(ACTION_STOP, 2)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(host)
            .setLargeIcon(art)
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
        main.removeCallbacks(demote)
        listenForNoisy(false)
        if (instance === this) instance = null
        // Stopped by the system while paused: the buttons name the tab and bring the service back.
        // With nothing left to resume, they would be dead controls.
        val resumable = tabId?.let { (application as StrataApp).engine.peekSession(it) }?.let { it.webView != null && it.media.has } == true
        if (!resumable) getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        session?.release()
        session = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "media"
        private const val NOTIFICATION_ID = 41
        private const val EXTRA_TAB = "tab"
        private const val ACTION_PLAY = "app.strata.browser.media.PLAY"
        private const val ACTION_PAUSE = "app.strata.browser.media.PAUSE"
        private const val ACTION_STOP = "app.strata.browser.media.STOP"
        /** How long the service stays in the foreground after playback stops (as long as the page stays visible). */
        private const val PAUSE_HOLD_MS = TabEngine.MEDIA_GRACE_MS

        // Main thread only.
        private var instance: MediaService? = null
        private var promotePending = false

        /** Called when media changes in any tab; starts, updates or stops the service (main thread). */
        fun sync(context: Context, engine: TabEngine, appInForeground: Boolean) {
            instance?.let { it.refresh(); return }
            // Starting is only allowed while the app is visible, and only for something audible.
            val owner = engine.mediaOwner(null) ?: return
            if (!appInForeground || !owner.media.playing || owner.audioMuted) return
            runCatching { ContextCompat.startForegroundService(context, Intent(context, MediaService::class.java)) }
                .onSuccess { promotePending = true }
        }
    }
}
