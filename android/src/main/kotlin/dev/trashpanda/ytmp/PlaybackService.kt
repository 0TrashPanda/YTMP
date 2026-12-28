package dev.trashpanda.ytmp

import dev.trashpanda.ytmp.host.RoomFollower
import dev.trashpanda.ytmp.host.RoomLink
import dev.trashpanda.ytmp.host.FollowedRoom
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.ServiceInfo
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import android.content.Intent
import android.view.KeyEvent
import android.database.ContentObserver
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TeeDataSource
import dev.trashpanda.ytmp.host.LocalHost
import dev.trashpanda.ytmp.host.NearbyPlaying
import dev.trashpanda.ytmp.host.SongCache
import dev.trashpanda.ytmp.core.SourceBlocked
import dev.trashpanda.ytmp.protocol.Command
import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.Song
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import kotlinx.coroutines.CancellationException
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * Plays the room's audio with ExoPlayer, in sync with the host.
 *
 * The media session gives lock screen, notification and headphone/Bluetooth controls. Those
 * controls don't act on the local player: they become room commands (see [RoomPlayer]), and
 * the resulting room state comes back through [PlaybackHub.target].
 *
 * What should play comes from the page ([PlaybackHub.target]), but while the player's own
 * room connection ([RoomFollower]) is up, the room's song, stream and clock come from that
 * instead: Android freezes the page after a few minutes with the screen off.
 *
 * Songs play from the host's direct stream URL. When that doesn't work here (YouTube's links
 * are tied to the host's internet connection), the phone looks songs up itself with its own
 * YouTube Music module for the rest of the room, and streams through the host only when that
 * fails too (see docs/implementation/outputs/playback-sync.md).
 *
 * Before all that, a song downloaded or cached on this phone plays from here; what plays from
 * elsewhere goes into the song cache as it passes ([CacheSink], docs/implementation/sources/song-cache.md).
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var exo: ExoPlayer
    private lateinit var session: MediaSession
    /** What could be heard as a stutter, in the app's log files. */
    private lateinit var health: PlayerHealth

    private val sync = SyncCorrection()
    private var settledAt = 0L

    /** Where the audio really is (ExoPlayer's own position moves in steps). */
    private lateinit var audioClock: AudioClock

    /** The room's clock offset as used here: follows the target's gently (see [OFFSET_SLEW_MS][SyncCorrection.OFFSET_SLEW_MS]). */
    private var clockOffset: Double? = null

    private var loadedItemId: String? = null
    /** The song of [loadedItemId], for the song cache. */
    private var loadedSong: TargetItem? = null
    /** Songs the player may keep as they play (by song ID): [CacheSink] asks. Any thread. */
    private val copying = java.util.concurrent.ConcurrentHashMap<String, Song>()
    /** This item's file on the phone didn't play: from elsewhere then. */
    private var savedFailedItemId: String? = null
    private val cache get() = (application as YtmpApp).host.cache
    /** The song this phone told the room it has loaded ([reportReady]). */
    private var readySent: String? = null
    private var loadedUrl: String? = null

    /**
     * Where songs in this room come from, after what worked so far: looked up on this phone
     * first (the room's host then needn't, see SetListening.ownLookups), else the room's link.
     */
    private var preferred = Source.OWN

    /** Where the loaded song comes from. */
    private var source = Source.DIRECT

    /** This item goes through the host: its own link didn't work. */
    private var hostItemId: String? = null

    /** The item whose YouTube link was refused while it played, and the host getting it meanwhile ([warmHost]). */
    private var warming: Pair<String, Job>? = null

    /** The room [preferred] was learned in. */
    private var sourceRoom: RoomLink? = null

    /** Stream links this phone looked up itself, by song ID. Main thread only. */
    private val ownLinks = mutableMapOf<String, String>()
    /** This phone's links YouTube refused, by when they expire (ms): the module gives another one next time. */
    private val refusedLinks = mutableMapOf<String, Long>()
    private val lookingUp = mutableSetOf<String>()
    /** The next song [lookUpNext] last looked up ahead of time. */
    private var lookedUpNext: String? = null

    /** How often the current song was tried again after it didn't play from anywhere, by item. */
    private val retries = mutableMapOf<String, Int>()

    /** YouTube's bot check stopped this phone's lookup of this item: when lookups go again (epoch ms). */
    private var blocked: Pair<String, Long>? = null

    /** The item nothing here could play, and whether the room has stopped on it since: starting it again is a new try. */
    private var gaveUpOn: String? = null
    private var stoppedSince = false

    /** How often the current song was loaded again from the same source after a player error that isn't the source's ([recoversInPlace]), by item. */
    private val inPlace = mutableMapOf<String, Int>()

    private val follower = RoomFollower()

    /** What the player follows right now: the page's target, with the room parts from [follower]. */
    private var current: PlaybackTarget? = null

    /** The last room state from [follower], kept while it reconnects. */
    private var lastFollowed: FollowedRoom? = null

    /** Stopped here because another app took the audio; until the page has switched "Play here" off. */
    private var stoppedHere = false
    /**
     * Whose pause stopped playing here while others listened: then the next play plays here
     * again, for [RESUME_WINDOW_MS] (the song stays on the lock screen, paused). The earbuds'
     * play (back in) only after their own pause. Cleared once "Play here" was switched on or
     * off on the page, or anything else stopped it.
     */
    private var stoppedBy: StoppedBy? = null
    private var resumeWindow: Job? = null
    /** Playing here again ([resumeHere]) until the page has switched "Play here" back on itself. */
    private var resumedHere = false
    private lateinit var roomPlayer: RoomPlayer

    /** The session's player while the room plays on speakers or TVs and not here ([speakersShown]). */
    private lateinit var speakerPlayer: SpeakerPlayer
    private var speakersShown = false

    /** Headphones were unplugged and the room was asked to pause: stay quiet until it has. */
    private var pausingRoom = false

    /**
     * Listening alone, this device was behind (or ahead) by itself, e.g. buffering at the start
     * of a song: the room was asked to seek to where this device is. Until the room answers.
     */
    private var roomSeekTo: Long? = null

    /** The room didn't follow a [roomSeekTo] during this song, so don't keep asking. */
    private var roomWontFollow: String? = null

    /** The sleep timer's fade-out (0–1), on top of the room's volume. */
    private var sleepFade = 1f

    /** The phone's media volume in the room, which your other devices can set ([RemoteVolume]). */
    private val remoteVolume = RemoteVolume()
    private lateinit var audioManager: AudioManager
    private var volumeReport: Job? = null

    /** The volume buttons (or anything else) changed the media volume: tell the room. */
    private val volumeObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = reportVolume()
    }

    /** "Keep playing with other apps" is on ([PlaybackTarget.mixWithOtherApps]), see [setMixing]. */
    private val mixing = MutableStateFlow(false)

    /** When the player started waiting for data (elapsedRealtime), to log long buffering. */
    private var bufferingSince: Long? = null

    /** The room's last play position and time, to see when someone seeks, pauses or plays. */
    private var lastAnchor: Triple<String?, Long, Long>? = null

    /**
     * The room plays here: stay awake and on Wi-Fi also between songs. ExoPlayer's own locks
     * end with each song, and some phones (a Galaxy A20e) drop Wi-Fi within a second in deep
     * sleep, so the next song could never load.
     */
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock

    /**
     * "Play here" is on and the room has a song, playing or paused: the player stays in the
     * foreground. Between songs that keeps its network in deep sleep (Android cuts background
     * apps off), and paused it stays on the lock screen to play again, like YTM.
     */
    private var keepForeground = false

    /**
     * A song to play here is still being looked up and the player has nothing yet, so Media3
     * shows no notification: [holdWhileLoading]'s own one keeps this service in the foreground.
     */
    private var loadingShown = false
    private lateinit var openApp: PendingIntent

    override fun onCreate() {
        super.onCreate()
        // The speed is set on the AudioTrack, so a correction is heard at once (not only after
        // the audio already buffered), and [AudioClock] reads where the audio really is. The
        // equalizer for what the phone plays on now goes over the sound on its way there.
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                AudioClock(
                    DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(true)
                        .setAudioProcessors(arrayOf<AudioProcessor>(EqualizerProcessor { Equalizers.settings }))
                        .build()
                ).also { audioClock = it }
        }
        exo = ExoPlayer.Builder(this, renderers)
            .setAudioAttributes(MUSIC, /* handleAudioFocus = */ true) // Until the page says otherwise: see [setMixing].
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            // A song loads in one go, so the radio can sleep, and goes on through network switches ([Loading]).
            .setLoadControl(Loading.control())
            // YouTube's links in pieces: asked for in one go, YouTube sends them too slowly. What
            // it reads goes into the song cache too.
            .setMediaSourceFactory(DefaultMediaSourceFactory(cachingSources()).setLoadErrorHandlingPolicy(Loading.errors))
            .build()
        exo.addListener(listener)
        exo.addAnalyticsListener(refusals)
        health = PlayerHealth(this, exo).also { it.start() }
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ytmp:playback").apply { setReferenceCounted(false) }
        @Suppress("DEPRECATION") // What ExoPlayer itself uses; the replacement only works with the screen on.
        wifiLock = getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ytmp:playback").apply { setReferenceCounted(false) }

        openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, RoomPlayer(exo).also { roomPlayer = it }).setSessionActivity(openApp).setCallback(Earbuds()).build()

        speakerPlayer = SpeakerPlayer(SpeakerControls())
        // The home screen widget shows what the session shows.
        exo.addListener(sessionListener)
        speakerPlayer.addListener(sessionListener)
        PlaybackHub.sessionPlayPause = widgetPlayPause

        PlaybackHub.followerCommands = follower::command
        audioManager = getSystemService(AudioManager::class.java)
        contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, volumeObserver)
        scope.launch {
            follower.room.collect { room ->
                when (val action = room?.let { remoteVolume.update(it, mediaVolume()) }) {
                    is RemoteVolume.Action.Apply -> {
                        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        Log.i(TAG, "volume ${(action.volume * 100).roundToInt()}%, set from another device")
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, (action.volume * max).roundToInt(), 0)
                        // The phone has fewer steps: the room hears the one it got.
                        reportVolume()
                    }
                    RemoteVolume.Action.Report -> reportVolume()
                    null -> Unit
                }
            }
        }
        val nearby = (application as YtmpApp).host.nearby.playing
        scope.launch {
            combine(PlaybackHub.target, nearby, ::Pair).collect { (target, near) ->
                if (target?.enabled != true) stoppedHere = false
                if (target?.enabled == true) {
                    stoppedBy = null
                    resumedHere = false
                }
                // Also while it plays on speakers, for the notification (the page freezes with the screen off).
                val onSpeakers = target != null && (target.elsewhere || near?.roomCode == target.room?.code)
                follower.follow(target?.room?.takeIf { target.enabled || resumedHere || onSpeakers })
            }
        }
        scope.launch {
            combine(PlaybackHub.target, follower.room) { target, room -> merge(target, room) }.collect {
                apply(it)
                // A song added (or autoplay's next) after this one loaded: looked up now, not when it starts.
                if (source == Source.OWN && loadedItemId != null) lookUpNext()
                // A song added (or a new next one) once this one is all loaded: fetched now too.
                if (allLoaded()) fetchNext()
                publishSession()
            }
        }
        scope.launch {
            combine(PlaybackHub.target, follower.room, nearby, ::Triple).collect { (target, room, near) ->
                showSpeakers(target, room, near)
                publishSession()
            }
        }
        // The sleep timer: runs here, so it works with the page frozen (screen off).
        scope.launch {
            PlaybackHub.sleep.collectLatest { setting ->
                if (setting == null) return@collectLatest setFade(1f)
                Log.i(TAG, "sleep timer: ${setting.endsAt?.let { "in ${(it - System.currentTimeMillis()) / 1000} s" } ?: "at the end of ${current?.item?.songId}"}")
                while (isActive) {
                    val left = sleepLeft(setting)
                    setFade((left.toFloat() / SLEEP_FADE_MS).coerceIn(0f, 1f))
                    if (left <= 0) return@collectLatest goToSleep()
                    // Once a second, more often while it fades.
                    delay(if (left > SLEEP_FADE_MS + 1000) minOf(1000, left - SLEEP_FADE_MS) else 200)
                }
            }
        }
        // Drift correction: the host's clock keeps moving, so check regularly, but only while
        // this device plays (a paused or empty player has nothing to correct: [apply] handles it).
        scope.launch {
            measuring.collectLatest { on ->
                while (on && isActive) {
                    delay(sampleInterval())
                    current?.let { correct(it) }
                }
            }
        }
        // Without audio focus nothing tells the player about a call, so it looks for itself
        // while it plays next to other apps.
        scope.launch {
            measuring.combine(mixing) { playing, mix -> playing && mix }.collectLatest { watch ->
                var held = false
                while (watch && isActive) {
                    delay(CALL_CHECK_MS)
                    val now = heldForCall()
                    if (now == held) continue
                    held = now
                    Log.i(TAG, if (now) "a call started: quiet here until it's over" else "the call is over: playing here again")
                    current?.let { correct(it) }
                }
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    private fun cachingSources(): DataSource.Factory {
        val chunked = ChunkedDataSource.Factory(DefaultDataSource.Factory(this))
        return DataSource.Factory {
            TeeDataSource(chunked.createDataSource(), CacheSink { songId -> copying[songId]?.let(cache::copy) })
        }
    }

    override fun onUpdateNotificationAsync(session: MediaSession, startInForegroundRequired: Boolean): ListenableFuture<Void?> {
        // With nothing loaded Media3 would take the notification away, and with it the foreground.
        if (holdWhileLoading()) return Futures.immediateVoidFuture()
        // Media3 1.11 reads this flag only here: the two-argument onUpdateNotification this used to
        // override drops it, so [keepForeground] never did anything.
        return super.onUpdateNotificationAsync(session, startInForegroundRequired || keepForeground)
    }

    /**
     * A song was picked to play here but is still being looked up (a few seconds), and the player
     * has nothing loaded yet, as right after the app starts. Media3 shows a notification (and
     * keeps this service running in the foreground) only once a song is loaded, so if the screen
     * went off now this service would stop with the app's page, and the song would wait until the
     * app is opened again. So it comes to the foreground at once, while the app is still on screen
     * (Android allows that only then), with a notification of its own under Media3's ID: Media3's
     * replaces it as soon as the song is loaded. True while it is shown.
     */
    private fun holdWhileLoading(): Boolean {
        val target = current
        val nothingLoaded = exo.currentTimeline.isEmpty
        // Once shown, also until the loaded song is prepared: Media3 shows nothing for it before.
        val notYet = nothingLoaded || loadingShown && exo.playbackState == Player.STATE_IDLE
        val waiting = notYet && session.player === roomPlayer && target != null && target.enabled && target.item != null && stoppedBy == null
        if (waiting && !loadingShown && nothingLoaded && (application as YtmpApp).visible.value) {
            val item = target.item
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID,
                    getString(androidx.media3.session.R.string.default_notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
            val notification = Notification.Builder(this, DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(item.title)
                .setContentText(item.artist)
                .setContentIntent(openApp)
                .setOngoing(true)
                .build()
            try {
                startForegroundService(Intent(this, PlaybackService::class.java))
                ServiceCompat.startForeground(this, DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                loadingShown = true
                Log.i(TAG, "${item.songId} is looked up: in the foreground already, so it plays with the screen off")
            } catch (e: Exception) {
                Log.w(TAG, "couldn't come to the foreground while ${item.songId} is looked up", e)
            }
        } else if (!waiting && loadingShown) {
            loadingShown = false
            // Not wanted after all (stopped, another song, failed): gone again. A loaded song's
            // notification is Media3's from here on, under the same ID.
            if (nothingLoaded) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        return loadingShown
    }

    /**
     * A media button (headphones, Bluetooth, lock screen) while nothing plays here: Android starts
     * this service in the foreground for it, and it must show a notification within seconds or
     * the app is stopped as not responding, taking a room this phone hosts with it. Media3 only
     * shows one while a song is loaded here, so a short one is shown and taken away again.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON && !keepForeground) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(BUTTON_CHANNEL, "Media buttons", NotificationManager.IMPORTANCE_MIN))
            val notification = Notification.Builder(this, BUTTON_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("YTMP")
                .build()
            try {
                ServiceCompat.startForeground(this, BUTTON_NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            } catch (e: Exception) {
                Log.w(TAG, "media button: couldn't come to the foreground", e)
            }
        }
        return result
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The web app (and with it the room connection) is gone, so playback can't follow the room anymore.
        exo.stop()
        stopSelf()
    }

    override fun onDestroy() {
        if (PlaybackHub.followerCommands == follower::command) PlaybackHub.followerCommands = null
        PlaybackHub.speakerSession.value = null
        if (PlaybackHub.sessionPlayPause === widgetPlayPause) PlaybackHub.sessionPlayPause = null
        PlaybackHub.session.value = null
        contentResolver.unregisterContentObserver(volumeObserver)
        holdLocks(false)
        health.stop()
        follower.close()
        scope.cancel()
        session.release()
        speakerPlayer.release()
        // Releasing can time out (the player's thread is stuck, e.g. as the network goes):
        // Media3 tells that to the listeners as a player error, and this service, gone by
        // then, would load the song again from another source.
        exo.removeListener(listener)
        exo.removeListener(sessionListener)
        exo.removeAnalyticsListener(refusals)
        exo.release()
        super.onDestroy()
    }

    /** The media volume (what the volume buttons change), 0–1. */
    private fun mediaVolume(): Double =
        audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toDouble() / audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    /** Tells the room the media volume, once it rests a moment (the buttons move it in steps). */
    private fun reportVolume() {
        volumeReport?.cancel()
        volumeReport = scope.launch {
            delay(VOLUME_REPORT_DELAY_MS)
            val room = follower.room.value ?: return@launch
            val volume = mediaVolume()
            if (room.state.participants.firstOrNull { it.id == room.participantId }?.let { it.accountId != null && it.volume != volume } != true) return@launch
            follower.command(ProtocolJson.encodeToString(Command.serializer(), Command.SetDeviceVolume(volume)))
        }
    }

    /** The page's [target], with the room's song, stream and clock from [live] when it's the same room. */
    private fun merge(target: PlaybackTarget?, live: FollowedRoom?): PlaybackTarget? {
        if (target == null) return null
        if (live != null) lastFollowed = live
        // While the follower reconnects, its last state is still better than a frozen page's,
        // unless the page has heard of something newer (every change moves the host time).
        val room = live ?: lastFollowed?.takeIf { it.link == target.room && it.state.playback.hostTimeMs >= target.hostTimeMs }
        val followed = if (room != null && room.link == target.room) {
            val now = room.state.nowPlaying
            target.copy(
                item = now?.let { TargetItem.of(it.item.itemId, it.item.song) },
                streamUrl = now?.streamUrl,
                proxyUrl = now?.let { "${room.link.hostUrl.trimEnd('/')}/api/audio/${Uri.encode(it.item.song.id)}" },
                playing = room.state.playback.playing,
                positionMs = room.state.playback.positionMs,
                hostTimeMs = room.state.playback.hostTimeMs,
                starting = room.state.playback.starting,
                speed = room.state.playback.speed.toFloat(),
                clockOffset = room.clockOffset,
                alone = room.alone,
            )
        } else {
            target
        }
        return when {
            stoppedHere -> followed.copy(enabled = false)
            resumedHere -> followed.copy(enabled = true)
            else -> followed
        }
    }

    private var lastTarget: PlaybackTarget? = null

    /** Something plays here, so [correct] runs every [sampleInterval]. */
    private val measuring = MutableStateFlow(false)

    /**
     * Listening alone, only big drift matters ([SyncCorrection.ALONE_TOLERANCE_MS]), so after the
     * first measurement following a load or seek (which catches a slow start), measure less often:
     * fewer wake-ups with the screen off.
     */
    private fun sampleInterval(): Long {
        val settledFor = SystemClock.elapsedRealtime() - settledAt
        return if (current?.alone == true && settledFor > SyncCorrection.QUICK_MEASURE_MS) SyncCorrection.ALONE_SAMPLE_INTERVAL_MS
        else SyncCorrection.SAMPLE_INTERVAL_MS
    }

    private fun apply(target: PlaybackTarget?) {
        current = target
        // Before anything can start playing, so a new song or a restarted service never asks for the focus.
        if (target != null) setMixing(target.mixWithOtherApps)
        roomPlayer.updateCommands()
        lastTarget?.let { old ->
            if (target != null && (old.clockOffset != target.clockOffset || old.hostTimeMs != target.hostTimeMs)) {
                val now = System.currentTimeMillis()
                Log.d(TAG, "target moved ${SyncCorrection.targetPosition(target, now) - SyncCorrection.targetPosition(old, now)} ms " +
                    "(clock offset ${old.clockOffset.toLong()} -> ${target.clockOffset.toLong()})")
            }
        }
        lastTarget = target
        measuring.value = target != null && target.enabled && target.playing && target.item != null
        holdLocks(measuring.value)
        setKeepForeground(target != null && target.enabled && target.item != null || speakersShown)
        if (target?.room != null && target.room.hostUrl != sourceRoom?.hostUrl) {
            sourceRoom = target.room
            preferred = Source.OWN
            hostItemId = null
            clockOffset = null
        }
        val item = target?.item
        if (target != null && item != null) tryAgainWithRoom(target, item)
        val chosen = if (target != null && item != null) sourceFor(target, item) else Source.DIRECT
        val link = target?.let { if (item != null) urlFor(it, item, chosen) else null }
        // The song that plays here goes on from what it loaded (see [keepsLoaded]).
        val keep = item != null && keepsLoaded(
            sameSong = item.itemId == loadedItemId && loadedUrl != null,
            playerWorks = exo.playbackState != Player.STATE_IDLE && exo.playerError == null,
            loadedFromPhone = source == Source.SAVED, nowFromPhone = chosen == Source.SAVED, hasLink = link != null,
        )
        val from = if (keep) source else chosen
        val url = if (keep) loadedUrl else link
        if (target == null || !target.enabled || item == null || url == null) {
            exo.playWhenReady = false
            // Stopped by a pause that Play undoes: the song stays on the lock screen.
            if (target == null || item == null || !target.enabled && stoppedBy == null) unload()
            holdWhileLoading()
            return
        }

        if (item.itemId != loadedItemId || url != loadedUrl) {
            if (item.itemId != loadedItemId) {
                leaveSong()
                startSong(target, item)
                health.songStarted(item.songId, from.label)
            } else if (exo.isPlaying) {
                health.reloaded("now ${from.label}")
            }
            loadedItemId = item.itemId
            loadedUrl = url
            source = from
            // Kept as it plays (its song ID is the cache key the sink goes by), unless it's on the phone already.
            val keep = item.song?.takeIf { from != Source.SAVED && cache.takes(it) }
            if (keep != null) copying[keep.id] = keep
            Log.i(TAG, "load ${item.songId} \"${item.title}\" ${from.label} (${describe(url)})")
            val throughHost = from == Source.HOST || (from == Source.DIRECT && target.streamUrl?.startsWith("/") == true)
            PlaybackHub.audioSource(
                when {
                    from == Source.SAVED || url.startsWith(LocalHost.LOCAL_URL) -> "device"
                    throughHost -> "host"
                    from == Source.OWN -> "module"
                    else -> "youtube"
                },
                item.itemId,
            )
            // Through a host's `/api/audio/…`: whether it has the song or gets it from YouTube now.
            // This phone's own host (a room on this phone): its module looks the song up then.
            if (from != Source.SAVED) {
                val onPhone = url.startsWith(LocalHost.LOCAL_URL)
                if (onPhone || throughHost) checkHostSaved(url, item.itemId, if (onPhone) "module" else "hostYoutube")
            }
            if (from == Source.OWN) lookUpNext()
            bufferingSince = null
            exo.setMediaItem(
                MediaItem.Builder()
                    .setMediaId(item.itemId)
                    .setUri(url)
                    .setCustomCacheKey(keep?.id)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(item.title)
                            .setArtist(item.artist)
                            .setArtworkUri(item.artUrl?.let(Uri::parse))
                            .setDurationMs(item.durationMs)
                            .build(),
                    )
                    .build(),
                // A song the room starts once everyone has it: exactly from its start.
                expectedPosition(target) + if (target.starting) 0 else sync.seekLeadMs,
            )
            exo.playbackParameters = PlaybackParameters(target.speed)
            exo.prepare()
            sync.onLoaded()
            settledAt = SystemClock.elapsedRealtime() + SyncCorrection.SETTLE_MS
        }
        exo.volume = target.volume * sleepFade
        exo.setHandleAudioBecomingNoisy(target.headphones != "keep")
        // Skipping silence moves this device ahead of the room; alone, the room follows (see [correct]).
        exo.skipSilenceEnabled = target.skipSilence && target.alone && target.item?.song?.podcast != null
        if (!target.playing || !target.alone) pausingRoom = false
        followRoomJump(target)
        correct(target)
        if (exo.playbackState == Player.STATE_READY) reportReady()
    }

    /**
     * Nothing here could play this song and the room stopped on it; now it starts it again
     * (someone pressed play, or YouTube's bot check should be over): try every way again.
     */
    private fun tryAgainWithRoom(target: PlaybackTarget, item: TargetItem) {
        if (gaveUpOn != item.itemId) return
        if (!target.playing && !target.starting) {
            stoppedSince = true
            return
        }
        if (!stoppedSince) return
        Log.i(TAG, "the room starts ${item.songId} again: trying again")
        gaveUpOn = null
        blocked = null
        retries.remove(item.itemId)
        ownLinks.remove(item.songId)
        if (hostItemId == item.itemId) hostItemId = null
        readySent = null
        loadedItemId = null
    }

    /** Nothing here can play [item]: the room doesn't wait for it (see [reportReady]). */
    private fun giveUp(item: TargetItem?) {
        gaveUpOn = item?.itemId
        stoppedSince = false
        PlaybackHub.status("error")
        reportReady(failed = true)
    }

    /**
     * Plays next to other apps, or not. ExoPlayer holds Android's audio focus only while it
     * handles it. Without the focus, no other app can take it away, so nothing here pauses or
     * ducks, and starting to play takes it from nobody, so their sound goes on too.
     */
    private fun setMixing(on: Boolean) {
        if (on == mixing.value) return
        mixing.value = on
        Log.i(TAG, if (on) "playing next to other apps: no audio focus" else "using the audio focus")
        exo.setAudioAttributes(MUSIC, /* handleAudioFocus = */ !on)
    }

    /** Playing next to other apps, and a call is going on: quiet here until it's over. */
    private fun heldForCall() = mixing.value && isCallMode(audioManager.mode)

    private var stallJob: Job? = null

    /** The song this phone told the room it played to the end ([reportEnded]). */
    private var endedSent: String? = null

    /**
     * The song played to its end here: the room moves on now (PlayerEnded), rather than at a
     * length it may not know or have rounded up. The room checks it's where it is too.
     */
    private fun reportEnded() {
        val target = current ?: return
        val itemId = loadedItemId ?: return
        if (!target.enabled || !target.playing || target.item?.itemId != itemId || endedSent == itemId) return
        endedSent = itemId
        val position = maxOf(0L, exo.currentPosition - target.syncOffsetMs)
        Log.d(TAG, "played $itemId to its end at $position ms")
        PlaybackHub.command("""{"kind":"PlayerEnded","itemId":${JSONObject.quote(itemId)},"positionMs":$position}""")
    }

    /**
     * The player ran out of data in the middle of a song and still has none: if it plays alone,
     * the room waits at this position ([PlayerReady] follows when there is data again), so
     * nothing of the song is skipped.
     */
    private fun reportStall() {
        val target = current ?: return
        val itemId = loadedItemId ?: return
        if (!target.enabled || !target.playing || target.starting || !target.alone || target.item?.itemId != itemId) return
        if (exo.playbackState != Player.STATE_BUFFERING || !exo.playWhenReady) return
        readySent = null
        val position = maxOf(0L, exo.currentPosition - target.syncOffsetMs)
        Log.d(TAG, "ran out of data at $position ms -> the room waits")
        PlaybackHub.command("""{"kind":"PlayerStalled","itemId":${JSONObject.quote(itemId)},"positionMs":$position}""")
    }

    /**
     * The room waits for its players to load a new song ([PlaybackTarget.starting]): this phone
     * has it, or ([failed]) can't play it (when no player can, the room skips it, or waits on it
     * when YouTube's bot check is why, [blocked]).
     */
    private fun reportReady(failed: Boolean = false) {
        val target = current ?: return
        val itemId = loadedItemId ?: return
        if (!target.enabled || !target.starting || target.item?.itemId != itemId || readySent == itemId) return
        readySent = itemId
        Log.d(TAG, if (failed) "can't start $itemId" else "ready to start $itemId")
        // Its length too: when the room didn't look the song up itself, that's the only exact one.
        val blockedFor = blocked?.takeIf { failed && it.first == itemId }?.let { ""","blockedForMs":${maxOf(0L, it.second - System.currentTimeMillis())}""" }.orEmpty()
        val length = if (!failed && exo.duration > 0) ""","durationMs":${exo.duration}""" else ""
        PlaybackHub.command("""{"kind":"PlayerReady","itemId":${JSONObject.quote(itemId)},"failed":$failed$length$blockedFor}""")
    }

    private fun sourceFor(target: PlaybackTarget, item: TargetItem): Source = when {
        item.itemId != savedFailedItemId && cache.localUri(item.songId) != null -> Source.SAVED
        item.itemId == hostItemId -> Source.HOST
        preferred == Source.OWN -> if (canLookUp(target, item.songId)) Source.OWN else Source.DIRECT
        else -> preferred
    }

    private fun urlFor(target: PlaybackTarget, item: TargetItem, from: Source): String? = when (from) {
        Source.SAVED -> cache.localUri(item.songId)
        // A song the room's host has cached: a path on that host.
        Source.DIRECT -> target.streamUrl?.let { if (it.startsWith("/")) (target.room?.hostUrl ?: LocalHost.LOCAL_URL).trimEnd('/') + it else it }
        Source.HOST -> target.proxyUrl
        Source.OWN -> ownLink(item.songId) ?: run { lookUp(item.songId); null }
    }

    /**
     * Playing through a host ([url]: its `/api/audio/…`, the room's or this phone's own): asks
     * whether it has the song saved; when it gets it from YouTube now, the page's badge says so
     * ([notSaved]: "hostYoutube" for the room's host, "module" for this phone's). An older host
     * doesn't say: the badge stays.
     */
    private fun checkHostSaved(url: String, itemId: String, notSaved: String) {
        if (!url.contains("/api/audio/")) return
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val connection = java.net.URL(url.substringBefore('?').trimEnd('/') + "/saved").openConnection() as java.net.HttpURLConnection
                    try {
                        connection.connectTimeout = 5_000
                        connection.readTimeout = 5_000
                        if (connection.responseCode != 200) null
                        else JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).optBoolean("saved", true)
                    } finally {
                        connection.disconnect()
                    }
                }.getOrNull()
            }
            if (saved == false && loadedItemId == itemId && source != Source.SAVED) PlaybackHub.audioSource(notSaved, itemId)
        }
    }

    /** A YouTube song in a room on another host: this phone's own links work better there. */
    private fun canLookUp(target: PlaybackTarget, songId: String) =
        songId.startsWith("ytm:") && target.room != null && !isOnThisPhone(target.room)

    private fun isOnThisPhone(room: RoomLink) = Uri.parse(room.hostUrl).host in listOf("127.0.0.1", "localhost")

    /** A link looked up earlier, while it has a while left. */
    private fun ownLink(songId: String): String? {
        val url = ownLinks[songId] ?: return null
        val expires = Uri.parse(url).getQueryParameter("expire")?.toLongOrNull() ?: 0
        if (expires - System.currentTimeMillis() / 1000 > OWN_LINK_MARGIN_S) return url
        ownLinks.remove(songId)
        return null
    }

    /** Looks [songId] up with the phone's own YouTube Music module, then plays it if it's still the song. */
    private fun lookUp(songId: String) {
        if (!lookingUp.add(songId)) return
        scope.launch {
            // Starting Python takes a moment the first time: not on the main thread.
            val result = runCatching { withContext(Dispatchers.IO) { (application as YtmpApp).host.ytm }.stream(songId, refused = refusedLinks[songId]).url }
            lookingUp.remove(songId)
            result.onSuccess {
                ownLinks[songId] = it
                refusedLinks.remove(songId)
            }.onFailure { e ->
                val target = current ?: return@onFailure
                val item = target.item?.takeIf { it.songId == songId } ?: return@onFailure
                Log.w(TAG, "looking up $songId on this phone failed: ${e.message}")
                report(target, "app: looking up $songId on the phone failed (${e.message}), playing through the host")
                if (e is SourceBlocked) blocked = item.itemId to (e.retryAtMs ?: (System.currentTimeMillis() + BLOCK_RETRY_MS))
                hostItemId = item.itemId
            }
            current?.let(::apply)
        }
    }

    /** All of the song that plays here is loaded. */
    private fun allLoaded() = loadedItemId != null && !exo.isLoading && exo.duration > 0 && exo.bufferedPosition >= exo.duration

    /** The next song [fetchNext] asked the song cache for. */
    private var fetchedNext: String? = null

    /**
     * The song that plays here is all loaded: the room's next song goes into the song cache now
     * ([SongCache.fetchNext]), so it plays from the phone without a lookup or a wait, and the
     * network is used in one go rather than again in a few minutes. Not episodes (never cached).
     */
    private fun fetchNext() {
        val target = current?.takeIf { it.enabled } ?: return
        val state = lastFollowed?.takeIf { it.link == target.room }?.state ?: return
        val next = (state.queue.firstOrNull() ?: state.autoplay.firstOrNull())?.song ?: return
        if (next.id == fetchedNext || next.id == target.item?.songId || !cache.wanted(next)) return
        fetchedNext = next.id
        Log.i(TAG, "fetching the next song ${next.id} \"${next.title}\" now, with this one loaded")
        scope.launch(Dispatchers.IO) {
            val here = runCatching { cache.fetchNext(next) }.getOrDefault(false)
            Log.d(TAG, if (here) "the next song ${next.id} is on the phone" else "the next song ${next.id} wasn't fetched")
        }
    }

    /** Looks the next song up ahead of time, so it starts without waiting. */
    private fun lookUpNext() {
        val state = lastFollowed?.state ?: return
        val next = (state.queue.firstOrNull() ?: state.autoplay.firstOrNull())?.song?.id ?: return
        // Once per song: one that fails isn't asked again with every change in the room.
        if (next == lookedUpNext) return
        lookedUpNext = next
        if (next.startsWith("ytm:") && ownLink(next) == null) lookUp(next)
    }

    /**
     * Listening alone: when the room jumps (someone seeks or skips ahead 30 s), go there right
     * away instead of after the usual measuring. With others listening, [correct] handles it.
     */
    private fun followRoomJump(target: PlaybackTarget) {
        val anchor = Triple(target.item?.itemId, target.positionMs, target.hostTimeMs)
        val previous = lastAnchor
        lastAnchor = anchor
        if (previous == null || previous == anchor || previous.first != anchor.first) return
        val asked = roomSeekTo
        if (asked != null && abs(target.positionMs - asked) < ROOM_SEEK_MATCH_MS) {
            // The room followed this device: nothing to do here.
            roomSeekTo = null
            return
        }
        if (!target.alone || !target.playing || SystemClock.elapsedRealtime() < settledAt) return
        val expected = expectedPosition(target)
        if (abs(exo.currentPosition - expected) <= SyncCorrection.ALONE_TOLERANCE_MS) return
        Log.d(TAG, "room jumped -> seek")
        exo.seekTo(expected + sync.seekLeadMs)
        settledAt = SystemClock.elapsedRealtime() + SyncCorrection.SETTLE_MS
    }

    /** Keeps the local position close to the host's: a little faster or slower for small drift, a seek for large. */
    private fun correct(target: PlaybackTarget) {
        if (!target.enabled || target.item?.itemId != loadedItemId) return
        followClockOffset(target)
        val expected = expectedPosition(target)

        if (!target.playing || pausingRoom) {
            exo.playWhenReady = false
            if (abs(exo.currentPosition - expected) > PAUSED_TOLERANCE_MS) exo.seekTo(expected)
            return
        }
        if (heldForCall()) {
            // Only here, like when a call takes the audio focus: the room goes on, for everyone.
            exo.playWhenReady = false
            settledAt = maxOf(settledAt, SystemClock.elapsedRealtime() + SyncCorrection.SETTLE_MS)
            return
        }
        if (!exo.playWhenReady && !target.alone && exo.playbackState == Player.STATE_READY) {
            // Starting with others (a song the room starts, or after a pause): sound comes out a
            // moment after play, so start that far ahead, in step with the room, rather than
            // behind it and then jumping. Alone, the room follows this device instead.
            Log.d(TAG, "start at ${expected + sync.startLeadMs} ms (lead ${sync.startLeadMs} ms)")
            exo.seekTo(expected + sync.startLeadMs)
            sync.onStarted()
            settledAt = SystemClock.elapsedRealtime() + SyncCorrection.SETTLE_MS
        }
        exo.playWhenReady = true
        if (exo.playbackState == Player.STATE_ENDED) {
            // At the end, but the room started the song over (repeat one): from where the room is.
            if (expected < (target.item?.durationMs ?: 0) - SyncCorrection.SEEK_THRESHOLD_MS) {
                Log.d(TAG, "the room plays this song again -> seek to $expected")
                exo.seekTo(expected + sync.seekLeadMs)
                settledAt = SystemClock.elapsedRealtime() + SyncCorrection.SETTLE_MS
            }
            return
        }
        // Only measure while actually playing, and not right after a seek: the position needs a moment to settle.
        if (!exo.isPlaying) {
            settledAt = maxOf(settledAt, SystemClock.elapsedRealtime() + SyncCorrection.SETTLE_MS)
        }
        if (SystemClock.elapsedRealtime() < settledAt) return
        val speed = exo.playbackParameters.speed
        val drift = (audioClock.positionMs(speed) ?: return) - expected
        // Corrections are on top of the room's speed (an episode played faster or slower).
        val ownSpeed = SyncCorrection.ownSpeed(speed, target.speed)

        if (roomSeekTo != null) roomWontFollow = loadedItemId
        if (target.alone && abs(drift) > SyncCorrection.ALONE_ROOM_TOLERANCE_MS && roomSeekTo == null &&
            abs(drift) <= SyncCorrection.MAX_ROOM_FOLLOW_MS && roomWontFollow != loadedItemId
        ) {
            // Nobody else listens, so rather than jumping (which you hear), the room moves to
            // where this device is. If the room doesn't (no permission to seek), the next
            // measurement seeks here as before.
            val position = maxOf(0, exo.currentPosition - target.syncOffsetMs)
            Log.d(TAG, "alone, drift $drift ms -> room seeks to $position")
            roomSeekTo = position
            PlaybackHub.command("""{"kind":"Seek","positionMs":$position}""")
            settledAt = SystemClock.elapsedRealtime() + SyncCorrection.SETTLE_MS
            return
        }
        roomSeekTo = null

        val fix = sync.onDrift(drift, expected, ownSpeed, target.alone)
        if (fix.seekTo != null) {
            Log.d(TAG, "drift $drift ms -> seek (lead ${sync.seekLeadMs} ms)")
            health.jumped("$drift ms out of step with the room")
            exo.playbackParameters = PlaybackParameters(fix.speed * target.speed)
            exo.seekTo(fix.seekTo)
            settledAt = SystemClock.elapsedRealtime() + SyncCorrection.SETTLE_MS
        } else if (fix.speed != ownSpeed) {
            Log.d(TAG, "drift $drift ms -> speed ${fix.speed} (room ${target.speed})")
            health.speedChanged(fix.speed)
            exo.playbackParameters = PlaybackParameters(fix.speed * target.speed)
        }
    }

    /**
     * Moves [clockOffset] toward the room's latest estimate. Estimates from pings differ by
     * some ms each time; taken at once, each would look like drift to fix.
     */
    private fun followClockOffset(target: PlaybackTarget) {
        val wanted = target.clockOffset
        val used = clockOffset
        clockOffset = if (used == null || abs(wanted - used) > SyncCorrection.OFFSET_JUMP_MS) wanted
        else used + (wanted - used).coerceIn(-SyncCorrection.OFFSET_SLEW_MS, SyncCorrection.OFFSET_SLEW_MS)
    }

    private fun holdLocks(hold: Boolean) {
        if (hold == wakeLock.isHeld) return
        if (hold) {
            wakeLock.acquire()
            wifiLock.acquire()
        } else {
            wakeLock.release()
            wifiLock.release()
        }
    }

    private fun setKeepForeground(keep: Boolean) {
        if (keep == keepForeground) return
        keepForeground = keep
        triggerNotificationUpdate()
    }

    private fun expectedPosition(target: PlaybackTarget): Long =
        SyncCorrection.expectedPosition(clockOffset?.let { target.copy(clockOffset = it) } ?: target, System.currentTimeMillis())

    /**
     * A new song here. In a room elsewhere it counts as a play for this phone's song cache (rooms
     * on this phone count their own).
     */
    private fun startSong(target: PlaybackTarget, item: TargetItem) {
        loadedSong = item
        cache.playingHere = item.songId
        val song = item.song ?: return
        if (target.room != null && !isOnThisPhone(target.room)) cache.started(song)
    }

    /** The player moves on: what it kept of the song is done (or dropped), and was it heard long enough to count. */
    private fun leaveSong() {
        warming?.second?.cancel()
        warming = null
        val item = loadedSong ?: return
        loadedSong = null
        copying.remove(item.songId)
        cache.leave(item.songId)
        if (cache.playingHere == item.songId) cache.playingHere = null
        val room = sourceRoom
        val song = item.song ?: return
        if (room != null && !isOnThisPhone(room)) {
            val heard = exo.currentPosition
            cache.finished(song, heard >= SongCache.COUNTS_AFTER_MS || heard >= item.durationMs - END_MARGIN_MS)
        }
    }

    private fun unload() {
        PlaybackHub.audioSource(null, null)
        if (loadedItemId == null) return
        leaveSong()
        health.songEnded()
        loadedItemId = null
        loadedUrl = null
        exo.stop()
        exo.clearMediaItems()
    }

    /**
     * YouTube often refuses the rest of a song after its first MB (403, see
     * docs/implementation/sources/ytm-module.md). The player has that first minute and plays it,
     * and only fails once it has run out: then the host would only start getting the song, with
     * the TV player's slower lookup, and the music stopped for ~10 s. So the host starts at the
     * first refusal ([warmHost]), and when the player fails it continues from the host at once.
     */
    private val refusals = object : AnalyticsListener {
        override fun onLoadError(eventTime: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData, error: IOException, wasCanceled: Boolean) {
            val refused = generateSequence<Throwable>(error) { it.cause }.take(6)
                .any { it is HttpDataSource.InvalidResponseCodeException && it.responseCode == 403 }
            if (refused && source == Source.OWN) current?.item?.songId?.let { songId ->
                ownLinks[songId]?.takeIf { it == loadedUrl }?.let { Uri.parse(it).getQueryParameter("expire")?.toLongOrNull() }
                    ?.let { refusedLinks[songId] = it * 1000 }
            }
            if (refused && (source == Source.DIRECT || source == Source.OWN) && loadedUrl?.contains(".googlevideo.com/") == true) warmHost()
        }
    }

    /**
     * The host (the room's, or this phone's own) gets the song playing here now, from a link of its
     * own, while the player still plays what it loaded. A request held open is enough: the host
     * fetches the whole song for whoever listens and keeps it. Reading nothing more, nothing is
     * downloaded twice. Once the player gives up on its link it continues from there.
     */
    private fun warmHost() {
        val target = current ?: return
        val item = target.item ?: return
        val proxy = target.proxyUrl ?: return
        if (warming?.first == item.itemId) return
        warming?.second?.cancel()
        Log.i(TAG, "YouTube refused the rest of ${item.songId}: the host gets it now, before what's loaded runs out")
        report(target, "app: YouTube refused the rest of ${item.songId} past what's loaded, the host gets it now")
        warming = item.itemId to scope.launch(Dispatchers.IO) {
            val connection = runCatching { java.net.URL(proxy).openConnection() as java.net.HttpURLConnection }.getOrNull() ?: return@launch
            try {
                connection.connectTimeout = 5_000
                connection.readTimeout = 30_000
                connection.inputStream.use { input ->
                    input.read()
                    // Held open: the host goes on fetching for a listener. Closed when this song goes.
                    delay(WARM_HOLD_MS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "the host couldn't get ${item.songId} ahead: ${e.message}")
            } finally {
                connection.disconnect()
            }
        }
    }

    private val listener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val target = current
            Log.w(
                TAG,
                "player error ${error.errorCodeName} on ${target?.item?.songId} ${source.label} " +
                    "at ${exo.currentPosition / 1000} s (${describe(loadedUrl)}): ${error.message}; cause: ${generateSequence(error.cause) { it.cause }.joinToString(" <- ")}",
            )
            target ?: return
            val item = target.item
            val from = source
            // The player broke, not the song's source (a timeout in the player, the audio
            // output): load it again from the same source, where the room is now.
            if (item != null && recoversInPlace(error.errorCode, inPlace[item.itemId] ?: 0)) {
                inPlace.keys.retainAll(setOf(item.itemId))
                inPlace[item.itemId] = (inPlace[item.itemId] ?: 0) + 1
                Log.i(TAG, "${item.songId} loads again ${from.label}: ${error.errorCodeName} isn't about where it comes from")
                report(target, "app: player error ${error.errorCodeName} on ${item.songId}, loading it again ${from.label}")
                loadedItemId = null
                apply(target)
                return
            }
            val next = when {
                // The file on the phone didn't play (gone, broken): as if it weren't there.
                item != null && from == Source.SAVED -> Source.DIRECT.also { savedFailedItemId = item.itemId }
                item == null || from == Source.HOST -> null
                // YouTube refused its link and the host has been getting the song since: there.
                warming?.first == item.itemId && target.proxyUrl != null -> Source.HOST.also { hostItemId = item.itemId }
                // The direct URL is probably tied to the host's IP: look songs up here for the rest
                // of the room, or stream through the host.
                from == Source.DIRECT && canLookUp(target, item.songId) -> Source.OWN.also { preferred = it }
                from == Source.DIRECT && item.songId.startsWith("ytm:") -> Source.HOST.also { preferred = it }
                // This phone's own link (or a host's file) didn't play: this song through the host.
                else -> Source.HOST.also {
                    ownLinks.remove(item.songId)
                    hostItemId = item.itemId
                }
            }
            if (item != null && next != null && (next != Source.HOST || target.proxyUrl != null)) {
                Log.i(TAG, "${item.songId} doesn't play ${from.label}, now ${next.label}")
                report(target, "app: ${from.label} failed for ${item.songId} (${error.errorCodeName}), now ${next.label}")
                loadedItemId = null
                apply(target)
            } else if (item != null && blocked?.first == item.itemId) {
                // The bot check lasts minutes: the room waits on the song (shown with a shield)
                // and asks again when lookups go again, rather than trying for nothing meanwhile.
                report(target, "app: can't play ${item.songId}: YouTube's bot check here, and the host can't get it either")
                giveUp(item)
            } else if (item != null && (retries[item.itemId] ?: 0) < RETRY_DELAYS_MS.size) {
                // YouTube sometimes refuses a song for a while, from every connection (403 after
                // its first MB): rather than staying quiet for the whole song, try again later.
                val attempt = retries[item.itemId] ?: 0
                retries.keys.retainAll(setOf(item.itemId))
                retries[item.itemId] = attempt + 1
                val wait = RETRY_DELAYS_MS[attempt]
                Log.i(TAG, "${item.songId} doesn't play from anywhere, trying again in ${wait / 1000} s")
                report(target, "app: can't play ${item.songId} through the host either (${error.errorCodeName}), trying again in ${wait / 1000} s")
                PlaybackHub.status("retrying")
                // The room keeps waiting while it tries again: alone, you'd miss the start otherwise.
                scope.launch {
                    delay(wait)
                    val now = current ?: return@launch
                    if (now.item?.itemId != item.itemId || !now.enabled) return@launch
                    // From the start again, with fresh links: this phone's, and the host's
                    // (its proxy forgets a link YouTube refused).
                    ownLinks.remove(item.songId)
                    if (hostItemId == item.itemId) hostItemId = null
                    loadedItemId = null
                    apply(now)
                }
            } else {
                report(target, "app: can't play ${target.item?.songId} through the host either (${error.errorCodeName}: ${error.message})")
                giveUp(item)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) PlaybackHub.status("playing")
        }

        override fun onIsLoadingChanged(isLoading: Boolean) {
            // All of this song is in: the next one comes now, while the radio is awake anyway.
            if (!isLoading && allLoaded()) fetchNext()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) return
            val target = current
            // Headphones unplugged, set to pause, and nobody else listens: pause the room, like YTM.
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY && target?.headphones == "pause" && target.alone) {
                pausingRoom = true
                PlaybackHub.command("""{"kind":"Pause"}""")
                // If the room doesn't pause (no connection, no permission), stop playing here instead.
                scope.launch {
                    delay(PAUSE_WAIT_MS)
                    if (pausingRoom && current?.playing == true) stopHere()
                    pausingRoom = false
                }
                return
            }
            // Another app took the audio, or headphones were unplugged: stop playing here,
            // but don't pause the room for everyone else.
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
            ) {
                stopHere()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            PlaybackHub.status(if (playbackState == Player.STATE_BUFFERING) "buffering" else "ready")
            if (playbackState == Player.STATE_READY) {
                endedSent = null
                reportReady()
            }
            if (playbackState == Player.STATE_ENDED) reportEnded()
            val now = SystemClock.elapsedRealtime()
            stallJob?.cancel()
            if (playbackState == Player.STATE_BUFFERING) {
                if (bufferingSince == null) bufferingSince = now
                stallJob = scope.launch {
                    delay(STALL_REPORT_MS)
                    reportStall()
                }
                return
            }
            val since = bufferingSince ?: return
            bufferingSince = null
            val waited = now - since
            if (playbackState != Player.STATE_READY || waited < LONG_BUFFERING_MS) return
            val target = current
            val line = "buffered ${waited / 100 / 10.0} s at ${exo.currentPosition / 1000} s in ${target?.item?.songId} " +
                "(${source.label}, buffered ahead ${exo.totalBufferedDuration / 1000} s)"
            Log.w(TAG, line)
            if (target != null) report(target, "app: $line")
        }
    }

    /** For the log: where a stream URL points, and when YouTube's link expires; never the whole URL. */
    private fun describe(url: String?): String {
        val uri = url?.let(Uri::parse) ?: return "no link"
        // A file on the phone: the song cache's, or a download in the media store.
        if (uri.scheme == "file") return "the song cache"
        if (uri.scheme == "content") return "a download"
        val expires = uri.getQueryParameter("expire")?.toLongOrNull()?.let { (it - System.currentTimeMillis() / 1000) / 60 }
        return uri.host + (expires?.let { ", expires in $it min" } ?: "")
    }

    /**
     * Also tells the room's host, so its log shows what listeners hear. Not for rooms on this
     * phone: those are in this log already.
     */
    private fun report(target: PlaybackTarget, message: String) {
        val room = target.room ?: return
        if (Uri.parse(room.hostUrl).host in listOf("127.0.0.1", "localhost")) return
        scope.launch(Dispatchers.IO) { HostReport.send(room.hostUrl, room.code, message) }
    }

    /** How long (ms) until the sleep timer goes off; 0 when it's time (the song it waits for the end of has gone). */
    private fun sleepLeft(setting: SleepSetting): Long {
        setting.endsAt?.let { return maxOf(0, it - System.currentTimeMillis()) }
        val target = current ?: return 0
        val item = target.item?.takeIf { it.itemId == setting.itemId } ?: return 0
        // A song without a length can't end by itself.
        if (item.durationMs <= 0) return Long.MAX_VALUE
        return maxOf(0, ((item.durationMs - expectedPosition(target)) / target.speed).toLong())
    }

    private fun setFade(fade: Float) {
        if (fade == sleepFade) return
        sleepFade = fade
        current?.takeIf { it.enabled }?.let { exo.volume = it.volume * fade }
    }

    /**
     * The sleep timer went off: a solo room pauses (silent until it has; if it doesn't, this
     * device stops), in a shared room this device stops playing. Then the timer is off.
     */
    private suspend fun goToSleep() {
        val target = current
        if (target?.solo == true) {
            Log.i(TAG, "sleep timer: pausing the room")
            setFade(0f)
            PlaybackHub.command("""{"kind":"Pause"}""")
            withTimeoutOrNull(PAUSE_WAIT_MS) { while (current?.let { it.playing || it.starting } == true) delay(100) }
            if (current?.playing == true) stopHere()
        } else if (target?.enabled == true) {
            Log.i(TAG, "sleep timer: stopping here")
            stopHere()
        }
        PlaybackHub.sleep.value = null
    }

    /**
     * The room plays on speakers or TVs (the host's, or ones this phone plays on itself) and not
     * here: the media session shows it with [speakerPlayer], so the notification and lock screen
     * have its song and controls, and the volume is the speakers'.
     */
    private fun showSpeakers(target: PlaybackTarget?, live: FollowedRoom?, near: NearbyPlaying?) {
        val shown = merge(target, live)
        val room = target?.room
        val own = live?.takeIf { it.link == room }
        val outputs = own?.state?.outputs?.filter { it.active }.orEmpty()
        val nearby = near?.takeIf { room != null && it.roomCode == room.code }?.speakers.orEmpty()
        val speakers = outputs.map { Speaker(it.id, it.volume, nearby = false) } + nearby.map { Speaker(it.id, it.volume, nearby = true) }
        // Until the player's own connection has the room, what the page saw.
        val onSpeakers = if (own != null) speakers.isNotEmpty() else target?.elsewhere == true || nearby.isNotEmpty()
        val show = shown != null && !shown.enabled && shown.item != null && room != null && stoppedBy == null && onSpeakers
        // Speakers this phone plays on itself need no permission.
        if (show) speakerPlayer.show(shown!!, speakers, outputs.isEmpty() || target!!.canSetOutputVolume)
        if (show == speakersShown) return
        speakersShown = show
        Log.i(TAG, if (show) "the room plays on speakers: media controls for them" else "media controls for playing here")
        session.player = if (show) speakerPlayer else roomPlayer
        PlaybackHub.speakerSession.value = if (show) session.platformToken else null
        setKeepForeground(show || current?.let { it.enabled && it.item != null } == true)
    }

    private val sessionListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = publishSession()
    }

    /** Tells the home screen widget what the media session shows. */
    private fun publishSession() {
        val player = session.player
        val target = current
        val playing = if (player.currentMediaItem != null) player.playWhenReady else target?.playing == true
        PlaybackHub.session.value = WidgetNow(target?.item, playing)
    }

    /**
     * The widget's play/pause: the media session's own (so with others listening along, pause
     * stops playing here, as on the lock screen); with nothing loaded here, the room's.
     */
    private val widgetPlayPause: () -> Unit = {
        val player = session.player
        val target = current
        when {
            player.currentMediaItem != null -> if (player.playWhenReady) player.pause() else player.play()
            target?.room != null && target.item != null -> PlaybackHub.command(if (target.playing) """{"kind":"Pause"}""" else """{"kind":"Play"}""")
        }
    }

    private inner class SpeakerControls : SpeakerPlayer.Controls {
        override fun command(json: String, onlyAlone: Boolean) {
            if (PlaybackHub.askCommand(json)) return
            if (onlyAlone && follower.room.value?.othersListen ?: (current?.solo != true)) {
                Log.d(TAG, "media session: $json, but others listen along and the app isn't on screen to ask")
                return
            }
            PlaybackHub.command(json)
        }

        override fun setVolumes(volumes: Map<String, Double>) {
            val near = (application as YtmpApp).host.nearby
            val ownSpeakers = near.playing.value?.speakers.orEmpty().map { it.id }.toSet()
            for ((id, volume) in volumes) {
                if (id in ownSpeakers) near.setVolume(id, volume)
                else PlaybackHub.command(ProtocolJson.encodeToString(Command.serializer(), Command.SetOutputVolume(id, volume)))
            }
        }
    }

    /** Stops playing on this device (not in the room). */
    private fun stopHere(by: StoppedBy? = null) {
        stoppedBy = by
        resumeWindow?.cancel()
        if (by != null) resumeWindow = scope.launch {
            delay(RESUME_WINDOW_MS)
            Log.d(TAG, "stopped here too long ago: play no longer plays here again")
            stoppedBy = null
            current?.let(::apply)
        }
        // Stop right away: the page (which switches "Play here" off) may be frozen for a while.
        stoppedHere = true
        current = current?.copy(enabled = false)
        measuring.value = false
        holdLocks(false)
        setKeepForeground(speakersShown)
        exo.playWhenReady = false
        follower.command("""{"kind":"SetListening","on":false}""")
        PlaybackHub.status("stopped")
    }

    /**
     * The earbuds' own pause (taken out, or tapped), apart from the lock screen's: with others
     * listening along it stops playing here, and their play (back in) plays here again.
     */
    private inner class Earbuds : MediaSession.Callback {
        override fun onMediaButtonEvent(session: MediaSession, controller: MediaSession.ControllerInfo, intent: Intent): Boolean {
            val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
            if (session.isMediaNotificationController(controller)) return false
            val target = current ?: return false
            when (key.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PAUSE -> if (!target.enabled || target.alone) return false
                // Back in after the lock screen's pause: that pause meant it, so nothing happens.
                KeyEvent.KEYCODE_MEDIA_PLAY -> if (stoppedBy != StoppedBy.LOCK_SCREEN || target.enabled) return false
                else -> return false
            }
            if (key.action == KeyEvent.ACTION_DOWN && key.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) {
                Log.i(TAG, "earbuds: pause -> others listen along, so stop playing here (until they play again)")
                stopHere(StoppedBy.EARBUDS)
            }
            return true
        }
    }

    /**
     * Play after a pause that stopped it here (earbuds back in, the lock screen): plays here again, right away (the page may be frozen, screen off), and
     * the page switches "Play here" back on when it runs (status "resumed").
     */
    private fun resumeHere() {
        val target = PlaybackHub.target.value ?: return
        val room = target.room ?: return
        Log.i(TAG, "media session: play -> playing here again")
        stoppedBy = null
        resumeWindow?.cancel()
        stoppedHere = false
        resumedHere = true
        follower.follow(room)
        follower.command("""{"kind":"SetListening","on":true,"startsTogether":true,"ownLookups":"first"}""")
        PlaybackHub.status("resumed")
        merge(target, follower.room.value)?.let(::apply)
    }

    private enum class StoppedBy { EARBUDS, LOCK_SCREEN }

    /** Where the audio comes from: the host's link, a link this phone looked up, or the host streaming it. */
    private enum class Source(val label: String) {
        SAVED("from this phone"),
        DIRECT("direct"),
        OWN("looked up on this phone"),
        HOST("through the host"),
    }

    /**
     * Turns media controls (lock screen, notification, headphones) into room commands. With
     * others listening along, pause (also earbuds taken out) stops playing here instead of
     * pausing the room for everyone. Next, previous and seeking only show with the permission
     * to skip or seek right away ([PlaybackTarget.canSkip], [PlaybackTarget.canSeek]).
     */
    private inner class RoomPlayer(player: Player) : ForwardingPlayer(player) {
        private val listeners = mutableListOf<Player.Listener>()
        private var shown: Player.Commands? = null

        override fun getAvailableCommands(): Player.Commands {
            val skip = current?.canSkip != false
            val seek = current?.canSeek != false
            return super.getAvailableCommands().buildUpon()
                .add(Player.COMMAND_PLAY_PAUSE)
                .let { allow(it, Player.COMMAND_SEEK_TO_NEXT, skip) }
                .let { allow(it, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, skip) }
                .let { allow(it, Player.COMMAND_SEEK_TO_PREVIOUS, skip) }
                .let { allow(it, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, skip) }
                .let { allow(it, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, seek) }
                .removeIf(Player.COMMAND_SEEK_BACK, !seek)
                .removeIf(Player.COMMAND_SEEK_FORWARD, !seek)
                .build()
        }

        private fun allow(builder: Player.Commands.Builder, @Player.Command command: Int, on: Boolean) =
            if (on) builder.add(command) else builder.remove(command)

        override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)

        override fun addListener(listener: Player.Listener) {
            listeners += listener
            super.addListener(listener)
        }

        override fun removeListener(listener: Player.Listener) {
            listeners -= listener
            super.removeListener(listener)
        }

        /** The permissions changed: the lock screen and notification show other buttons. */
        fun updateCommands() {
            val now = availableCommands
            if (now == shown) return
            shown = now
            listeners.toList().forEach { it.onAvailableCommandsChanged(now) }
        }

        override fun play() {
            if (stoppedBy != null && current?.enabled != true) return resumeHere()
            Log.d(TAG, "media session: play")
            PlaybackHub.command("""{"kind":"Play"}""")
        }

        override fun pause() {
            val target = current
            if (target != null && target.enabled && !target.alone) {
                Log.i(TAG, "media session: pause -> others listen along, so stop playing here")
                stopHere(StoppedBy.LOCK_SCREEN)
                return
            }
            // Not playing here: the page asks first if that pauses the others in a party room.
            if (target != null && !target.enabled && target.room != null) {
                Log.d(TAG, "media session: pause, not playing here")
                if (!PlaybackHub.askCommand("""{"kind":"Pause"}""")) Log.d(TAG, "the app isn't on screen to ask: not pausing the others")
                return
            }
            Log.d(TAG, "media session: pause")
            PlaybackHub.command("""{"kind":"Pause"}""")
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) = if (playWhenReady) play() else pause()

        override fun seekToNext() {
            if (current?.canSkip == false) return
            Log.d(TAG, "media session: next")
            orAsk("""{"kind":"Skip","play":${PlaybackHub.target.value?.nextPlays == true}}""")
        }

        override fun seekToNextMediaItem() = seekToNext()

        override fun seekToPrevious() {
            if (current?.canSkip != false) orAsk("""{"kind":"Previous"}""")
        }

        override fun seekToPreviousMediaItem() = seekToPrevious()

        override fun seekTo(positionMs: Long) {
            if (current?.canSeek != false) orAsk("""{"kind":"Seek","positionMs":$positionMs}""")
        }

        /** With the app on screen (the notification pulled down) the page asks first in a party; else it just happens. */
        private fun orAsk(json: String) {
            if (!PlaybackHub.askCommand(json)) PlaybackHub.command(json)
        }
    }

    companion object {
        private const val TAG = "YtmpSync"
        private val MUSIC = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        /** How often (ms) to look for a call while playing next to other apps. */
        private const val CALL_CHECK_MS = 500L
        private const val BUTTON_CHANNEL = "media_buttons"
        private const val BUTTON_NOTIFICATION = 7
        /**
         * How long (ms) [warmHost] keeps its request open: longer than the host needs for a song
         * (~10 s with the TV player, a long episode more), and the player usually fails within a
         * minute of the refusal anyway.
         */
        private const val WARM_HOLD_MS = 120_000L
        private const val PAUSED_TOLERANCE_MS = 250L
        private const val PAUSE_WAIT_MS = 3000L
        /** After a pause stopped it here, Play plays here again for this long (ms). */
        private const val RESUME_WINDOW_MS = 30 * 60_000L
        /** Without data this long (ms) in the middle of a song, and alone, the room waits for this phone. */
        private const val STALL_REPORT_MS = 600L

        /** Buffering this long (ms) is logged, and reported to the host. */
        private const val LONG_BUFFERING_MS = 3000L

        /** YouTube's bot check without a time to try again: after this long (like Room.BLOCK_RETRY_MS). */
        private const val BLOCK_RETRY_MS = 2 * 60_000L

        /** A song that didn't play from anywhere is tried again after these waits (ms). */
        private val RETRY_DELAYS_MS = listOf(10_000L, 30_000L)

        /** The room's answer to a seek from here lands about where it was asked to. */
        private const val ROOM_SEEK_MATCH_MS = 1000L

        /** Use a link this phone looked up only while it has at least this long (s) left. */
        private const val OWN_LINK_MARGIN_S = 600L

        /** The sleep timer fades the sound out over this long (ms) before it goes off. */
        private const val SLEEP_FADE_MS = 10_000L
        private const val VOLUME_REPORT_DELAY_MS = 300L

        /** This close to its end (ms), a song counts as played. */
        private const val END_MARGIN_MS = 5_000L
    }
}

