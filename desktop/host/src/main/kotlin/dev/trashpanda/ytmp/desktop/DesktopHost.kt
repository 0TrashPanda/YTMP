package dev.trashpanda.ytmp.desktop

import dev.trashpanda.ytmp.core.RadioSource
import dev.trashpanda.ytmp.core.RoomHooks
import dev.trashpanda.ytmp.core.RoomManager
import dev.trashpanda.ytmp.core.RoomRadio
import dev.trashpanda.ytmp.core.NotOnDevice
import dev.trashpanda.ytmp.core.ResolvedStream
import dev.trashpanda.ytmp.core.StreamResolver
import dev.trashpanda.ytmp.protocol.RadioHints
import io.ktor.server.response.respondRedirect
import dev.trashpanda.ytmp.host.ApiException
import dev.trashpanda.ytmp.host.CachePrefill
import dev.trashpanda.ytmp.host.CacheSettings
import dev.trashpanda.ytmp.host.KeptPlaylists
import dev.trashpanda.ytmp.host.TakeoutHistory
import dev.trashpanda.ytmp.host.CachedSource
import dev.trashpanda.ytmp.host.CastOutputs
import dev.trashpanda.ytmp.host.CastScreens
import dev.trashpanda.ytmp.host.ShownScreen
import dev.trashpanda.ytmp.host.FollowerSource
import dev.trashpanda.ytmp.host.MpdOutputs
import dev.trashpanda.ytmp.host.NearbyPlaying
import dev.trashpanda.ytmp.host.NearbySpeakers
import dev.trashpanda.ytmp.host.OutputDrivers
import dev.trashpanda.ytmp.host.RoomLink
import dev.trashpanda.ytmp.host.SonosOutputs
import dev.trashpanda.ytmp.host.YoutubeTvOutputs
import dev.trashpanda.ytmp.host.ZoneOutputs
import dev.trashpanda.ytmp.host.discover
import dev.trashpanda.ytmp.host.HostOptions
import dev.trashpanda.ytmp.host.HostSources
import dev.trashpanda.ytmp.host.LocalMusic
import dev.trashpanda.ytmp.host.LyricsLookup
import dev.trashpanda.ytmp.host.RemoteSourceModule
import dev.trashpanda.ytmp.host.SongCache
import dev.trashpanda.ytmp.host.GenreLookup
import dev.trashpanda.ytmp.host.GenreShare
import dev.trashpanda.ytmp.host.GraphCopyStore
import dev.trashpanda.ytmp.host.ytmpModule
import dev.trashpanda.ytmp.protocol.ErrorCode
import dev.trashpanda.ytmp.protocol.HostKind
import dev.trashpanda.ytmp.protocol.OutputKind
import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.GenreExchange
import dev.trashpanda.ytmp.protocol.ScreenUnlinkRequest
import dev.trashpanda.ytmp.protocol.Song
import dev.trashpanda.ytmp.protocol.SongCachePlace
import dev.trashpanda.ytmp.protocol.SongCacheSettings
import dev.trashpanda.ytmp.protocol.TakeoutRule
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.request.httpMethod
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration

/**
 * The desktop app's own host (docs/implementation/apps/desktop-app.md#this-computers-host-): the
 * shared host code for this computer, like the phone's host, without accounts. Its rooms are
 * the solo rooms the window plays in when your server can't be reached (*Offline*); the rest are
 * on your server. Only on 127.0.0.1, and only with the key the app made for this start (the app
 * passes the window's requests, `ytmphost://`, on to it with that key), or for the app's own
 * window on this host's page (a cookie it gets with a ticket from the app, [windowSecret]).
 */
