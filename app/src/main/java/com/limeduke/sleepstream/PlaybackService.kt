package com.limeduke.sleepstream

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class Status { IDLE, CONNECTING, PLAYING, PAUSED, RECONNECTING, NO_NETWORK, OFFLINE, NO_HEADPHONES }

data class Playback(
    val channel: Channel? = null,
    val status: Status = Status.IDLE,
    val timerEndsAt: Long? = null,
    val timerMinutes: Int? = null,
)

/** Shared with the UI, which runs in the same process. */
val playback = MutableStateFlow(Playback())

/** The app's own volume, 0..1. Does not affect the phone's volume. */
val appVolume = MutableStateFlow(1f)

/**
 * Plays the audio and keeps it alive all night:
 *  - player error       -> retry with growing delay
 *  - audio stalls       -> the guard fetches a new token and a new stream
 *  - network gone       -> waits and restarts as soon as it's back
 *  - process killed     -> the system restarts the service and it resumes
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    // Not Main.immediate: connect() must store its job before the job starts running.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + CoroutineExceptionHandler { _, error ->
        // An unexpected error should become a retry, never a crash.
        note("Unexpected error: ${error.stackTraceToString()}")
        if (wanted) connect(5_000)
    })
    private lateinit var exo: ExoPlayer
    private lateinit var player: SleepPlayer
    private lateinit var session: MediaSession
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock
    private lateinit var connectivity: ConnectivityManager

    /** The user wants to hear audio right now, whether or not any is actually coming. */
    var wanted = false
        private set
    private var connectJob: Job? = null
    private var guardJob: Job? = null
    private var attempts = 0
    private var offlineSince = 0L
    private var queue = emptyList<String>()
    private var lastPosition = 0L
    private var lastProgressAt = 0L
    private var playingSince = 0L
    private var fade = 0f
    private var waitingSince = 0L
    private var routeCheckedAt = 0L

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            scope.launch {
                val status = playback.value.status
                if (wanted && (status == Status.NO_NETWORK || status == Status.RECONNECTING)) {
                    note("Network is back")
                    setStatus(Status.CONNECTING)
                    connect()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sleepstream:play")
            .apply { setReferenceCounted(false) }
        @Suppress("DEPRECATION")
        wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "sleepstream:play")
            .apply { setReferenceCounted(false) }
        connectivity = getSystemService(ConnectivityManager::class.java)
        connectivity.registerDefaultNetworkCallback(networkCallback)

        val audio = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        exo = ExoPlayer.Builder(this)
            .setAudioAttributes(audio, true)
            // If the headphones disconnect we pause instead of blasting into the room.
            .setHandleAudioBecomingNoisy(true)
            .build()
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
        exo.addListener(listener)
        scope.launch { appVolume.collect { applyVolume() } }
        player = SleepPlayer(exo, this)

        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        session = MediaSession.Builder(this, player).setCallback(callback).setSessionActivity(openApp).build()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply { setSmallIcon(R.drawable.ic_moon) }
        )
        // Otherwise the session is only registered when the app opens, and after a restart in the background
        // the service would get neither a notification nor foreground status.
        addSession(session)
    }

    private var shownNotification: List<Any?>? = null
    private var shownAt = 0L

    /** A live stream changes several times a second. Only redraw the notification when something visible changes, or the phone gets warm. */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        val p = session.player
        val key = listOf(
            p.mediaMetadata.title, p.mediaMetadata.artist, p.playWhenReady, p.playbackState,
            p.currentTimeline.isEmpty, startInForegroundRequired,
        )
        val now = SystemClock.elapsedRealtime()
        if (key == shownNotification && now - shownAt < 60_000) return
        shownNotification = key
        shownAt = now
        super.onUpdateNotification(session, startInForegroundRequired)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // A null intent means the system restarted us after the process died.
        if ((intent == null || intent.action == ACTION_RESUME) && !wanted) {
            val active = Store.loadResumable()
            if (active == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            note("Resuming after restart")
            playback.value = Playback(timerEndsAt = active.timerEndsAt)
            start(active.channel)
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!wanted) end()
    }

    override fun onDestroy() {
        connectivity.unregisterNetworkCallback(networkCallback)
        running = false
        scope.cancel()
        session.release()
        exo.release()
        releaseLocks()
        playback.value = Playback()
        super.onDestroy()
    }

    // --- Control ------------------------------------------------------------

    private fun start(channel: Channel) {
        playback.update { Playback(channel, Status.CONNECTING, it.timerEndsAt, it.timerMinutes) }
        // Placeholder so the notification and foreground service exist before the stream is fetched.
        exo.stop()
        exo.setMediaItem(mediaItem(channel, "https://usher.ttvnw.net/"))
        resume()
    }

    fun resume() {
        val channel = playback.value.channel ?: return
        wanted = true
        running = true
        Watchdog.arm(this)
        attempts = 0
        offlineSince = 0
        acquireLocks()
        Store.saveActive(channel, playback.value.timerEndsAt)
        setStatus(Status.CONNECTING)
        exo.playWhenReady = true
        connect()
        startGuard()
    }

    fun pause() {
        halt()
        exo.playWhenReady = false
        setStatus(Status.PAUSED)
    }

    /** Stops completely and removes the notification. */
    fun end() {
        halt()
        exo.playWhenReady = false
        exo.stop()
        exo.clearMediaItems()
        playback.value = Playback()
        player.refresh()
        stopSelf()
    }

    private fun halt() {
        wanted = false
        running = false
        Watchdog.cancel(this)
        connectJob?.cancel()
        guardJob?.cancel()
        Store.saveActive(null, null)
        releaseLocks()
    }

    private fun setTimer(minutes: Int) {
        val endsAt = if (minutes > 0) System.currentTimeMillis() + minutes * 60_000L else null
        playback.update { it.copy(timerEndsAt = endsAt, timerMinutes = minutes.takeIf { m -> m > 0 }) }
        if (wanted) Store.saveActive(playback.value.channel, endsAt)
    }

    // --- Connection and retries --------------------------------------------

    private fun connect(afterMs: Long = 0) {
        connectJob?.cancel()
        connectJob = scope.launch {
            delay(afterMs)
            val channel = playback.value.channel ?: return@launch
            if (!headphonesOk()) {
                waitForHeadphones()
                return@launch
            }
            if (connectivity.activeNetwork == null) {
                note("No network, waiting")
                setStatus(Status.NO_NETWORK)
                // The network callback wakes us; this is just a safety net.
                connect(60_000)
                return@launch
            }
            try {
                val stream = Api.audioStream(channel.login)
                note("Stream fetched, adFree=${stream.adFree}")
                val updated = channel.copy(
                    startedAt = stream.startedAt, title = stream.title.ifEmpty { channel.title },
                )
                playback.update { it.copy(channel = updated) }
                fade = 0f
                applyVolume()
                exo.setMediaItem(mediaItem(updated, stream.url))
                exo.prepare()
                markProgress()
            } catch (e: CancellationException) {
                throw e
            } catch (_: OfflineException) {
                onOffline()
            } catch (e: Exception) {
                retry(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun headphonesOk() = !Store.requireHeadphones || Headphones.active(this)

    private fun waitForHeadphones() {
        if (!wanted) return
        note("No headphones, waiting")
        connectJob?.cancel()
        fade = 0f
        applyVolume()
        exo.stop()
        exo.playWhenReady = true
        waitingSince = SystemClock.elapsedRealtime()
        setStatus(Status.NO_HEADPHONES)
    }

    private fun retry(reason: String) {
        if (!wanted) return
        val wait = BACKOFF_S[attempts.coerceAtMost(BACKOFF_S.lastIndex)]
        attempts++
        note("Attempt $attempts in $wait s: $reason")
        setStatus(Status.RECONNECTING)
        connect(wait * 1000L)
    }

    private suspend fun onOffline() {
        val now = SystemClock.elapsedRealtime()
        if (offlineSince == 0L) offlineSince = now
        setStatus(Status.OFFLINE)
        val expired = now - offlineSince >= Store.offlineMinutes * 60_000L
        if (expired && Store.whenOffline == WhenOffline.STOP) {
            note("Stream ended, stopping")
            end()
            return
        }
        if (expired && Store.whenOffline == WhenOffline.NEXT) {
            val next = nextChannel()
            if (next != null) {
                note("Stream ended, switching to next")
                start(next)
                return
            }
        }
        connect(if (expired) 60_000 else 20_000)
    }

    /**
     * The first live channel on the priority list, regardless of game. Otherwise the next stream in the same game. Followed channels first: the one
     * right below the current one in the list as it looked at start, otherwise the top one. If no followed channel is live in the game, take the game's biggest stream.
     */
    private suspend fun nextChannel(): Channel? {
        val current = playback.value.channel?.login ?: return null
        val live = try {
            val favorites = Store.favorites.value.filter { it != current }
            if (favorites.isNotEmpty()) {
                Api.liveAmong(favorites).firstOrNull()?.let {
                    note("Next from priority list")
                    return it
                }
            }
            val game = Api.lastGame(current)
            val followed = try {
                Api.followedLive()
            } catch (e: LoginExpiredException) {
                if (game == null) throw e
                emptyList()
            }
            note("Looking for next in: ${game ?: "all games"}")
            val skip = Store.excluded.value + current
            followed.filter { it.login !in skip && (game == null || it.game == game) }
                .ifEmpty { game?.let { Api.liveInGame(it) }.orEmpty().filter { it.login !in skip } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            note("Couldn't fetch next: ${e.message}")
            return null
        }
        val position = queue.indexOf(current)
        val order = if (position < 0) queue else queue.drop(position + 1) + queue.take(position)
        return order.firstNotNullOfOrNull { login -> live.find { it.login == login } } ?: live.firstOrNull()
    }

    // --- Guard: detects silent stalls and handles timer and fading -----------

    private fun startGuard() {
        guardJob?.cancel()
        markProgress()
        guardJob = scope.launch {
            var armedAt = SystemClock.elapsedRealtime()
            while (isActive) {
                delay(500)
                try {
                    val now = SystemClock.elapsedRealtime()
                    if (now - armedAt > 60_000) {
                        armedAt = now
                        Watchdog.arm(this@PlaybackService)
                    }
                    if (!guardTick(now)) return@launch
                } catch (e: Exception) {
                    note("Error in guard: $e")
                }
            }
        }
    }

    /** One guard tick. False when the sleep timer has stopped playback. */
    private fun guardTick(now: Long): Boolean {
        val left = playback.value.timerEndsAt?.let { it - System.currentTimeMillis() }
        if (left != null && left <= 0) {
            note("Sleep timer expired")
            end()
            return false
        }

        if (playback.value.status == Status.NO_HEADPHONES) {
            if (headphonesOk()) {
                note("Headphones connected")
                attempts = 0
                setStatus(Status.CONNECTING)
                markProgress()
                connect()
            } else if (now - waitingSince > HEADPHONES_MS) {
                note("No headphones for a long time, stopping")
                end()
                return false
            }
            return true
        }
        if (now - routeCheckedAt >= 1_000) {
            routeCheckedAt = now
            if (!headphonesOk()) {
                waitForHeadphones()
                return true
            }
        }

        val position = absolutePosition()
        if (exo.isPlaying && position != lastPosition) {
            lastPosition = position
            lastProgressAt = now
            if (playingSince == 0L) playingSince = now
            if (now - playingSince > 30_000) {
                attempts = 0
                offlineSince = 0
            }
        } else if (exo.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
            lastProgressAt = now // e.g. a phone call, not a stall
        }

        if (connectJob?.isActive != true && now - lastProgressAt > STALL_MS) {
            playingSince = 0
            retry("audio stalled")
        }

        val fadeIn = if (playingSince == 0L) 0f else ((now - playingSince) / 3_000f).coerceIn(0f, 1f)
        val fadeOut = if (left == null) 1f else (left / 60_000f).coerceIn(0f, 1f)
        fade = fadeIn * fadeOut
        applyVolume()
        return true
    }

    /** Quadratic curve, so the slider is fine-grained at low levels. */
    private fun applyVolume() {
        exo.volume = fade * appVolume.value * appVolume.value
    }

    private fun markProgress() {
        lastProgressAt = SystemClock.elapsedRealtime()
        lastPosition = absolutePosition()
        playingSince = 0
    }

    /** The position in a live window is relative, so we add how far the window has moved. */
    private fun absolutePosition(): Long {
        val timeline = exo.currentTimeline
        if (timeline.isEmpty) return 0
        val window = timeline.getWindow(exo.currentMediaItemIndex, Timeline.Window())
        return window.positionInFirstPeriodMs + exo.currentPosition
    }

    private val listener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) = retry(error.errorCodeName)

        override fun onPlaybackStateChanged(playbackState: Int) {
            // The playlist ended: either the stream is over or the server switched.
            if (playbackState == Player.STATE_ENDED) retry("stream ended")
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) setStatus(Status.PLAYING)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady || !wanted) return
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS && playingSince == 0L) {
                // We never got audio focus, e.g. right after a restart in the background. Nobody paused.
                scope.launch {
                    if (!wanted) return@launch
                    exo.stop()
                    exo.playWhenReady = true
                    retry("audio focus denied")
                }
            } else if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY && Store.requireHeadphones) {
                scope.launch { waitForHeadphones() }
            } else {
                // Another app took over the audio.
                pause()
            }
        }
    }

    private fun setStatus(status: Status) {
        playback.update { it.copy(status = status) }
        // The notification shows the stream title, or why it's silent. Same URL, so the audio is unaffected.
        val item = exo.currentMediaItem
        val channel = playback.value.channel
        if (item != null && channel != null) {
            val metadata = metadata(channel, status)
            if (metadata != item.mediaMetadata) {
                exo.replaceMediaItem(exo.currentMediaItemIndex, item.buildUpon().setMediaMetadata(metadata).build())
            }
        }
        player.refresh()
    }

    private fun metadata(channel: Channel, status: Status): MediaMetadata {
        val line = when (status) {
            Status.CONNECTING -> "Connecting"
            Status.RECONNECTING -> "Reconnecting"
            Status.NO_NETWORK -> "No network"
            Status.OFFLINE -> "Offline"
            Status.NO_HEADPHONES -> "Connect headphones"
            else -> channel.title.ifEmpty { "Live" }
        }
        return MediaMetadata.Builder()
            .setTitle(channel.name)
            .setArtist(line)
            .setArtworkUri(channel.avatar.takeIf { it.isNotEmpty() }?.let(Uri::parse))
            .build()
    }

    private fun mediaItem(channel: Channel, url: String): MediaItem {
        // Stay a bit behind live: more buffer to draw on, and never a changed speed.
        val live = MediaItem.LiveConfiguration.Builder()
            .setTargetOffsetMs(20_000).setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build()
        return MediaItem.Builder()
            .setMediaId(channel.login)
            .setUri(url)
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .setLiveConfiguration(live)
            .setMediaMetadata(metadata(channel, playback.value.status))
            .build()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        wakeLock.acquire()
        wifiLock.acquire()
    }

    private fun releaseLocks() {
        if (wakeLock.isHeld) wakeLock.release()
        if (wifiLock.isHeld) wifiLock.release()
    }

    private val callback = object : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
            if (controller.packageName == packageName) {
                listOf(CMD_PLAY, CMD_TIMER, CMD_END).forEach { commands.add(SessionCommand(it, Bundle.EMPTY)) }
            }
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands.build()).build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_PLAY -> {
                    queue = Api.lastLive.map { it.login }
                    start(Channel(
                        login = args.getString("login").orEmpty(),
                        name = args.getString("name").orEmpty(),
                        avatar = args.getString("avatar").orEmpty(),
                        title = args.getString("title").orEmpty(),
                    ))
                }
                CMD_TIMER -> setTimer(args.getInt("minutes"))
                CMD_END -> end()
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    companion object {
        const val ACTION_RESUME = "com.limeduke.sleepstream.RESUME"

        @Volatile
        var running = false
            private set
        const val CMD_PLAY = "play_channel"
        const val CMD_TIMER = "set_timer"
        const val CMD_END = "end"
        private const val HEADPHONES_MS = 30 * 60_000L
        private const val STALL_MS = 15_000L
        private val BACKOFF_S = listOf(1, 2, 4, 8, 15, 30)
    }
}
