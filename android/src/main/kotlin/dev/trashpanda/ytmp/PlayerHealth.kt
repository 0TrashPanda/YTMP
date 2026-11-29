package dev.trashpanda.ytmp

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import java.io.IOException

/**
 * Writes down what you'd hear as a stutter, for the app's log files (*Settings → Send logs*):
 * docs/implementation/outputs/playback-health.md. Every line that could be heard starts with
 * `stutter:`, with what the player had buffered and which network the phone was on; the
 * context around it (network switches, loading bursts, the phone getting hot, another app's
 * sound) has its own lines. When a song ends, one line sums it up ([StutterTally]).
 */
@OptIn(UnstableApi::class)
class PlayerHealth(private val context: Context, private val exo: ExoPlayer) : AnalyticsListener {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private var tally: StutterTally? = null
    /** The network the phone uses now, as written in the log ("Wi-Fi", "mobile data", "none"). */
    @Volatile private var network = "unknown"
    private var outOfDataSince: Long? = null
    /** Loading a song or seeking: buffering until it's ready is expected, not a stutter. */
    private var settling = false
    private var loadingSince: Long? = null
    private var loadedBytes = 0L

    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(net: Network, caps: NetworkCapabilities) = changed(describe(caps))

        override fun onLost(net: Network) = changed("none")

