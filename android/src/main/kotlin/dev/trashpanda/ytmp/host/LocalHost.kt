package dev.trashpanda.ytmp.host

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.edit
import android.os.Build
import android.os.Environment
import android.net.ConnectivityManager
import dev.trashpanda.ytmp.BuildConfig
import dev.trashpanda.ytmp.Log
import dev.trashpanda.ytmp.OnDeviceYtm
import dev.trashpanda.ytmp.core.CatalogSource
import dev.trashpanda.ytmp.core.FinishedPlay
import dev.trashpanda.ytmp.core.RoomHooks
import dev.trashpanda.ytmp.core.RoomManager
import dev.trashpanda.ytmp.core.RoomRadio
import dev.trashpanda.ytmp.protocol.RadioFetchReport
import dev.trashpanda.ytmp.protocol.RadioHints
import dev.trashpanda.ytmp.protocol.RadioHintsRequest
import dev.trashpanda.ytmp.protocol.RadioWay
import dev.trashpanda.ytmp.protocol.Song
import dev.trashpanda.ytmp.protocol.GenreExchange
import dev.trashpanda.ytmp.core.StreamResolver
import dev.trashpanda.ytmp.core.personalized
import dev.trashpanda.ytmp.protocol.HostKind
import dev.trashpanda.ytmp.protocol.ShareAddress
import dev.trashpanda.ytmp.protocol.SongCachePlace
import dev.trashpanda.ytmp.protocol.TakeoutRule
import dev.trashpanda.ytmp.protocol.SearchItem
import dev.trashpanda.ytmp.protocol.SearchType
import dev.trashpanda.ytmp.protocol.SongCacheSettings
import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.RoomVisibility
import dev.trashpanda.ytmp.protocol.ScreenUnlinkRequest
import dev.trashpanda.ytmp.protocol.YoutubeHistory
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.Inet4Address

/**
 * The host that runs inside the app: rooms, the room WebSocket and the web app, on
 * [PORT]. The app's own WebView uses it at [LOCAL_URL]; friends on the same Wi-Fi reach it at
 * [lanUrl]. Only the phone itself can create rooms or join its solo rooms.
 */