class DesktopHost(private val config: Config) {
    data class Config(
        val port: Int,
        val key: String,
        val dir: File,
        /** Where the window reaches this host, for links in what it answers (covers). */
        val windowBase: String,
        val moduleUrl: String,
        /** The web app bundled with the desktop app (its own page, offline); null: none here. */
        val webApp: File? = null,
        val moduleKey: String,
        val device: String,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = HttpClient(ClientCIO) {
        install(ContentNegotiation) { json(ProtocolJson) }
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 60_000
        }
        expectSuccess = false
    }
    /** YouTube Music: the app's own module on this computer. */
    private val ytm = RemoteSourceModule(http, config.moduleUrl.trimEnd('/'), config.moduleKey)
    private val cached = CachedSource(ytm, RadioSource { seed -> ytm.radio(seed) }, ytm, ytm)
    val settings = DesktopSettings(File(config.dir, "desktop.json"))
    val library = ComputerLibrary(config.device, File(config.dir, "music-index.json"), config.windowBase.trimEnd('/'), scope)
    val local = LocalMusic()
    val cache = SongCache(File(config.dir, "song-cache"), settings.cacheBytes, lookup = ytm, audio = ytm, scope = scope, genreLookup = GenreLookup.online())
    /** The song cache's songs in the Local tab, like "Cached on this phone" (it shows once there's a song in it). */
    private val cacheLibrary = cache.library(id = "${library.id}-cache", name = "Cached on this computer") { config.windowBase.trimEnd('/') }
    /** Your YouTube Music sign-in (from your server account), for likes, history and playlists offline. */
    val youtube = DesktopYoutube(File(config.dir, "youtube.json"), ytm)

    /** Your YTMP account on your server: the song graph's copy and the shared genres. */
    val account = DesktopAccount(File(config.dir, "account.json"), http)

    /** A copy of your song graph, like the phone's (Settings → Radio; on unless turned off). */
    private val graphCopy = GraphCopyStore(
        File(config.dir, "graph-copy.json"),
        scope,
        songs = { (if (settings.current.music) local.songs(library.id) else emptyList()) + cache.songs() },
        fetch = { known -> account.graph(known) },
        loadEnabled = { settings.current.graphCopy },
        saveEnabled = { on -> settings.update { it.copy(graphCopy = on) } },
    )

    /** Songs from your YouTube Music: recent likes, from its history, and from a Google Takeout export (Settings → Song cache). */
    private val prefill = CachePrefill(
        cache,
        likes = { count -> youtube.recentLikes(count) },
        history = { youtube.history() },
        signedIn = { youtube.signedIn },
        scope = scope,
        takeout = TakeoutHistory(File(config.dir, "takeout-history.json")),
        songInfo = { id -> ytm.song(id) },
    )

    /** Playlists kept offline, and the most played ones (Settings → Song cache; Keep offline on a playlist). */
    private val keptPlaylists = KeptPlaylists(
        cache,
        File(config.dir, "offline-playlists.json"),
        library = { youtube.playlists() },
        // Through your sign-in (your private playlists too), else as anyone.
        part = { id, more ->
            if (youtube.signedIn) runCatching { youtube.playlist(id, more) }.getOrElse { e -> if (e is kotlinx.coroutines.CancellationException) throw e; cached.playlist(id, more) }
            else cached.playlist(id, more)
        },
        scope = scope,
    )

    private fun applyCacheRules() {
        val s = settings.current
        cache.setKeepRule(s.keepPlays, s.keepDays)
        prefill.set(s.keepLiked, s.fromHistory, s.fromTakeout, s.takeoutRules ?: listOf(CachePrefill.DEFAULT_TAKEOUT_RULE))
    }

    /** Songs the window plays now or next: the cache doesn't remove them. */
    @Volatile private var playing: Set<String> = emptySet()
    /**
     * Solo rooms for when your server can't be reached. Their radios: YouTube Music's (through
     * the module, when there's internet), else the songs here, with the copy of your song graph.
     */
    private val rooms: RoomManager = RoomManager(
        roomStreams(),
        scope,
        radio = RoomRadio(
            cached,
            hints = { _, seed, _, _ -> RadioHints(graphCopy.similar(seed).filter { local.playable(it.id) }) },
            library = local::radio,
            onDevice = { song -> LocalMusic.isLocal(song.id) || cache.has(song.id) },
        ),
        hooks = RoomHooks(
            onSongStarted = cache::started,
            onPlayFinished = { play ->
                cache.finished(play)
                away.played(play)
            },
            genreOf = cache::genreSoon,
        ),
    )

    /** Rooms of your server that carry on here while it can't be reached. */
    private val away: DesktopAway by lazy { DesktopAway(rooms, http, account, scope) }