/**
 * Whether the song that plays here goes on from what it loaded, rather than loading again: not
 * from the song cache once it was kept there as it played (that reload was heard as a gap and a
 * jump, in every song played for the first time), and not stopped when its link is about to
 * expire ([hasLink] false while it's looked up again). A new song, or one that didn't play
 * ([playerWorks] false), takes its source anew.
 */
internal fun keepsLoaded(sameSong: Boolean, playerWorks: Boolean, loadedFromPhone: Boolean, nowFromPhone: Boolean, hasLink: Boolean): Boolean =
    sameSong && playerWorks && (!hasLink || nowFromPhone && !loadedFromPhone)

/**
 * After a player error with [errorCode], whether the song loads again from the same source (at
 * most [IN_PLACE_TRIES] times, [triedInPlace] so far) rather than from the next one: for errors
 * that say nothing about the source. A timeout in the player itself (releasing it, its
 * foreground mode), a broken check in the player, the phone's decoder or audio output being
 * busy or reclaimed: the same file or link plays once the player is fine again. Errors of the
 * source itself (a missing or unreadable file, a refused link, a file that doesn't parse or
 * decode) and unknown ones go on to the next source, as before. Should a "player" error keep
 * coming back from one source after all, the fallback still comes, a few tries later.
 */
internal fun recoversInPlace(errorCode: Int, triedInPlace: Int): Boolean =
    triedInPlace < IN_PLACE_TRIES && errorCode in NOT_ABOUT_THE_SOURCE

internal const val IN_PLACE_TRIES = 2

private val NOT_ABOUT_THE_SOURCE = setOf(
    PlaybackException.ERROR_CODE_TIMEOUT,
    PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
)

/** Android's audio mode ([AudioManager.getMode]) during a call: ringing, a phone call or an internet call (WhatsApp, Meet…). */
internal fun isCallMode(mode: Int) = mode != AudioManager.MODE_NORMAL