class LocalHost(private val context: Context) {
    val ytm by lazy { OnDeviceYtm(context) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Chromecasts on the network; they fetch the audio from this phone. */
    val casts = CastOutputs(scope) { localAddress -> "http://${localAddress.hostAddress}:$PORT" }
    val castFinder = CastFinder(context, casts)

    /**
     * The party screen of a room on a server, on a TV here that the server can't reach. When it
     * ends, the room hears so (best effort: else the screen just stays offline there).
     */
    val castScreens = CastScreens(scope, casts) { screen ->
        val (url, request) = screen.unlink() ?: return@CastScreens
        withContext(Dispatchers.IO) {
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(ProtocolJson.encodeToString(ScreenUnlinkRequest.serializer(), request).toByteArray()) }
                connection.responseCode
            } finally {
                connection.disconnect()
            }
        }
    }

    /** Sonos speakers on the network; they fetch the audio from this phone too. */
    val sonos = SonosOutputs(scope) { localAddress -> "http://${localAddress.hostAddress}:$PORT" }
    val sonosFinder = SonosFinder(context, sonos)
    /** MPDs on the network (e.g. a Raspberry Pi with a speaker); they fetch the audio from this phone too. */
    val mpd = MpdOutputs(scope) { localAddress -> "http://${localAddress.hostAddress}:$PORT" }
    val mpdFinder = MpdFinder(context, mpd)
    /** Amplifier zones the house describes in a file on its network (fed by one of those MPDs). */
    /** Local music (the Local tab): what a Raspberry Pi shares, and the music on this phone. */
    val local = LocalMusic()
    private val phoneLibrary = PhoneLibrary(context, { lanUrl() ?: "http://127.0.0.1:$PORT" }, canRead = ::mediaScanOn)
    /** Music folders the owner picked (Settings → Local music), for music the media store doesn't know. */
    val musicFolders get() = phoneLibrary.folders
    private val localSettings = context.getSharedPreferences("ytmp.local", Context.MODE_PRIVATE)

    /** The music on this phone shows in the Local tab (Settings → Local music), and Android lets us read it. */
    val phoneMusicOn: Boolean get() = localSettings.getBoolean(PHONE_MUSIC, false) && (mediaScanOn() || !musicFolders.isEmpty())

    /** Android's own music scan (the media store) is used, and Android lets us read it. */
    fun mediaScanOn() = localSettings.getBoolean(MEDIA_SCAN, true) && canReadMusic()

    /** The setting itself, whatever the permission. */
    fun mediaScanSetting() = localSettings.getBoolean(MEDIA_SCAN, true)

    fun setMediaScan(on: Boolean) {
        localSettings.edit { putBoolean(MEDIA_SCAN, on) }
        phoneLibrary.reload()
        if (phoneMusicOn) local.add(phoneLibrary) else local.remove(PhoneLibrary.ID)
    }

    fun canReadMusic() = context.checkSelfPermission(MUSIC_PERMISSION) == PackageManager.PERMISSION_GRANTED

    fun setPhoneMusic(on: Boolean) {
        localSettings.edit { putBoolean(PHONE_MUSIC, on) }
        if (phoneMusicOn) local.add(phoneLibrary) else local.remove(PhoneLibrary.ID)
    }
    val zones = ZoneOutputs(scope, { localAddress -> "http://${localAddress.hostAddress}:$PORT" }, mpd, local)
    val zoneFinder = ZoneFinder(context, zones)
    /** TVs with only the YouTube app; they play the songs from YouTube themselves. */
    val tvs = YoutubeTvOutputs(scope)
    val tvFinder = TvFinder(context, tvs, scope)
    /** On another Wi-Fi network, the devices found on the old one go from the list. */
    private val wifi = WifiWatch(context) { offline ->
        // Off Wi-Fi a while: the speakers a room plays on stay a bit longer, the phone may be back on the same network.
        Log.i(TAG, if (offline) "Off Wi-Fi a while: looking for speakers and TVs again" else "On another network: looking for speakers and TVs again")
        castFinder.forgetAll(lost = offline)
        sonosFinder.forgetAll(lost = offline)
        mpdFinder.forgetAll(lost = offline)
        zoneFinder.forgetAll(lost = offline)
        tvFinder.forgetAll()
    }
    /** Speakers here that play a room on another host (a server), which can't reach them. */
    /** Every kind of speaker and TV on the network. */
    val outputs = OutputDrivers(scope, listOf(casts, sonos, mpd, zones, tvs))
    val nearby = NearbySpeakers(scope, outputs.all)
    val authLink = AuthLink(context, PORT)
    /** The phone owner's YouTube Music account. */
    val youtube = PhoneYoutubeAccount(context) { ytm }

    /** Songs' audio straight from YouTube, through the phone: for players, speakers and downloads. */
    private val audio = OnDeviceAudioProxy { songId, fresh -> ytm.stream(songId, fresh) }
    private val streams = object : StreamResolver {
        override suspend fun resolveStream(songId: String) = ytm.resolveStream(songId)
        override suspend fun resolve(songId: String) = ytm.resolve(songId)
    }
    private val cacheSettings = context.getSharedPreferences("ytmp.cache", Context.MODE_PRIVATE)
    /** What may use mobile data or the battery (Settings → Playback → Song cache). */
    val dataRules = DataRules(context)

    /** Download in the song menu: for friends' browsers (the host's /api/download) and this phone's Music folder; a cached song from its file. */
    val downloads: PhoneDownloads = PhoneDownloads(
        context,
        SongFiles(object : AudioFiles {
            override suspend fun download(songId: String, to: File, started: (type: String, size: Long?) -> Unit) = cache.files(audio).download(songId, to, started)
        }, context.cacheDir, genreOf = { cache.genre(it) }),
        scope,
        phoneLibrary,
        gate = dataRules::awaitDownload,
    )

    /**
     * Songs played here, kept so they start at once and play without internet (Settings →
     * Playback: its size, and the phone's own storage or the SD card).
     */
    val cache: SongCache = SongCache(
        cacheDir(cacheSettings.getString(CACHE_PLACE, PLACE_PHONE)!!), cacheSettings.getLong(CACHE_SIZE, DEFAULT_CACHE_BYTES),
        lookup = streams, audio = audio, scope = scope,
        downloads = CombinedDownloads(downloads, PhoneMatchedSongs({ matcher }, phoneLibrary)),
        genreLookup = GenreLookup.online(),
    )

    /** The song graph on the owner's server learns from the radios this phone fetches. */
    private fun reportRadio(seed: String, songs: List<Song>, withAccount: Boolean, way: RadioWay) {
        val token = authLink.ownerAccount?.let(sync::tokenFor) ?: return
        scope.launch { authLink.auth.reportRadio(token, RadioFetchReport(seed, songs, withAccount, way)) }
    }

    /** The song graph for the songs the phone can play offline, from the owner's server, for radios without it. */
    private val graphCopy = GraphCopyStore(
        File(context.filesDir, "graph-copy.json"),
        scope,
        songs = { (if (phoneMusicOn) local.songs(PhoneLibrary.ID) else emptyList()) + cache.songs() + matcher.all().map { it.second } },
        fetch = { known -> authLink.ownerAccount?.let(sync::tokenFor)?.let { authLink.auth.graphFull(it, known) } },
        loadEnabled = { localSettings.getBoolean(GRAPH_COPY, true) },
        saveEnabled = { localSettings.edit().putBoolean(GRAPH_COPY, it).apply() },
    )

    private val crawlLog = RadioCrawl.FileLog(File(context.filesDir, "radio-crawl-log.json"))
    private val crawlFile = File(context.filesDir, "radio-crawl.json")

    /**
     * Songs the crawl gets from elsewhere, fetched at most every few hours (each is a few
     * requests): the owner's likes on YouTube Music, and what they played lately (their server).
     */
    private class Kept(val at: Long, val key: Int, val ids: List<String>)
    @Volatile private var likedKept: Kept? = null
    @Volatile private var playedKept: Kept? = null

    private suspend fun liked(count: Int): List<String> {
        likedKept?.takeIf { it.key == count && System.currentTimeMillis() - it.at < CRAWL_LISTS_MS }?.let { return it.ids }
        if (youtube.account() == null) return emptyList()
        val ids = runCatching { youtube.recentLikes(count).filter { it.podcast == null }.map { it.id } }.getOrNull() ?: return likedKept?.ids.orEmpty()
        likedKept = Kept(System.currentTimeMillis(), count, ids)
        return ids
    }

    private suspend fun played(days: Int): List<String> {
        playedKept?.takeIf { it.key == days && System.currentTimeMillis() - it.at < CRAWL_LISTS_MS }?.let { return it.ids }
        val token = authLink.ownerAccount?.let(sync::tokenFor) ?: return emptyList()
        val ids = authLink.auth.playedSongs(token, days) ?: return playedKept?.ids.orEmpty()
        playedKept = Kept(System.currentTimeMillis(), days, ids)
        return ids
    }

    /**
     * Learning YouTube Music's radios of the music on the phone and its saved songs, and (as set)
     * of its owner's likes and of what they played lately, for the song graph on their server.
     */
    private val crawl = RadioCrawl(
        scope,
        songs = { s ->
            matcher.all().map { it.second.id } + cache.songIds().filter { it.startsWith("ytm:") } +
                (if (s.likes) liked(s.likesCount) else emptyList()) + (if (s.historyDays > 0) played(s.historyDays) else emptyList())
        },
        lastFetched = { seeds -> crawlLog.get(seeds) },
        fetch = { seed -> ytm.radio(seed) },
        learned = { seed, songs ->
            val token = authLink.ownerAccount?.let(sync::tokenFor) ?: throw SourceException("Not linked to a YTMP account")
            // Only learned once the server kept it (an older server doesn't: the crawl waits and says so).
            if (!authLink.auth.reportRadio(token, RadioFetchReport(seed, songs, withAccount = false, RadioWay.CRAWL))) {
                throw SourceException("Your YTMP server didn't keep it: it may need an update")
            }
            crawlLog.put(seed, System.currentTimeMillis())
        },
        load = { RadioCrawl.loadSettings(runCatching { crawlFile.readText() }.getOrNull()) },
        save = {
            crawlFile.writeText(RadioCrawl.saveSettings(it))
            CrawlJob.schedule(context, it.enabled && it.overnight)
        },
        hold = {
            when {
                authLink.ownerAccount?.let(sync::tokenFor) == null -> "Link this phone to a YTMP account first: what it learns is kept there"
                else -> dataRules.localHold()?.let { "Waiting for $it" }
            }
        },
        overnight = true,
        likes = true,
    )

    /** The app woke up to learn radios in the background ([CrawlJob]): the crawl looks at once. */
    fun crawlAwake() {
        crawl.nudge()
        converter.nudge()
    }

    /** The crawl or the playlist imports have work right now: a background run goes on while so. */
    fun crawlBusy(): Boolean = crawl.busy || converter.busy

    /** Which of the phone's music is a YouTube Music song (Settings → Playback → Song cache). */
    private val matcher: LocalMatcher = LocalMatcher(
        cache, { phoneLibrary.tracks() },
        { query -> ytm.search(query, SearchType.SONGS).sections.flatMap { it.items }.filterIsInstance<SearchItem.SongResult>().filter { !it.video }.map { it.song } },
        tagged = { track -> phoneLibrary.tagArea(track.key)?.let(LocalMatcher::idInBytes) },
        lookup = { id -> try { ytm.song(id) } catch (e: CancellationException) { throw e } catch (e: Exception) { null } },
        hold = dataRules::localHold,
        scope = scope,
    )

    /** Songs from the owner's YouTube Music: recent likes, from its history, and from a Google Takeout export (Settings → Playback → Song cache). */
    private val prefill = CachePrefill(
        cache,
        likes = { count -> youtube.recentLikes(count) },
        history = { youtube.history() },
        signedIn = { youtube.account() != null },
        hold = { if (dataRules.fetchWifiOnly && !dataRules.onWifi()) "Wi-Fi" else null },
        scope = scope,
        takeout = TakeoutHistory(File(context.filesDir, "takeout-history.json")),
        songInfo = { id -> ytm.song(id) },
    )

    /** Playlists kept offline, the most played ones, and the ones that are all on the phone (Settings → Song cache and downloads; Local). */
    private val keptPlaylists = KeptPlaylists(
        cache,
        File(context.filesDir, "offline-playlists.json"),
        library = {
            if (youtube.account() == null) null
            else youtube.library().sections.firstOrNull { it.title == "Playlists" }?.items.orEmpty().filterIsInstance<SearchItem.PlaylistResult>()
        },
        // Through the owner's sign-in (their private playlists too), else as anyone.
        part = { id, more ->
            if (youtube.account() != null) runCatching { youtube.playlist(id, more) }.getOrElse { e -> if (e is CancellationException) throw e; cached.playlist(id, more) }
            else cached.playlist(id, more)
        },
        hold = { if (dataRules.fetchWifiOnly && !dataRules.onWifi()) "Wi-Fi" else null },
        scope = scope,
    )

    private fun applyFromYoutube() = prefill.set(
        cacheSettings.getInt(CACHE_LIKED, 0), cacheSettings.getBoolean(CACHE_HISTORY, false),
        cacheSettings.getBoolean(CACHE_TAKEOUT, false), takeoutRules(),
    )

    /** The Takeout rules kept; from before there could be several: the one rule. */
    private fun takeoutRules(): List<TakeoutRule> =
        cacheSettings.getString(CACHE_TAKEOUT_RULES, null)?.let { runCatching { ProtocolJson.decodeFromString<List<TakeoutRule>>(it) }.getOrNull() }
            ?: listOf(TakeoutRule(cacheSettings.getInt(CACHE_TAKEOUT_DAYS, CachePrefill.DEFAULT_TAKEOUT_DAYS), cacheSettings.getInt(CACHE_TAKEOUT_MIN_PLAYS, CachePrefill.DEFAULT_TAKEOUT_MIN_PLAYS)))

    /** Which songs the cache keeps: from their Nth play in so many days (by default every one). */
    private fun applyKeepRule() = cache.setKeepRule(
        cacheSettings.getInt(CACHE_KEEP_PLAYS, SongCache.DEFAULT_KEEP_PLAYS), cacheSettings.getInt(CACHE_KEEP_DAYS, SongCache.DEFAULT_KEEP_DAYS),
    )

    /** The setting is on and Android lets us read the music. */
    private fun localSongsOn() = cacheSettings.getBoolean(CACHE_LOCAL, false) && phoneMusicOn

    private fun applyLocalSongs() {
        matcher.parallel = cacheSettings.getInt(CACHE_PARALLEL, 1)
        if (localSongsOn()) matcher.start() else matcher.stop()
    }
    private val cacheLibrary = cache.library { lanUrl() ?: LOCAL_URL }

    /** Importing playlists into the owner's YouTube Music (docs/features/music/importing-playlists.md), while the app runs. */
    private val converter by lazy { PlaylistConverter(File(context.filesDir, "imports"), cached, personalOf = { youtube }, scope = scope) }

    /** YTM lookups, remembered for a while. Lambdas, so Python still starts on first use. */
    private val cached = CachedSource(
        search = { query, type -> ytm.search(query, type) },
        radio = { seed -> ytm.radio(seed).also { reportRadio(seed, it, withAccount = false, RadioWay.ROOM) } },
        catalog = object : CatalogSource {
            override suspend fun artist(id: String) = ytm.artist(id)
            override suspend fun album(id: String) = ytm.album(id)
            override suspend fun playlist(id: String, more: String?) = ytm.playlist(id, more)
            override suspend fun podcast(id: String) = ytm.podcast(id)
            override suspend fun song(id: String) = ytm.song(id)
            override suspend fun home() = ytm.home()
            override suspend fun genres() = ytm.genres()
            override suspend fun genre(id: String) = ytm.genre(id)
        },
        suggest = { ytm.suggestions(it) },
    )
    private val plays = PlayReporter(authLink.auth, scope)
    val rooms: RoomManager = RoomManager(
        streams = local.streams(cache.streams),
        scope = scope, outputs = outputs.devices, store = PhoneRoomStore(context),
        radio = RoomRadio(
            cached,
            // Every room here is the phone owner's, so radio goes through their YouTube Music (as they set it, or as the room's choice says).
            owner = { _, seed, withAccount ->
                val you = if (withAccount == true) youtube.takeIf { it.account() != null } else youtube.personalized()
                you?.radio(seed)?.also { reportRadio(seed, it, withAccount = true, RadioWay.ROOM) }
            },
            // The song graph of the owner's server: their listening, and everyone's there.
            hints = { owner, seed, candidates, options ->
                val token = (owner ?: authLink.ownerAccount)?.let(sync::tokenFor)
                // The server can't be reached: the phone's own copy of the graph for its songs.
                val hints = token?.let { authLink.auth.radioHints(it, RadioHintsRequest(seed, candidates, options)) } ?: RadioHints(graphCopy.similar(seed))
                hints.copy(similar = hints.similar.filter { local.playable(it.id) })
            },
            // A file on the phone that is a YouTube Music song (its tags, its name, or found by the matcher).
            ytmIdOf = { id -> local.ytmIdOf(id) ?: local.track(id)?.let { cache.localMatch(it.key)?.song?.id } },
            library = local::radio,
            onDevice = { song -> LocalMusic.isLocal(song.id) || cache.has(song.id) || matcher.find(song.id) != null },
        ),
        hooks = RoomHooks(
            onPlayFinished = { play ->
                plays.report(play)
                addToYoutubeHistory(play)
                cache.finished(play)
                crawl.played(play)
            },
            onSongStarted = cache::started,
            genreOf = cache::genreSoon,
            onRoomSaved = { sync.saved(it) },
            onRoomClosed = { sync.closed(it) },
            onRoomDisowned = { account, syncId -> sync.closed(account, syncId) },
        ),
        // Where you are in podcast episodes, on your server: resume them in any room or device.
        bookmarks = AccountBookmarks(authLink.auth, scope),
    )

    /** Where the song cache can be: the app's own storage, or its folder on an SD card (no permission needed). */
    private fun cachePlaces(): List<SongCachePlace> = buildList {
        add(SongCachePlace(PLACE_PHONE, "This phone", File(context.filesDir, "song-cache").let { it.mkdirs(); it.usableSpace }))
        sdCard()?.let { add(SongCachePlace(PLACE_SD, "SD card", it.usableSpace)) }
    }

    private fun sdCard(): File? = context.getExternalFilesDirs(null).drop(1).firstOrNull { it != null && Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED }

    /** The folder for [place]; the phone's own when the SD card isn't there (the cache starts empty then). */
    private fun cacheDir(place: String): File {
        val sd = if (place == PLACE_SD) sdCard() else null
        if (place == PLACE_SD && sd == null) cacheSettings.edit { putString(CACHE_PLACE, PLACE_PHONE) }
        return if (sd != null) File(sd, "song-cache") else File(context.filesDir, "song-cache")
    }

    private val cacheControls = object : CacheSettings {
        override fun places() = cachePlaces()

        override fun place() = cacheSettings.getString(CACHE_PLACE, PLACE_PHONE)

        override fun localSongs() = cacheSettings.getBoolean(CACHE_LOCAL, false)

        override fun checking() = if (matcher.enabled) matcher.pending else 0

        override fun localParallel() = cacheSettings.getInt(CACHE_PARALLEL, 1)

        override fun downloadQueue() = downloads.queue()

        override fun cancelDownload(songId: String) = downloads.cancel(songId)

        override fun retryDownload(songId: String) = downloads.retry(songId)

        override fun downloadNow(songId: String) = downloads.now(songId)

        override fun fetchWifiOnly() = dataRules.fetchWifiOnly

        override fun downloadsWifiOnly() = dataRules.downloadsWifiOnly

        override fun localWifiOnly() = dataRules.localWifiOnly

        override fun localCharging() = dataRules.localCharging

        override fun localWaiting() = matcher.waiting

        override fun fromYoutube() = prefill

        override fun playlists() = keptPlaylists

        override suspend fun unmatched() = matcher.unmatched()

        override suspend fun recheck() = matcher.recheck()

        override suspend fun forget() = matcher.forget()

        override suspend fun link(key: String, link: String) = matcher.link(key, link)

        override fun checkingOf() = if (matcher.enabled) matcher.total else 0

        override suspend fun change(settings: SongCacheSettings) {
            val place = settings.place?.takeIf { wanted -> cachePlaces().any { it.id == wanted } } ?: place()!!
            cacheSettings.edit {
                putLong(CACHE_SIZE, settings.maxBytes.coerceAtLeast(0))
                putString(CACHE_PLACE, place)
                settings.localSongs?.let { putBoolean(CACHE_LOCAL, it) }
                settings.localParallel?.let { putInt(CACHE_PARALLEL, it.coerceIn(1, LocalMatcher.MAX_PARALLEL)) }
                settings.keepLiked?.let { putInt(CACHE_LIKED, it.coerceIn(0, CachePrefill.MAX_LIKED)) }
                settings.fromHistory?.let { putBoolean(CACHE_HISTORY, it) }
                settings.fromTakeout?.let { putBoolean(CACHE_TAKEOUT, it) }
                settings.takeoutDays?.let { putInt(CACHE_TAKEOUT_DAYS, it.coerceIn(0, CachePrefill.MAX_TAKEOUT_DAYS)) }
                settings.takeoutMinPlays?.let { putInt(CACHE_TAKEOUT_MIN_PLAYS, it.coerceIn(1, CachePrefill.MAX_TAKEOUT_MIN_PLAYS)) }
                // One rule from an older web app replaces them all.
                val rules = settings.takeoutRules ?: if (settings.takeoutDays != null || settings.takeoutMinPlays != null) {
                    listOf(TakeoutRule(settings.takeoutDays ?: CachePrefill.DEFAULT_TAKEOUT_DAYS, settings.takeoutMinPlays ?: CachePrefill.DEFAULT_TAKEOUT_MIN_PLAYS))
                } else null
                rules?.let { putString(CACHE_TAKEOUT_RULES, ProtocolJson.encodeToString(CachePrefill.cleanRules(it))) }
                settings.mostPlayedPlaylists?.let { putInt(CACHE_MOST_PLAYED, it.coerceIn(0, KeptPlaylists.MAX_MOST_PLAYED)) }
                settings.keepPlays?.let { putInt(CACHE_KEEP_PLAYS, it.coerceIn(1, SongCache.MAX_KEEP_PLAYS)) }
                settings.keepDays?.let { putInt(CACHE_KEEP_DAYS, it.coerceIn(1, SongCache.MAX_KEEP_DAYS)) }
            }
            applyKeepRule()
            settings.fetchWifiOnly?.let { dataRules.fetchWifiOnly = it }
            settings.downloadsWifiOnly?.let { dataRules.downloadsWifiOnly = it }
            settings.localWifiOnly?.let { dataRules.localWifiOnly = it }
            settings.localCharging?.let { dataRules.localCharging = it }
            matcher.parallel = localParallel()
            applyLocalSongs()
            cache.setMaxBytes(settings.maxBytes)
            cache.moveTo(cacheDir(place))
            showCacheLibrary()
            settings.mostPlayedPlaylists?.let { keptPlaylists.set(cacheSettings.getInt(CACHE_MOST_PLAYED, 0)) }
            if (listOf(settings.keepLiked, settings.fromHistory, settings.fromTakeout, settings.takeoutDays, settings.takeoutMinPlays, settings.takeoutRules).any { it != null }) applyFromYoutube()
        }
    }

    /** "Cached on this phone" in the Local tab (it shows once there's a song in it). */
    private fun showCacheLibrary() = local.add(cacheLibrary)

    /** Your rooms here and on your server (docs/features/rooms/room-sync.md). */
    private val sync: RoomSync by lazy { RoomSync(context, authLink, { rooms }, ::lanUrl, scope) }
    /** Songs from your phone: the owner's computer copies this phone's songs (PhoneCopyLink). */
    val phoneCopy: PhoneCopyLink by lazy { PhoneCopyLink(context, authLink, sync, ::lanUrl, scope) }

    /** Proves to the owner's server that this phone is theirs, so their rooms here join without the question. */
    private val ownDevice: OwnDevice by lazy {
        val prefs = context.getSharedPreferences("own-device", Context.MODE_PRIVATE)
        OwnDevice(
            store = object : OwnDevice.Store {
                override fun get(key: String): String? = prefs.getString(key, null)

                override fun put(values: Map<String, String?>) {
                    prefs.edit().apply { values.forEach { (k, v) -> if (v == null) remove(k) else putString(k, v) } }.apply()
                }
            },
            owner = { authLink.ownerAccount },
            serverOf = { account -> authLink.auth.servers().firstOrNull { account.endsWith("@${it.issuer}") }?.url },
            ownOrigins = { localOrigins(PORT) },
            name = { sync.hostName },
            scope = scope,
        )
    }

    /**
     * Songs played on this phone go into the owner's YouTube Music history, so its suggestions
     * learn from them (see [YoutubeHistory]). Like YouTube, a play counts after 30 seconds.
     */
    private fun addToYoutubeHistory(play: FinishedPlay) {
        if (play.heardMs < HISTORY_MIN_MS && play.skipped) return
        scope.launch {
            val wanted = when (youtube.historySetting()) {
                YoutubeHistory.OFF -> false
                YoutubeHistory.SOLO -> play.visibility == RoomVisibility.PRIVATE
                YoutubeHistory.ALL -> true
            }
            // Only YouTube Music songs go into YouTube Music's history (not local music).
            if (!wanted || youtube.account() == null || !play.item.song.id.startsWith("ytm:")) return@launch
            try {
                youtube.addToHistory(play.item.song.id)
                Log.d(TAG, "Added ${play.item.song.id} to the YouTube Music history")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Couldn't add ${play.item.song.id} to the YouTube Music history: ${e.message}")
            }
        }
    }

    fun start() {
        val webApp = installWebApp()
        rooms.startCleanup()
        sync.start()
        crawl.start()
        converter.start()
        crawl.current.let { CrawlJob.schedule(context, it.enabled && it.overnight) }
        graphCopy.start()
        outputs.attach(rooms)
        if (phoneMusicOn) local.add(phoneLibrary)
        cache.inUse = { rooms.songsInUse() }
        // Genres: the owner's server's list first, shared with their other devices.
        cache.genreShare = GenreShare { found, wanted ->
            authLink.ownerAccount?.let(sync::tokenFor)?.let { authLink.auth.exchangeGenres(it, GenreExchange(found, wanted))?.genres }
        }
        applyKeepRule()
        cache.fetchGate = dataRules::awaitFetch
        downloads.onSaved = cache::downloaded
        cache.kept = keptPlaylists::keptSongs
        cache.playlists = { keptPlaylists.complete() }
        youtube.onPlaylistChanged = keptPlaylists::changed
        youtube.onPlaylistRead = keptPlaylists::seen
        keptPlaylists.set(cacheSettings.getInt(CACHE_MOST_PLAYED, 0))
        keptPlaylists.start()
        downloads.restore()
        showCacheLibrary()
        applyLocalSongs()
        applyFromYoutube()
        // So downloads play from the Music folder from the first song on.
        scope.launch { runCatching { downloads.all() } }
        // Ready before they're needed: YouTube Music (Python) and the music on this phone.
        scope.launch { runCatching { ytm.warmUp() }.onFailure { Log.w(TAG, "Warming up YouTube Music failed: ${it.message}") } }
        if (phoneMusicOn) scope.launch { runCatching { local.pageBody(PhoneLibrary.ID) } }
        wifi.start()
        embeddedServer(CIO, port = PORT, host = "0.0.0.0") {
            ytmpModule(
                rooms,
                HostSources(
                    search = cached,
                    suggestions = cached,
                    similar = local.radio(cached),
                    catalog = local.catalog(cached),
                    lyrics = LyricsLookup({ song -> if (song.id.startsWith("ytm:")) ytm.lyrics(song.id) else null }),
                    audio = local.audio(cache.audio(audio)),
                    downloads = downloads.files,
                    cache = cache,
                    local = local,
                    radioCrawl = crawl,
                    graphCopy = graphCopy,
                    zones = zones,
                    personal = youtube,
                    converter = converter,
                    // Find similar and Related: the song graph of the asker's server, with their login.
                    songGraph = { call, seed ->
                        call.bearerToken()?.let { authLink.auth.similar(it, seed) }.orEmpty().filter { local.playable(it.id) }
                    },
                ),
                HostOptions(
                    kind = HostKind.PHONE,
                    shareUrl = ::lanUrl,
                    shareAddresses = ::lanAddresses,
                    localOnlyRoomManagement = true,
                    supportsPrivateRooms = true,
                    auth = authLink.auth,
                    onAccountToken = sync::remember,
                    onLocalAccount = { authLink.usedBy(it.id) },
                    deviceOwner = { authLink.ownerAccount },
                    ownDevice = ownDevice,
                    cacheSettings = cacheControls,
                    copyKeys = phoneCopy,
                ),
                webApp = webApp,
                extraApi = {
                    authLink.routes(this)
                    sync.routes(this)
                    sync.cloneRoute(this)
                },
            )
        }.start(wait = false)
        Log.i(TAG, "Hosting on port $PORT")
    }

    /** The address friends on the same network use, e.g. `http://192.168.1.23:8765`, or null when offline. */
    fun lanUrl(): String? {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val address = connectivity.getLinkProperties(connectivity.activeNetwork)?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?: return null
        return "http://${address.hostAddress}:$PORT"
    }

    /**
     * Every address friends may reach this phone at: its Wi-Fi, its own hotspot, a VPN, … (not
     * mobile data: nobody reaches a phone there). The one of the active network ([lanUrl]) first.
     */
    fun lanAddresses(): List<ShareAddress> {
        val active = lanUrl()
        val all = runCatching { java.net.NetworkInterface.getNetworkInterfaces().toList() }.getOrDefault(emptyList())
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .filterNot { name -> MOBILE_DATA.any { name.name.startsWith(it) } }
            .flatMap { nif ->
                nif.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    .map { ShareAddress("http://${it.hostAddress}:$PORT", label(nif.name)) }
            }
            .distinctBy { it.url }
        return all.sortedByDescending { it.url == active }
    }

    private fun label(interfaceName: String): String = when {
        HOTSPOT.any { interfaceName.startsWith(it) } -> "Hotspot"
        interfaceName.startsWith("wlan") -> "Wi-Fi"
        interfaceName.startsWith("tun") || interfaceName.startsWith("ppp") || interfaceName.startsWith("wg") -> "VPN"
        interfaceName.startsWith("eth") -> "Cable"
        interfaceName.startsWith("rndis") || interfaceName.startsWith("usb") -> "USB"
        else -> interfaceName
    }

    /** Copies the bundled web app out of the APK (once per app version), so it can be served as files. */
    private fun installWebApp(): File {
        val dir = File(context.filesDir, "web")
        @Suppress("DEPRECATION") // The replacement needs API 33; this works everywhere.
        val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        val marker = File(dir, ".version")
        if (marker.takeIf { it.exists() }?.readText() == version.toString()) return dir

        dir.deleteRecursively()
        copyAssets("web", dir)
        marker.writeText(version.toString())
        return dir
    }

    private fun copyAssets(path: String, target: File) {
        val children = context.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            context.assets.open(path).use { input -> target.outputStream().use { input.copyTo(it) } }
        } else {
            target.mkdirs()
            for (child in children) copyAssets("$path/$child", File(target, child))
        }
    }

    /** "Stop hosting": public rooms end, solo rooms pause (they stay until closed). */
    fun stopHosting() {
        for (room in rooms.all()) {
            if (room.visibility == RoomVisibility.PUBLIC) rooms.close(room.code) else scope.launch { room.pause() }
        }
    }

    companion object {
        const val PORT = BuildConfig.HOST_PORT
        /** The crawl's likes and recent history are fetched again after this long. */
        private const val CRAWL_LISTS_MS = 12 * 3_600_000L
        private const val PHONE_MUSIC = "phoneMusic"
        /** Keep a copy of the song graph on the phone (Settings → Radio). */
        private const val GRAPH_COPY = "graphCopy"
        private const val MEDIA_SCAN = "mediaScan"
        private const val CACHE_SIZE = "size"
        private const val CACHE_PLACE = "place"
        private const val CACHE_LOCAL = "localSongs"
        private const val CACHE_PARALLEL = "localParallel"
        private const val CACHE_LIKED = "keepLiked"
        private const val CACHE_HISTORY = "fromHistory"
        private const val CACHE_TAKEOUT = "fromTakeout"
        private const val CACHE_TAKEOUT_DAYS = "takeoutDays"
        private const val CACHE_TAKEOUT_MIN_PLAYS = "takeoutMinPlays"
        private const val CACHE_TAKEOUT_RULES = "takeoutRules"
        private const val CACHE_MOST_PLAYED = "mostPlayedPlaylists"
        private const val CACHE_KEEP_PLAYS = "keepPlays"
        private const val CACHE_KEEP_DAYS = "keepDays"
        private const val PLACE_PHONE = "phone"
        private const val PLACE_SD = "sd"
        /** About 250 songs. */
        private const val DEFAULT_CACHE_BYTES = 1L shl 30
        /** Reading the music on the phone: its own permission since Android 13. */
        val MUSIC_PERMISSION = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        /** Mobile data: friends can't reach the phone there. */
        private val MOBILE_DATA = listOf("rmnet", "ccmni", "v4-rmnet", "pdp", "seth")
        /** The phone's own hotspot (differs per maker). */
        private val HOTSPOT = listOf("swlan", "ap", "softap", "wlan1")
        const val LOCAL_URL = "http://127.0.0.1:$PORT"
        private const val TAG = "YtmpHost"

        /** A skipped song counts as played after this long, like on YouTube. */
        private const val HISTORY_MIN_MS = 30_000L
    }
}