        private fun changed(now: String) {
            if (now == network) return
            val was = network
            network = now
            // Called on a thread of the system's: the tally belongs to the main thread.
            main.post {
                if (was == "unknown") return@post
                tally?.networkChanged()
                if (exo.playWhenReady && exo.playbackState != Player.STATE_IDLE) {
                    Log.i(TAG, "network: $was -> $now while playing (buffered ahead ${ahead()})")
                }
            }
        }
    }

    private val thermal = PowerManager.OnThermalStatusChangedListener { status ->
        Log.i(TAG, "the phone is ${thermalName(status)}" + if (status >= PowerManager.THERMAL_STATUS_MODERATE) ": Android may slow it down" else "")
    }

    private val outputs = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = log("connected", added)

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = log("disconnected", removed)

        private fun log(what: String, devices: Array<out AudioDeviceInfo>) {
            val names = devices.filter { it.isSink && it.type in EXTERNAL }.map { "${it.productName} (${outputName(it.type)})" }.distinct()
            if (names.isNotEmpty() && tally != null) Log.i(TAG, "audio output $what: ${names.joinToString()}")
        }
    }

    fun start() {
        exo.addAnalyticsListener(this)
        runCatching { connectivity?.registerDefaultNetworkCallback(networks, main) }
        runCatching { power?.addThermalStatusListener(context.mainExecutor, thermal) }
        audio?.registerAudioDeviceCallback(outputs, main)
    }

    fun stop() {
        songEnded()
        exo.removeAnalyticsListener(this)
        runCatching { connectivity?.unregisterNetworkCallback(networks) }
        runCatching { power?.removeThermalStatusListener(thermal) }
        audio?.unregisterAudioDeviceCallback(outputs)
    }

    /** A new song loads here ([label]: its ID and where it comes from). Main thread. */
    fun songStarted(songId: String, label: String) {
        songEnded()
        tally = StutterTally(songId)
        loadedBytes = 0
        settling = true
        Log.d(TAG, "playing $songId $label on ${network}, out through ${outputNow()}")
    }

    /** The song is left (another one, or nothing): its summary line. */
    fun songEnded() {
        val done = tally ?: return
        tally = null
        val line = done.summary()
        if (done.heard) Log.w(TAG, line) else Log.i(TAG, line)
    }

    /** The player jumped within the song ([why]): a sync correction or the room's own jump. You hear that. */
    fun jumped(why: String) {
        tally?.jumped()
        settling = true
        Log.w(TAG, "stutter: jump ($why) at ${exo.currentPosition / 1000} s")
    }

    /** The song that plays is loaded again from elsewhere ([why]): a gap and a jump. */
    fun reloaded(why: String) {
        tally?.reloaded()
        settling = true
        Log.w(TAG, "stutter: the playing song loads again ($why) at ${exo.currentPosition / 1000} s")
    }

    /** The playback speed changed to [speed] to stay in step: heard as a slight change of tempo. */
    fun speedChanged(speed: Float) {
        tally?.speedChanged()
        Log.d(TAG, "speed $speed to stay in step")
    }

    override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
        tally?.underrun()
        // Fed recently but empty: no data (the network). Not fed for a long while: the phone was too busy.
        val why = if (elapsedSinceLastFeedMs > bufferSizeMs) "the player wasn't fed for $elapsedSinceLastFeedMs ms: the phone was busy" else "no data in time"
        Log.w(TAG, "stutter: the sound ran dry at ${exo.currentPosition / 1000} s ($why; output buffer $bufferSizeMs ms, buffered ahead ${ahead()}, $network)")
    }

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
        val now = SystemClock.elapsedRealtime()
        if (state == Player.STATE_READY) settling = false
        if (state == Player.STATE_BUFFERING && exo.playWhenReady && !settling && outOfDataSince == null) {
            outOfDataSince = now
            tally?.outOfData()
            Log.w(TAG, "stutter: out of data at ${exo.currentPosition / 1000} s (buffered ahead ${ahead()}, loading ${exo.isLoading}, $network)")
        } else if (state != Player.STATE_BUFFERING) {
            val since = outOfDataSince ?: return
            outOfDataSince = null
            tally?.waited(now - since)
            if (state == Player.STATE_READY) Log.i(TAG, "playing again after ${now - since} ms without data")
        }
    }

    override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) {
        if (isPlaying) settling = false
    }

    override fun onPositionDiscontinuity(eventTime: AnalyticsListener.EventTime, oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        // A seek (the room's, the sync's, yours) may buffer a moment: expected.
        if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) settling = true
    }

    override fun onIsLoadingChanged(eventTime: AnalyticsListener.EventTime, isLoading: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (isLoading) {
            if (loadingSince == null) loadingSince = now
            tally?.burst()
        } else {
            val since = loadingSince ?: return
            loadingSince = null
            Log.d(TAG, "loaded for ${(now - since) / 1000} s, now ${ahead()} ahead" + if (exo.bufferedPosition >= exo.duration && exo.duration > 0) " (the whole song)" else "")
        }
    }

    override fun onLoadError(eventTime: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData, error: IOException, wasCanceled: Boolean) {
        val first = tally?.loadErrors == 0
        tally?.loadError()
        val line = "loading broke off at ${exo.currentPosition / 1000} s (buffered ahead ${ahead()}, $network): ${causes(error)}"
        // Not the network: the whole story the first time, to find out what it was.
        if (first && !Loading.isConnectionTrouble(error)) Log.w(TAG, line, error) else Log.i(TAG, line)
    }

    override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData) {
        loadedBytes += info.bytesLoaded
        tally?.loaded(info.bytesLoaded)
    }

    override fun onPlayWhenReadyChanged(eventTime: AnalyticsListener.EventTime, playWhenReady: Boolean, reason: Int) {
        val why = when (reason) {
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "another app took the sound"
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "headphones or Bluetooth went away"
            Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "remote"
            Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "held back too long"
            else -> return
        }
        Log.i(TAG, "${if (playWhenReady) "plays" else "stops"} here: $why")
    }

    override fun onPlaybackSuppressionReasonChanged(eventTime: AnalyticsListener.EventTime, reason: Int) {
        val why = when (reason) {
            Player.PLAYBACK_SUPPRESSION_REASON_NONE -> return Log.i(TAG, "sound goes on")
            Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "another app has the sound for a moment"
            Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_OUTPUT -> "the output can't play this"
            else -> "reason $reason"
        }
        tally?.held()
        Log.w(TAG, "stutter: held back ($why) at ${exo.currentPosition / 1000} s")
    }

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        Log.w(TAG, "stutter: the audio output failed: ${causes(audioSinkError)}")
    }

    private fun ahead(): String {
        val ms = exo.totalBufferedDuration
        return if (ms == C.TIME_UNSET) "?" else "${ms / 1000} s"
    }

    private fun outputNow(): String {
        val devices = audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
        // The external one (headphones, Bluetooth, USB) wins, like Android routes music.
        val device = devices.firstOrNull { it.type in EXTERNAL } ?: return "the speaker"
        return "${device.productName} (${outputName(device.type)})"
    }

    companion object {
        private const val TAG = "PlayerHealth"

        private val EXTERNAL = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_HEARING_AID,
        )

        private fun outputName(type: Int) = when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired"
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
            AudioDeviceInfo.TYPE_HEARING_AID -> "hearing aid"
            else -> "type $type"
        }

        /** "Wi-Fi", "mobile data (LTE, poor)" and the like, from the network's capabilities. */
        fun describe(caps: NetworkCapabilities): String {
            val kind = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "another network"
            }
            val vpn = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) " over VPN" else ""
            val checked = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "" else " (no internet yet)"
            return kind + vpn + checked
        }

        private fun thermalName(status: Int) = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "cool again"
            PowerManager.THERMAL_STATUS_LIGHT -> "warm"
            PowerManager.THERMAL_STATUS_MODERATE -> "hot"
            PowerManager.THERMAL_STATUS_SEVERE -> "very hot"
            else -> "too hot ($status)"
        }

        private fun causes(error: Throwable) = generateSequence(error) { it.cause }.take(4).joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }
    }
}