    /**
     * The rooms' songs: this computer's music, the song cache, else YouTube through the module.
     * A song that's none of these when it can't be looked up (offline) is skipped as "not on this
     * computer", without pausing the room after a few (NotOnDevice).
     */
    private fun roomStreams(): StreamResolver {
        val inner = local.streams(cache.streams)
        return object : StreamResolver {
            override suspend fun resolveStream(songId: String): String = resolve(songId).url

            override suspend fun resolve(songId: String): ResolvedStream = try {
                inner.resolve(songId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (LocalMusic.isLocal(songId) || cache.has(songId)) throw e
                throw NotOnDevice("not saved on this computer, and YouTube can't be reached")
            }
        }
    }

    /** The window on this host's own page: its cookie's value (new each start), and the one-time tickets the app gets it with. */
    private val windowSecret = randomHex(24)
    /**
     * Opens the songs' audio and nothing else ([AudioAddress]). Made from the app's key, so it's
     * the same when this host starts again while the window is open.
     */
    private val audioKey = MessageDigest.getInstance("SHA-256").digest("audio:${config.key}".toByteArray()).joinToString("") { "%02x".format(it) }
    private val tickets = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** Songs' audio: this computer's music, the song cache, else YouTube through the module. */
    private val audio = local.audio(cache.audio(ytm))

    // Speakers and TVs on this computer's network, which your server can't reach: the room you're
    // in plays there from this computer (NearbySpeakers, like the phone's). They fetch the audio
    // from this computer on the network (lanServer).
    private val audioBase = { localAddress: InetAddress -> "http://${localAddress.hostAddress}:${lanServer()}" }
    private val casts = CastOutputs(scope, audioBaseUrl = audioBase)
    private val sonos = SonosOutputs(scope, audioBase)
    private val mpd = MpdOutputs(scope, audioBase)
    private val zones = ZoneOutputs(scope, audioBase, mpd, local)
    private val tvs = YoutubeTvOutputs(scope)
    val outputs = OutputDrivers(scope, listOf(casts, sonos, mpd, zones, tvs))
    val nearby = NearbySpeakers(scope, outputs.all)
    /**
     * A room's party screen on a TV here (DashCast opens the server's `/tv` page, which plays the
     * music itself), like the phone's. When it ends, the room hears so (best effort).
     */
    private val castScreens = CastScreens(scope, casts) { screen ->
        val (url, request) = screen.unlink() ?: return@CastScreens
        val body = ProtocolJson.encodeToString(ScreenUnlinkRequest.serializer(), request)
        withContext(Dispatchers.IO) {
            uploads.send(
                HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.discarding(),
            )
        }
    }
    /** Your phones on this network, and copying their songs here. */
    val phones = PhoneCopy(cache, scope, File(config.dir, "phone-keys.json"), File(config.dir, "phone-copy-songs.txt"))
    /** Public rooms phones on this network host (*Nearby rooms*). */
    val nearbyRooms = NearbyRooms()
    /** Problems with the speakers (another app took one), numbered, for the window to show once. */
    private val notices = ArrayDeque<NearbyNotice>()
    private var noticeCount = 0
    @Volatile private var lanPort = 0

    private val cacheControls = object : CacheSettings {
        override fun places() = listOf(SongCachePlace(PLACE, "This computer", cache.dir.let { it.mkdirs(); it.usableSpace }))

        override fun place() = PLACE

        override fun fromYoutube() = prefill

        override fun playlists() = keptPlaylists

        override suspend fun change(settings: SongCacheSettings) {
            // One rule from an older web app replaces them all.
            val rules = settings.takeoutRules ?: if (settings.takeoutDays != null || settings.takeoutMinPlays != null) {
                listOf(TakeoutRule(settings.takeoutDays ?: CachePrefill.DEFAULT_TAKEOUT_DAYS, settings.takeoutMinPlays ?: CachePrefill.DEFAULT_TAKEOUT_MIN_PLAYS))
            } else null
            this@DesktopHost.settings.update { s ->
                s.copy(
                    cacheBytes = settings.maxBytes.coerceAtLeast(0),
                    keepPlays = settings.keepPlays?.coerceIn(1, SongCache.MAX_KEEP_PLAYS) ?: s.keepPlays,
                    keepDays = settings.keepDays?.coerceIn(1, SongCache.MAX_KEEP_DAYS) ?: s.keepDays,
                    keepLiked = settings.keepLiked?.coerceIn(0, CachePrefill.MAX_LIKED) ?: s.keepLiked,
                    fromHistory = settings.fromHistory ?: s.fromHistory,
                    fromTakeout = settings.fromTakeout ?: s.fromTakeout,
                    takeoutRules = rules?.let(CachePrefill::cleanRules) ?: s.takeoutRules,
                    mostPlayedPlaylists = settings.mostPlayedPlaylists?.coerceIn(0, KeptPlaylists.MAX_MOST_PLAYED) ?: s.mostPlayedPlaylists,
                )
            }
            cache.setMaxBytes(settings.maxBytes.coerceAtLeast(0))
            applyCacheRules()
            settings.mostPlayedPlaylists?.let { keptPlaylists.set(this@DesktopHost.settings.current.mostPlayedPlaylists) }
        }
    }

    fun applyMusic() {
        val s = settings.current
        library.setFolders(s.folders.map(::File))
        if (s.music && s.folders.isNotEmpty()) local.add(library) else local.remove(library.id)
    }

    fun start() {
        cache.inUse = { playing }
        cache.kept = keptPlaylists::keptSongs
        cache.playlists = { keptPlaylists.known() }
        applyCacheRules()
        keptPlaylists.set(settings.current.mostPlayedPlaylists)
        keptPlaylists.start()
        applyMusic()
        local.add(cacheLibrary)
        // Genres: your server's list first, shared with your other devices (like the phone).
        cache.genreShare = GenreShare { found, wanted -> account.genres(GenreExchange(found, wanted)) }
        graphCopy.start()
        scope.launch {
            nearby.notices.collect { text ->
                synchronized(notices) {
                    notices.addLast(NearbyNotice(++noticeCount, text))
                    while (notices.size > KEPT_NOTICES) notices.removeFirst()
                }
            }
        }
        // Always looking, so Play on lists them at once; a moment after the start, which matters more.
        scope.launch {
            delay(DISCOVERY_DELAY_MS)
            runCatching {
                casts.discover()
                sonos.discover()
                mpd.discover()
                zones.discover()
                tvs.discover()
                phones.discover()
                nearbyRooms.discover()
            }.onFailure { log.warn("Looking for speakers failed: {}", it.toString()) }
        }
        embeddedServer(CIO, port = config.port, host = "127.0.0.1") { module() }.start(wait = true)
    }

    fun Application.module() {
        // Only the app (with this start's key); the health check is for the app to see it's up.
        // The window on this host's page has its cookie instead (SameSite=Strict: other sites' pages don't send it).
        intercept(ApplicationCallPipeline.Plugins) {
            val path = call.request.path()
            if (path == "/api/health") return@intercept
            if (path == WINDOW_ENTER) {
                enterWindow(call)
                finish()
                return@intercept
            }
            // The window's audio player on Linux loads songs from here itself ([AudioAddress]).
            if (path.startsWith(AUDIO_PATH) && call.request.httpMethod == HttpMethod.Get &&
                MessageDigest.isEqual(call.request.queryParameters["key"].orEmpty().toByteArray(), audioKey.toByteArray())
            ) {
                // For the equalizer: Web Audio only hears audio that allows it.
                call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                return@intercept
            }
            val given = call.request.header(HttpHeaders.Authorization).orEmpty().toByteArray()
            val cookie = call.request.cookies[WINDOW_COOKIE].orEmpty().toByteArray()
            if (!MessageDigest.isEqual(given, "Bearer ${config.key}".toByteArray()) && !MessageDigest.isEqual(cookie, windowSecret.toByteArray())) {
                call.respond(HttpStatusCode.Unauthorized)
                finish()
            }
        }
        ytmpModule(
            rooms,
            HostSources(
                search = cached,
                suggestions = cached,
                similar = local.radio(cached),
                catalog = local.catalog(cached),
                recognizer = null,
                lyrics = LyricsLookup({ song -> if (song.id.startsWith("ytm:")) ytm.lyrics(song.id) else null }),
                audio = local.audio(cache.audio(ytm)),
                cache = cache,
                local = local,
                graphCopy = graphCopy,
            ),
            HostOptions(
                kind = HostKind.COMPUTER,
                // Reachable only from this computer, with the key: every request is the owner's.
                isLocal = { true },
                localOnlyRoomManagement = true,
                supportsPrivateRooms = true,
                cacheSettings = cacheControls,
            ),
            webApp = config.webApp,
            extraApi = { desktopRoutes() },
        )
    }

    /** A ticket for the window to open this host's own page (the app asks, with the key; a minute, once). */
    private fun newTicket(): String {
        val now = System.currentTimeMillis()
        tickets.entries.removeIf { it.value < now }
        return randomHex(16).also { tickets[it] = now + TICKET_MS }
    }

    /** `/api/window/enter?ticket=…&to=/…`: with a good ticket the window gets its cookie and goes to the page. */
    private suspend fun enterWindow(call: io.ktor.server.application.ApplicationCall) {
        val ticket = call.request.queryParameters["ticket"].orEmpty()
        val until = tickets.remove(ticket)
        if (until == null || until < System.currentTimeMillis()) {
            call.respond(HttpStatusCode.Unauthorized)
            return
        }
        call.response.cookies.append(
            io.ktor.http.Cookie(WINDOW_COOKIE, windowSecret, path = "/", httpOnly = true, extensions = mapOf("SameSite" to "Strict")),
        )
        val to = call.request.queryParameters["to"]?.takeIf { it.startsWith("/") && !it.startsWith("//") } ?: "/"
        call.respondRedirect(to)
    }

    /**
     * This computer on its network, for the speakers only: the audio of the songs in the room
     * they play, nothing else. Started when a speaker first needs it (Windows asks once whether
     * YTMP may use the network then); the port stays the same, so that answer keeps working.
     */
    @Synchronized
    private fun lanServer(): Int {
        if (lanPort != 0) return lanPort
        val saved = settings.current.lanPort
        val port = saved.takeIf { it in 1024..65535 && runCatching { ServerSocket(it).close() }.isSuccess } ?: ServerSocket(0).use { it.localPort }
        embeddedServer(CIO, port = port, host = "0.0.0.0") {
            routing {
                get("/api/audio/{songId}") {
                    val songId = call.parameters["songId"]!!
                    if (!nearby.plays(songId)) return@get call.respond(HttpStatusCode.NotFound)
                    audio.respond(call, songId, call.request.header(HttpHeaders.Range))
                }
            }
        }.start(wait = false)
        if (port != saved) settings.update { it.copy(lanPort = port) }
        log.info("Speakers get the audio from port {}", port)
        lanPort = port
        return port
    }

    private fun nearbyState(after: Int): NearbyState {
        val devices = outputs.devices.value.map { NearbyDevice(it.id, it.name, it.kind) }
        return NearbyState(devices, nearby.playing.value, synchronized(notices) { notices.filter { it.id > after } }, noticeCount, castScreens.shown.value)
    }

    private fun Route.desktopRoutes() {
        get("/health") { call.respondText("ok") }
        route("/desktop") {
            // The window's way onto this host's own page (the app asks with the key: desktop/src-tauri).
            // Where the window's audio player gets songs on Linux (WebKitGTK's can't load `ytmphost://`).
            get("/audio-address") { call.respond(AudioAddress("http://127.0.0.1:${config.port}$AUDIO_PATH", audioKey)) }
            post("/window-ticket") { call.respond(WindowTicket(newTicket())) }
            // A room of your server carries on here while it can't be reached, and goes back (DesktopAway).
            post("/away") { call.respond(away.takeIn(call.receive<DesktopAway.TakeIn>())) }
            get("/away/{code}") { call.respond(away.state(call.parameters["code"]!!)) }
            post("/away/{code}/return") { call.respond(away.giveBack(call.parameters["code"]!!)) }
            // What the window keeps of your settings on your server's pages, for this computer's own page (offline).
            get("/storage") {
                val file = File(config.dir, WINDOW_STORAGE)
                call.respondText(if (file.isFile) file.readText() else "{}", ContentType.Application.Json)
            }
            put("/storage") {
                val text = call.receiveText()
                if (text.length > MAX_WINDOW_STORAGE) throw ApiException(HttpStatusCode.PayloadTooLarge, ErrorCode.INVALID, "Too much to keep")
                // Only an object of strings.
                runCatching { kotlinx.serialization.json.Json.decodeFromString<Map<String, String>>(text) }
                    .getOrElse { throw ApiException(HttpStatusCode.BadRequest, ErrorCode.INVALID, "Not settings") }
                withContext(Dispatchers.IO) {
                    val file = File(config.dir, WINDOW_STORAGE)
                    val temp = File(config.dir, "$WINDOW_STORAGE.part")
                    temp.writeText(text)
                    if (!temp.renameTo(file)) {
                        file.delete()
                        temp.renameTo(file)
                    }
                }
                call.respond(HttpStatusCode.NoContent)
            }
            // Play on: the speakers here and what plays on them (`?after=` the last notice seen).
            // Songs from your phone: the phones here, and copying one's song cache into this computer's.
            // `?account=` yours: the phones showing themselves with your account's mark (or with a key here).
            get("/phones") { call.respond(phones.state(call.request.queryParameters["account"])) }
            post("/phones/copy") {
                val copy = call.receive<PhoneCopyRequest>()
                if (cache.maxBytes <= 0) throw ApiException(HttpStatusCode.BadRequest, ErrorCode.INVALID, "Turn the song cache on first")
                call.respond(phones.start(copy.phone, copy.token, copy.which))
            }
            // Which of a phone's songs to copy: any of only in its cache, in the cache and local, only local.
            post("/phones/which") {
                phones.choose(call.receive<PhoneCopyWhich>().which)
                call.respond(phones.state(null))
            }
            post("/phones/stop") {
                phones.stop()
                call.respond(phones.state(null))
            }
            // Nearby rooms: public rooms phones on this network host.
            get("/rooms") { call.respond(nearbyRooms.rooms) }
            get("/nearby") { call.respond(nearbyState(call.request.queryParameters["after"]?.toIntOrNull() ?: Int.MAX_VALUE)) }
            post("/nearby/play") {
                val play = call.receive<NearbyPlay>()
                val device = outputs.devices.value.firstOrNull { it.id == play.deviceId }
                    ?: throw ApiException(HttpStatusCode.NotFound, ErrorCode.NOT_FOUND, "That speaker isn't on this network now")
                val link = RoomLink(play.hostUrl, play.code, play.guestToken)
                // A TV does one thing at a time: the music instead of the party screen.
                castScreens.stop(device.id)
                nearby.turnOn(play.code, device.id, device.name) { FollowerSource(link) }
                call.respond(nearbyState(Int.MAX_VALUE))
            }
            post("/nearby/stop") {
                nearby.turnOff(call.receive<NearbyStop>().deviceId)
                call.respond(nearbyState(Int.MAX_VALUE))
            }
            // The party screen of a room on a TV here: `url` is the window's own `/tv#cast=CODE.TOKEN`.
            post("/nearby/screen") {
                val show = call.receive<NearbyScreen>()
                if (!ShownScreen.CAST_PAGE.matches(show.url)) throw ApiException(HttpStatusCode.BadRequest, ErrorCode.INVALID, "Not a party screen page")
                if (casts.address(show.deviceId) == null) throw ApiException(HttpStatusCode.NotFound, ErrorCode.NOT_FOUND, "That TV isn't on this network now")
                // The party screen plays the music itself.
                nearby.turnOff(show.deviceId)
                try {
                    castScreens.show(show.deviceId, show.url)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    log.warn("Couldn't show the party screen on {}: {}", show.deviceId, e.toString())
                    throw ApiException(HttpStatusCode.BadGateway, ErrorCode.INVALID, e.message ?: "The TV didn't answer")
                }
                call.respond(nearbyState(Int.MAX_VALUE))
            }
            post("/nearby/screen/stop") {
                castScreens.stop(call.receive<NearbyStop>().deviceId)
                call.respond(nearbyState(Int.MAX_VALUE))
            }
            post("/nearby/volume") {
                val change = call.receive<NearbyVolume>()
                nearby.setVolume(change.deviceId, change.volume)
                call.respond(nearbyState(Int.MAX_VALUE))
            }
            // The TV's own volume while it shows a party screen (the page there plays at full volume).
            post("/nearby/screen/volume") {
                val change = call.receive<NearbyVolume>()
                try {
                    castScreens.setVolume(change.deviceId, change.volume)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    throw ApiException(HttpStatusCode.BadGateway, ErrorCode.INVALID, e.message ?: "The TV didn't answer")
                }
                call.respond(nearbyState(Int.MAX_VALUE))
            }
            get("/music") { call.respond(musicStatus()) }
            put("/music") {
                val change = call.receive<MusicChange>()
                settings.update { s -> s.copy(music = change.music ?: s.music, folders = change.folders?.map { File(it).absolutePath }?.distinct() ?: s.folders) }
                applyMusic()
                call.respond(musicStatus())
            }
            post("/music/rescan") {
                library.rescan(wait = true)
                call.respond(musicStatus())
            }
            // The window plays [song] (it counts as a play, like a room's) or has it next.
            // `here`: the song cache had it whole before it came up next (else this computer's module
            // looks it up, or did just now as the song before played, and the cache keeps it): the
            // window says where the sound comes from.
            post("/started") {
                val song = call.receive<Song>()
                val here = cache.hadBefore(song.id)
                playing = (playing + song.id).toList().takeLast(KEPT_PLAYING).toSet()
                cache.started(song)
                call.respond(Started(here))
            }
            post("/known") {
                val song = call.receive<Song>()
                playing = (playing + song.id).toList().takeLast(KEPT_PLAYING).toSet()
                cache.know(song)
                call.respond(HttpStatusCode.NoContent)
            }
            // Your YouTube Music sign-in, from your server account (null: none there): for the song
            // cache's likes, history and playlists offline.
            put("/youtube") {
                val sign = call.receive<YoutubeSign>()
                if (youtube.set(sign.cookie)) {
                    applyCacheRules()
                    keptPlaylists.set(settings.current.mostPlayedPlaylists)
                }
                call.respond(YoutubeSigned(youtube.signedIn))
            }
            // Your login on your server (a host token for its own address; none: logged out), for the
            // song graph's copy and the genres your devices share.
            put("/account") {
                val link = call.receive<AccountLink>()
                if (account.set(link.server, link.token, link.expiresAt)) {
                    scope.launch { runCatching { graphCopy.refresh() } }
                }
                call.respond(HttpStatusCode.NoContent)
            }
            // The server asked for one of this computer's songs, for another player in a room.
            post("/upload") {
                val upload = call.receive<Upload>()
                val file = library.fileOf(upload.songId) ?: throw ApiException(HttpStatusCode.NotFound, ErrorCode.NOT_FOUND, "That song isn't on this computer")
                send(file, upload)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }

    private suspend fun musicStatus(): MusicStatus {
        val s = settings.current
        return MusicStatus(
            music = s.music,
            folders = s.folders.map { MusicFolderInfo(it, File(it).name.ifEmpty { it }) },
            songs = if (s.music) library.tracks().size else 0,
            scanning = library.scanning,
            libraryId = library.id,
            cacheLibraryId = cacheLibrary.id,
        )
    }

    private suspend fun send(file: File, upload: Upload) = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val request = HttpRequest.newBuilder(URI(upload.url))
            .timeout(Duration.ofMinutes(10))
            .header("X-Device-Secret", upload.secret)
            .header("Content-Type", ComputerLibrary.TYPES[file.extension.lowercase()] ?: "application/octet-stream")
            .PUT(HttpRequest.BodyPublishers.ofFile(file.toPath()))
            .build()
        val response = uploads.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() >= 400) throw ApiException(HttpStatusCode.BadGateway, ErrorCode.INVALID, "The server answered ${response.statusCode()}")
        log.info("Sent {} to the server ({} KB in {} ms)", upload.songId, file.length() / 1024, (System.nanoTime() - started) / 1_000_000)
    }

    @Serializable
    data class MusicChange(val music: Boolean? = null, val folders: List<String>? = null)

    @Serializable
    data class MusicFolderInfo(val path: String, val name: String)

    @Serializable
    data class MusicStatus(val music: Boolean, val folders: List<MusicFolderInfo>, val songs: Int, val scanning: Boolean, val libraryId: String, val cacheLibraryId: String)

    @Serializable
    data class Upload(val songId: String, val url: String, val secret: String)

    @Serializable
    data class PhoneCopyRequest(val phone: PhoneCopy.Phone, val token: String? = null, val which: Set<PhoneCopy.Which>? = null)

    @Serializable
    data class YoutubeSign(val cookie: String? = null)

    /** A song's audio for the window's player: [base] + its ID + `?key=` [key]. */
    @Serializable
    data class AudioAddress(val base: String, val key: String)

    @Serializable
    data class WindowTicket(val ticket: String)

    @Serializable
    data class AccountLink(val server: String? = null, val token: String? = null, val expiresAt: Long = 0)

    @Serializable
    data class YoutubeSigned(val signedIn: Boolean)

    /** What `/api/desktop/started` answers: whether the song cache has the song already. */
    @Serializable
    data class Started(val here: Boolean)

    @Serializable
    data class PhoneCopyWhich(val which: Set<PhoneCopy.Which>)

    @Serializable
    data class NearbyDevice(val id: String, val name: String, val kind: OutputKind)

    @Serializable
    data class NearbyNotice(val id: Int, val text: String)

    /** Like the phone app's bridge `nearby` (shown: the party screens on TVs here), with the notices after the one asked for. */
    @Serializable
    data class NearbyState(
        val devices: List<NearbyDevice>,
        val playing: NearbyPlaying?,
        val notices: List<NearbyNotice>,
        val lastNotice: Int,
        val shown: List<ShownScreen> = emptyList(),
    )

    @Serializable
    data class NearbyScreen(val deviceId: String, val url: String)

    @Serializable
    data class NearbyPlay(val deviceId: String, val hostUrl: String, val code: String, val guestToken: String)

    @Serializable
    data class NearbyStop(val deviceId: String)

    @Serializable
    data class NearbyVolume(val deviceId: String, val volume: Double)

    companion object {
        private val log = LoggerFactory.getLogger(DesktopHost::class.java)
        private val uploads = java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(10)).build()
        private const val PLACE = "computer"
        const val WINDOW_ENTER = "/api/window/enter"
        private const val WINDOW_COOKIE = "ytmp_window"
        private const val TICKET_MS = 60_000L
        private const val WINDOW_STORAGE = "window-storage.json"
        private const val MAX_WINDOW_STORAGE = 1_000_000

        private fun randomHex(bytes: Int): String =
            ByteArray(bytes).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        private const val AUDIO_PATH = "/api/audio/"
        private const val KEPT_PLAYING = 3
        private const val KEPT_NOTICES = 20
        private const val DISCOVERY_DELAY_MS = 3_000L
    }
}

/**
 * What's kept for this computer (`desktop.json`): the cache's size and what it keeps, and the
 * music on it. The cache and the music are off at first; songs are kept from their 2nd play in 3 months.
 */
class DesktopSettings(private val file: File) {
    @Serializable
    data class Values(
        val cacheBytes: Long = 0,
        val music: Boolean = false,
        val folders: List<String> = emptyList(),
        /** The port speakers get the audio from (DesktopHost.lanServer), kept so the firewall's answer keeps working. */
        val lanPort: Int = 0,
        /** Songs are kept from their [keepPlays]th play in [keepDays] days (SongCache.setKeepRule). */
        val keepPlays: Int = 2,
        val keepDays: Int = 90,
        /** From your YouTube Music (CachePrefill): recent likes, your history, a Takeout export. */
        val keepLiked: Int = 0,
        val fromHistory: Boolean = false,
        val fromTakeout: Boolean = false,
        val takeoutRules: List<TakeoutRule>? = null,
        /** How many of your most played playlists are kept offline (KeptPlaylists). */
        val mostPlayedPlaylists: Int = 0,
        /** A copy of your song graph is kept here (GraphCopyStore). */
        val graphCopy: Boolean = true,
    )

    @Volatile var current: Values = runCatching { json.decodeFromString<Values>(file.readText()) }.getOrDefault(Values())
        private set

    val cacheBytes get() = current.cacheBytes

    @Synchronized
    fun update(change: (Values) -> Values) {
        current = change(current)
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(Values.serializer(), current))
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

fun main() {
    val env = System.getenv()
    fun need(name: String) = env[name]?.takeIf { it.isNotEmpty() } ?: error("$name is missing")
    val config = DesktopHost.Config(
        port = need("YTMP_HOST_PORT").toInt(),
        key = need("YTMP_HOST_KEY"),
        dir = File(need("YTMP_HOST_DIR")),
        windowBase = need("YTMP_HOST_WINDOW_BASE"),
        moduleUrl = need("YTMP_MODULE_URL"),
        moduleKey = need("YTMP_MODULE_KEY"),
        device = need("YTMP_DEVICE"),
        webApp = env["YTMP_HOST_WEB"]?.takeIf { it.isNotEmpty() }?.let(::File),
    )
    DesktopHost(config).start()
}