/**
 * What one song went through here, for its summary line. [heard]: something in it could be
 * heard as a stutter (the sound ran dry, no data, a jump, a reload, held back).
 */
class StutterTally(private val songId: String, private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private val started = clock()
    private var underruns = 0
    private var outOfData = 0
    private var waitedMs = 0L
    private var jumps = 0
    private var reloads = 0
    private var held = 0
    private var speedChanges = 0
    var loadErrors = 0
        private set
    private var networkChanges = 0
    private var bursts = 0
    private var bytes = 0L

    val heard get() = underruns + outOfData + jumps + reloads + held > 0

    fun underrun() { underruns++ }
    fun outOfData() { outOfData++ }
    fun waited(ms: Long) { waitedMs += ms }
    fun jumped() { jumps++ }
    fun reloaded() { reloads++ }
    fun held() { held++ }
    fun speedChanged() { speedChanges++ }
    fun loadError() { loadErrors++ }
    fun networkChanged() { networkChanges++ }
    fun burst() { bursts++ }
    fun loaded(count: Long) { bytes += count }

    fun summary(): String {
        val heardParts = listOfNotNull(
            "sound ran dry $underruns×".takeIf { underruns > 0 },
            "out of data $outOfData× (${waitedMs / 100 / 10.0} s)".takeIf { outOfData > 0 },
            "jumped $jumps×".takeIf { jumps > 0 },
            "loaded again $reloads×".takeIf { reloads > 0 },
            "held back $held×".takeIf { held > 0 },
        )
        val context = listOfNotNull(
            "loaded in $bursts burst${if (bursts == 1) "" else "s"}" + (if (bytes > 0) " (${bytes / 1024} KB)" else ""),
            "$loadErrors load error${if (loadErrors == 1) "" else "s"}".takeIf { loadErrors > 0 },
            "$networkChanges network change${if (networkChanges == 1) "" else "s"}".takeIf { networkChanges > 0 },
            "$speedChanges speed change${if (speedChanges == 1) "" else "s"}".takeIf { speedChanges > 0 },
        )
        val minutes = (clock() - started) / 1000 / 60.0
        val what = if (heardParts.isEmpty()) "no stutters" else "stutter: " + heardParts.joinToString(", ")
        return "song $songId after ${"%.1f".format(java.util.Locale.ROOT, minutes)} min: $what; ${context.joinToString(", ")}"
    }
}
