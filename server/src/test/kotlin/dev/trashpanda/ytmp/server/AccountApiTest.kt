package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.host.SharedGenres
import dev.trashpanda.ytmp.protocol.GenreAnswer
import dev.trashpanda.ytmp.protocol.GenreExchange
import dev.trashpanda.ytmp.host.RemoteSourceModule

import dev.trashpanda.ytmp.core.RoomHooks
import dev.trashpanda.ytmp.core.RoomManager
import dev.trashpanda.ytmp.host.AccountTokens
import dev.trashpanda.ytmp.host.HostOptions
import dev.trashpanda.ytmp.host.HostSources
import dev.trashpanda.ytmp.host.TrustedAuthServers
import dev.trashpanda.ytmp.host.ytmpModule
import dev.trashpanda.ytmp.protocol.HistoryImport
import dev.trashpanda.ytmp.protocol.SearchPage
import dev.trashpanda.ytmp.protocol.AccountListResponse
import dev.trashpanda.ytmp.protocol.AuthServerInfo
import dev.trashpanda.ytmp.protocol.AuthServerRef
import dev.trashpanda.ytmp.protocol.ClientMessage
import dev.trashpanda.ytmp.protocol.CreateRoomRequest
import dev.trashpanda.ytmp.protocol.CreateRoomResponse
import dev.trashpanda.ytmp.protocol.HostInfo
import dev.trashpanda.ytmp.protocol.HostKind
import dev.trashpanda.ytmp.protocol.HostTokenRequest
import dev.trashpanda.ytmp.protocol.HostTokenResponse
import dev.trashpanda.ytmp.protocol.InviteResponse
import dev.trashpanda.ytmp.protocol.LoginRequest
import dev.trashpanda.ytmp.protocol.PROTOCOL_VERSION
import dev.trashpanda.ytmp.protocol.AccountSettings
import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.protocol.Command
import dev.trashpanda.ytmp.protocol.HistoryPage
import dev.trashpanda.ytmp.protocol.FriendGroup
import dev.trashpanda.ytmp.protocol.FriendRequest
import dev.trashpanda.ytmp.protocol.FriendsOverview
import dev.trashpanda.ytmp.protocol.GroupRequest
import dev.trashpanda.ytmp.protocol.Person
import dev.trashpanda.ytmp.protocol.ReceivedShares
import dev.trashpanda.ytmp.protocol.ShareRequest
import dev.trashpanda.ytmp.protocol.ShareResult
import dev.trashpanda.ytmp.protocol.ShowOnHome
import dev.trashpanda.ytmp.protocol.EpisodeProgress
import dev.trashpanda.ytmp.protocol.EpisodeProgressList
import dev.trashpanda.ytmp.protocol.EpisodeProgressReport
import dev.trashpanda.ytmp.protocol.MarkEpisodeRequest
import dev.trashpanda.ytmp.protocol.PlayedOften
import dev.trashpanda.ytmp.protocol.PlayReport
import dev.trashpanda.ytmp.protocol.PodcastRef
import dev.trashpanda.ytmp.protocol.SearchResponse
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.http.HttpHeaders
import dev.trashpanda.ytmp.protocol.QueuePosition
import dev.trashpanda.ytmp.protocol.Song
import dev.trashpanda.ytmp.host.PlayReporter
import kotlinx.coroutines.launch
import kotlin.test.assertFalse
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import dev.trashpanda.ytmp.protocol.PhoneCopyState
import dev.trashpanda.ytmp.protocol.PhoneCopyAsked
import dev.trashpanda.ytmp.protocol.MyPhone
import dev.trashpanda.ytmp.protocol.OwnDeviceRequest
import dev.trashpanda.ytmp.protocol.OwnHostAnswer
import dev.trashpanda.ytmp.protocol.OwnHostCheck
import dev.trashpanda.ytmp.host.OwnHostProofs
import dev.trashpanda.ytmp.protocol.Permission
import dev.trashpanda.ytmp.protocol.Role
import dev.trashpanda.ytmp.protocol.RoleTemplate
import dev.trashpanda.ytmp.protocol.RoomSettings
import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.ServerMessage
import dev.trashpanda.ytmp.protocol.SessionResponse
import dev.trashpanda.ytmp.protocol.SignupMode
import dev.trashpanda.ytmp.protocol.SignupRequest
import dev.trashpanda.ytmp.protocol.YoutubeSignInRequest
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.delete
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountApiTest {
    /** testApplication's pages live at http://localhost. */
    private val origin = "http://localhost"

    private fun ApplicationTestBuilder.setup(signup: SignupMode = SignupMode.INVITE, genres: SharedGenres? = null): AccountService {
        val db = Database.open(DatabaseConfig(path = Files.createTempDirectory("ytmp").resolve("ytmp.db").toString()))
        val accounts = Accounts(db)
        val key = accounts.signingKey()
        val service = AccountService(accounts, "test.example", key, signup, History(db), trackingDefault = true, graph = SongGraph(db), isOwnOrigin = { it == origin }, episodes = Episodes(db), social = Social(db), genres = genres)
        val auth = TrustedAuthServers(isOwnOrigin = { it == origin }, ownTemplates = service::roleTemplate, ownPlays = service::recordPlay).apply { trust(AuthServerRef(null, "test.example"), key.public) }
        application {
            val scope = CoroutineScope(SupervisorJob())
            val rooms = RoomManager({ id -> "https://stream/$id" }, scope, hooks = RoomHooks(onPlayFinished = PlayReporter(auth, scope)::report))
            ytmpModule(rooms, HostSources({ _, _ -> SearchPage(emptyList()) }), HostOptions(kind = HostKind.SERVER, auth = auth), extraApi = { service.routes(this); AdminApi(service, rooms).routes(this) })
        }
        return service
    }

    private fun ApplicationTestBuilder.jsonClient() = createClient {
        install(ContentNegotiation) { json(ProtocolJson) }
        install(WebSockets)
    }

    private suspend fun HttpClient.postJson(path: String, body: Any, session: String? = null): HttpResponse = post(path) {
        contentType(ContentType.Application.Json)
        session?.let(::bearerAuth)
        setBody(body)
    }

    @Test
    fun `your computer asks your phone through the server, and the waiting phone hears at once`() = testApplication {
        setup(SignupMode.OPEN)
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>().sessionToken
        val sam = client.postJson("/api/account/signup", SignupRequest("sam", "password123", "Sam")).body<SessionResponse>().sessionToken
        val phone = client.postJson("/api/account/host-token", HostTokenRequest("http://192.168.1.23:8765"), anna).body<HostTokenResponse>().token
        suspend fun asked(query: String = "") = client.get("/api/auth/phone-copy$query") { bearerAuth(phone) }.body<PhoneCopyAsked>()

        assertFalse(asked().asked)
        coroutineScope {
            // The open app waits on the server; the computer asks.
            val waiting = async { asked("?wait=20") }
            delay(300)
            val state = client.post("/api/account/phone-copy/ask") { bearerAuth(anna) }.body<PhoneCopyState>()
            val heard = withTimeout(5_000) { waiting.await() }
            assertTrue(heard.asked)
            assertEquals(state.askedUntil, heard.until)
            // Answered: not again for the same ask.
            assertFalse(asked("?after=${heard.until}").asked)
        }
        // The phone says where it is: only its owner sees it.
        assertEquals(HttpStatusCode.NoContent, client.postJson("/api/auth/phone-copy/here", MyPhone("p1", "Pixel", "http://192.168.1.23:8765"), phone).status)
        assertEquals(listOf("Pixel"), client.get("/api/account/phone-copy") { bearerAuth(anna) }.body<PhoneCopyState>().phones.map { it.name })
        assertEquals(emptyList(), client.get("/api/account/phone-copy") { bearerAuth(sam) }.body<PhoneCopyState>().phones)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/auth/phone-copy").status)
    }

    @Test
    fun `devices share songs' genres through the server`() = testApplication {
        val list = object : SharedGenres {
            val kept = HashMap(mapOf("ytm:a" to "Pop"))
            override fun knownGenres(songIds: Collection<String>) = songIds.mapNotNull { id -> kept[id]?.let { id to it } }.toMap()
            override fun addGenres(found: Map<String, String>) = found.forEach { (id, g) -> kept.putIfAbsent(id, g) }
        }
        setup(SignupMode.OPEN, genres = list)
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>().sessionToken
        val phone = client.postJson("/api/account/host-token", HostTokenRequest("http://192.168.1.23:8765"), anna).body<HostTokenResponse>().token
        val answer = client.postJson("/api/auth/genres", GenreExchange(found = mapOf("ytm:b" to "Rock"), wanted = listOf("ytm:a", "ytm:c")), phone).body<GenreAnswer>()
        assertEquals(mapOf("ytm:a" to "Pop"), answer.genres)
        assertEquals("Rock", list.kept["ytm:b"])
        assertEquals(HttpStatusCode.Unauthorized, client.postJson("/api/auth/genres", GenreExchange(wanted = listOf("ytm:a"))).status)
    }

    @Test
    fun `your YouTube Music sign-in only comes back with your login session, never a host token`() = testApplication {
        val db = Database.open(DatabaseConfig(path = Files.createTempDirectory("ytmp").resolve("ytmp.db").toString()))
        val accounts = Accounts(db)
        val key = accounts.signingKey()
        val service = AccountService(accounts, "test.example", key, SignupMode.OPEN, History(db))
        val auth = TrustedAuthServers(isOwnOrigin = { it == origin }).apply { trust(AuthServerRef(null, "test.example"), key.public) }
        val youtube = YoutubeLinks(accounts, "module-key", RemoteSourceModule(HttpClient(), "http://unused", ""), CoroutineScope(SupervisorJob()))
        application {
            val rooms = RoomManager({ id -> "https://stream/$id" }, CoroutineScope(SupervisorJob()))
            ytmpModule(rooms, HostSources({ _, _ -> SearchPage(emptyList()) }), HostOptions(kind = HostKind.SERVER, auth = auth), extraApi = {
                service.routes(this)
                youtube.routes(this) { call -> service.sessionAccount(call)?.id }
            })
        }
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>()
        val hostToken = client.postJson("/api/account/host-token", HostTokenRequest(origin), session = anna.sessionToken).body<HostTokenResponse>().token
        suspend fun cookieWith(token: String?) = client.get("/api/account/youtube/cookie") { token?.let(::bearerAuth) }

        assertEquals(HttpStatusCode.NotFound, cookieWith(anna.sessionToken).status) // nothing stored yet
        accounts.setData(accounts.find("anna")!!.id, "youtube_cookie", youtube.encrypt("SID=1; __Secure-3PAPISID=x"))
        assertEquals("SID=1; __Secure-3PAPISID=x", cookieWith(anna.sessionToken).body<YoutubeSignInRequest>().cookie)
        assertEquals(HttpStatusCode.Unauthorized, cookieWith(hostToken).status)
        assertEquals(HttpStatusCode.Unauthorized, cookieWith(null).status)
    }

    @Test
    fun `a YouTube Music token is only for your YouTube Music on your server`() = testApplication {
        val service = setup(SignupMode.OPEN)
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>()
        val token = client.post("/api/account/youtube-token") { bearerAuth(anna.sessionToken) }.body<HostTokenResponse>().token

        // What it may do.
        assertEquals("anna@test.example", service.verifyYoutubeToken(token, HttpMethod.Get, "/api/me/library"))
        assertEquals("anna@test.example", service.verifyYoutubeToken(token, HttpMethod.Put, "/api/me/likes/ytm:abc"))
        assertEquals("anna@test.example", service.verifyYoutubeToken(token, HttpMethod.Post, "/api/me/playlists/PLx/songs"))
        // Not destroying or changing things, and it's not a login.
        assertNull(service.verifyYoutubeToken(token, HttpMethod.Delete, "/api/me/playlists/PLx"))
        assertNull(service.verifyYoutubeToken(token, HttpMethod.Post, "/api/me/playlists/PLx/remove"))
        assertNull(service.verifyYoutubeToken(token, HttpMethod.Put, "/api/me/youtube/history"))
        assertNull(service.verifyYoutubeToken(token, HttpMethod.Get, "/api/rooms"))
        assertNull(service.verifyOwnToken(token))
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/auth/role-template") { bearerAuth(token) }.status)
        // A normal host token isn't a YouTube Music token either.
        val hostToken = client.postJson("/api/account/host-token", HostTokenRequest(origin), session = anna.sessionToken).body<HostTokenResponse>().token
        assertNull(service.verifyYoutubeToken(hostToken, HttpMethod.Get, "/api/me/library"))
        // Only with your login session.
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/account/youtube-token") { bearerAuth(hostToken) }.status)
    }

    @Test
    fun `the first account is the admin, after that sign-up needs an invite`() = testApplication {
        setup()
        val client = jsonClient()
        assertTrue(client.get("/api/auth/info").body<AuthServerInfo>().needsAdmin)

        val admin = client.postJson("/api/account/signup", SignupRequest("Jonah", "correct horse", "Jonah")).body<SessionResponse>()
        assertEquals("jonah@test.example", admin.account.id)
        assertTrue(admin.account.isAdmin)

        assertEquals(HttpStatusCode.Forbidden, client.postJson("/api/account/signup", SignupRequest("anna", "password123")).status)
        assertEquals(HttpStatusCode.Unauthorized, client.postJson("/api/admin/invites", "", session = "nope").status)

        val invite = client.postJson("/api/admin/invites", "", session = admin.sessionToken).body<InviteResponse>()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", invite = invite.code)).body<SessionResponse>()
        assertEquals(false, anna.account.isAdmin)
        // An invite works once.
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/account/signup", SignupRequest("bob", "password123", invite = invite.code)).status)
        // Only the admin lists accounts.
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/admin/accounts") { bearerAuth(anna.sessionToken) }.status)
        assertEquals(listOf("anna", "jonah"), client.get("/api/admin/accounts") { bearerAuth(admin.sessionToken) }.body<AccountListResponse>().accounts.map { it.username })
    }

    @Test
    fun `wrong passwords are refused, and guessing is slowed down`() = testApplication {
        setup(SignupMode.OPEN)
        val client = jsonClient()
        client.postJson("/api/account/signup", SignupRequest("anna", "password123"))

        assertEquals(HttpStatusCode.OK, client.postJson("/api/account/login", LoginRequest("ANNA", "password123")).status)
        repeat(5) { assertEquals(HttpStatusCode.Unauthorized, client.postJson("/api/account/login", LoginRequest("anna", "wrong")).status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.postJson("/api/account/login", LoginRequest("anna", "password123")).status)
    }

    @Test
    fun `a host token makes you the room owner, on any device`() = testApplication {
        setup(SignupMode.OPEN)
        val client = jsonClient()
        val session = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna B")).body<SessionResponse>().sessionToken
        assertEquals(listOf(AuthServerRef(null, "test.example")), client.get("/api/host").body<HostInfo>().authServers)

        val token = client.postJson("/api/account/host-token", HostTokenRequest("HTTP://LOCALHOST/"), session).body<HostTokenResponse>().token
        val created = client.post("/api/rooms") {
            contentType(ContentType.Application.Json)
            bearerAuth(token)
            setBody(CreateRoomRequest("Party"))
        }.body<CreateRoomResponse>()

        // Another device: no owner token, but the same account.
        client.webSocket("/ws") {
            send(Frame.Text(ProtocolJson.encodeToString(ClientMessage.serializer(), ClientMessage.Hello(PROTOCOL_VERSION, created.code, "phone", null, null, accountToken = token))))
            val welcome = assertIs<ServerMessage.Welcome>(ProtocolJson.decodeFromString(ServerMessage.serializer(), (incoming.receive() as Frame.Text).readText()))
            assertEquals("anna@test.example", welcome.accountId)
            val me = welcome.state.participants.single()
            assertEquals("Anna B", me.name)
            assertEquals("anna@test.example", me.accountId)
            assertTrue(me.isOwner)
        }

        // A token made for another host's page is not accepted here: that page's host could replay it.
        val other = client.postJson("/api/account/host-token", HostTokenRequest("http://192.168.1.50:8765"), session).body<HostTokenResponse>().token
        client.webSocket("/ws") {
            send(Frame.Text(ProtocolJson.encodeToString(ClientMessage.serializer(), ClientMessage.Hello(PROTOCOL_VERSION, created.code, "evil", null, null, accountToken = other))))
            val welcome = assertIs<ServerMessage.Welcome>(ProtocolJson.decodeFromString(ServerMessage.serializer(), (incoming.receive() as Frame.Text).readText()))
            assertNull(welcome.accountId)
            assertEquals(false, welcome.state.participants.first { it.id == welcome.participantId }.isOwner)
        }
    }

    @Test
    fun `rooms you create start with the roles saved to your account`() = testApplication {
        setup(SignupMode.OPEN)
        val client = jsonClient()
        val session = client.postJson("/api/account/signup", SignupRequest("anna", "password123")).body<SessionResponse>().sessionToken
        val template = RoleTemplate(
            listOf(Role("boss", "Boss", "#ffaa00", Permission.entries), Role("crowd", "Crowd", "#00aaff", listOf(Permission.ADD_SONGS))),
            RoomSettings("crowd", "crowd"),
        )
        val saved = client.put("/api/account/role-template") {
            contentType(ContentType.Application.Json)
            bearerAuth(session)
            setBody(template)
        }.body<RoleTemplate>()
        assertEquals(template.roles to template.settings, saved.roles to saved.settings)

        val token = client.postJson("/api/account/host-token", HostTokenRequest(origin), session).body<HostTokenResponse>().token
        // What a host on another machine would do with the token:
        assertEquals(template.roles, client.get("/api/auth/role-template") { bearerAuth(token) }.body<RoleTemplate>().roles)

        val created = client.post("/api/rooms") {
            contentType(ContentType.Application.Json)
            bearerAuth(token)
            setBody(CreateRoomRequest("Party"))
        }.body<CreateRoomResponse>()
        client.webSocket("/ws") {
            send(Frame.Text(ProtocolJson.encodeToString(ClientMessage.serializer(), ClientMessage.Hello(PROTOCOL_VERSION, created.code, "Guest", null, null))))
            val welcome = assertIs<ServerMessage.Welcome>(ProtocolJson.decodeFromString(ServerMessage.serializer(), (incoming.receive() as Frame.Text).readText()))
            assertEquals(template.roles, welcome.state.roles)
            assertEquals("crowd", welcome.state.participants.single().roleId)
        }
    }

    @Test
    fun `your history from your phone's app and with a history token, not with a token for another host`() = testApplication {
        val service = setup(SignupMode.OPEN)
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>().sessionToken
        fun song(id: String) = Song(id, "Song $id", listOf(ArtistRef(null, "Artist")), null, 200_000, emptyList())
        val start = System.currentTimeMillis() - 3_600_000
        service.recordPlay("anna", PlayReport(song("ytm:a"), start, 200_000, false, "SOLO", "Mine", true, "Anna", emptyList(), false))
        service.recordPlay("anna", PlayReport(song("ytm:b"), start + 200_000, 200_000, false, "SOLO", "Mine", true, "Anna", emptyList(), false))

        val phone = client.postJson("/api/account/host-token", HostTokenRequest(PHONE_APP_ORIGIN), anna).body<HostTokenResponse>().token
        val friend = client.postJson("/api/account/host-token", HostTokenRequest("http://192.168.1.50:8765"), anna).body<HostTokenResponse>().token
        val scoped = client.post("/api/account/history-token") { bearerAuth(anna) }.body<HostTokenResponse>().token
        for (token in listOf(anna, phone, scoped)) assertEquals(2, client.get("/api/account/history") { bearerAuth(token) }.body<HistoryPage>().plays.size)
        // Every host you join has a token like this: it doesn't open your history.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/account/history") { bearerAuth(friend) }.status)
        // The history token is only for that: no export, no deleting everything, no settings.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/account/history/export") { bearerAuth(scoped) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.delete("/api/account/history?all=true") { bearerAuth(scoped) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/account/settings") { bearerAuth(scoped) }.status)
        // Pages elsewhere may call it.
        val preflight = client.options("/api/account/history") {
            header(HttpHeaders.Origin, "http://192.168.1.50:8765")
            header(HttpHeaders.AccessControlRequestMethod, "DELETE")
            header(HttpHeaders.AccessControlRequestHeaders, "authorization")
        }
        assertEquals(HttpStatusCode.OK, preflight.status)
        assertEquals("*", preflight.headers[HttpHeaders.AccessControlAllowOrigin])

        // Hosts ask for songs that go together (the song graph), with any token of the account.
        for (token in listOf(phone, friend)) {
            assertEquals(listOf("ytm:b"), client.get("/api/auth/radio?id=ytm:a") { bearerAuth(token) }.body<SearchResponse>().items.map { it.id })
        }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/auth/radio?id=ytm:a").status)

        val first = client.get("/api/account/history") { bearerAuth(phone) }.body<HistoryPage>().plays.first()
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/account/history/${first.id}") { bearerAuth(scoped) }.status)
        assertEquals(1, client.get("/api/account/history") { bearerAuth(phone) }.body<HistoryPage>().plays.size)
    }

    @Test
    fun `listen again is the songs you played at least twice lately, most played first`() = testApplication {
        val service = setup(SignupMode.OPEN)
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>().sessionToken
        fun song(id: String, title: String = "Song $id") = Song(id, title, listOf(ArtistRef(null, "Artist")), null, 200_000, emptyList())
        val now = System.currentTimeMillis()
        var at = now - 20 * 86_400_000L
        fun play(song: Song, skipped: Boolean = false, whenPlayed: Long = at.also { at += 300_000 }) =
            service.recordPlay("anna", PlayReport(song, whenPlayed, 200_000, skipped, "SOLO", "Mine", true, "Anna", emptyList(), false))
        play(song("ytm:twice"))
        repeat(3) { play(song("ytm:thrice")) }
        play(song("ytm:once"))
        play(song("ytm:skipped"))
        play(song("ytm:skipped"), skipped = true)
        repeat(2) { play(song("ytm:old"), whenPlayed = now - 40 * 86_400_000L - it) }
        repeat(2) { play(song("ytm:ep").copy(podcast = PodcastRef("MPSPx", "Talk"))) }
        // Its second play: the newest title it was heard with shows.
        play(song("ytm:twice", "New title"))

        val often = client.get("/api/account/history/often") { bearerAuth(anna) }.body<PlayedOften>().songs
        assertEquals(listOf("ytm:thrice", "ytm:twice"), often.map { it.id })
        assertEquals("New title", often[1].title)
        // Pages elsewhere may call it, with the token for your history.
        val scoped = client.post("/api/account/history-token") { bearerAuth(anna) }.body<HostTokenResponse>().token
        assertEquals(2, client.get("/api/account/history/often?limit=5") { bearerAuth(scoped) }.body<PlayedOften>().songs.size)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/account/history/often").status)
    }

    @Test
    fun `listen again counts days not plays, older days less, and two songs an artist`() = testApplication {
        val service = setup(SignupMode.OPEN)
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>().sessionToken
        val day = 86_400_000L
        val now = System.currentTimeMillis()
        fun play(id: String, artist: String, daysAgo: Int, times: Int = 1, podcast: PodcastRef? = null) = repeat(times) {
            val song = Song("ytm:$id", id, listOf(ArtistRef(null, artist)), null, 200_000, emptyList(), podcast = podcast)
            service.recordPlay("anna", PlayReport(song, now - daysAgo * day - it, 200_000, false, "SOLO", "Mine", true, "Anna", emptyList(), false))
        }
        play("binge", "Party", 1, times = 12)
        for (d in listOf(2, 9, 16, 23)) play("steady", "Mira", d)
        for (d in listOf(3, 10, 17)) play("second", "Mira", d)
        for (d in listOf(4, 11)) play("third", "Mira", d)
        // More days, but long ago: worth less than two recent ones.
        for (d in listOf(80, 82, 84, 86, 88)) play("faded", "Old", d)
        for (d in listOf(5, 6)) play("recent", "New", d)
        for (d in listOf(95, 96, 97)) play("gone", "Gone", d)
        for (d in listOf(2, 3, 4)) play("episode", "Talk", d, podcast = PodcastRef("MPSPx", "Talk"))

        val songs = client.get("/api/account/history/often?days=90&min=2&limit=20&fade=30&perArtist=2&tz=UTC") { bearerAuth(anna) }.body<PlayedOften>().songs
        assertEquals(listOf("steady", "second", "recent", "faded"), songs.map { it.title })
    }

    @Test
    fun `hosts report episode progress, your own devices read it, podcast pages mark it`() = testApplication {
        setup(SignupMode.OPEN)
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>().sessionToken
        val phone = client.postJson("/api/account/host-token", HostTokenRequest(PHONE_APP_ORIGIN), anna).body<HostTokenResponse>().token
        val friend = client.postJson("/api/account/host-token", HostTokenRequest("http://192.168.1.50:8765"), anna).body<HostTokenResponse>().token
        val hour = 3_600_000L
        // A friend's host may report where you are (like plays), but not read it.
        assertEquals(HttpStatusCode.NoContent, client.postJson("/api/auth/episodes", EpisodeProgressReport("ytm:ep1", 20 * 60_000L, hour), friend).status)
        client.postJson("/api/auth/episodes", EpisodeProgressReport("ytm:ep2", hour - 30_000, hour), phone)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/auth/episodes/ytm:ep1") { bearerAuth(friend) }.status)
        assertEquals(EpisodeProgress("ytm:ep1", 20 * 60_000L, hour, played = false), client.get("/api/auth/episodes/ytm:ep1") { bearerAuth(phone) }.body<EpisodeProgress>())
        assertEquals(HttpStatusCode.NoContent, client.get("/api/auth/episodes/ytm:none") { bearerAuth(phone) }.status)

        // The podcast page: near the end is played; marking it unplayed starts it over.
        val list = client.get("/api/account/episodes?ids=ytm:ep1,ytm:ep2,ytm:none") { bearerAuth(phone) }.body<EpisodeProgressList>().episodes.associateBy { it.id }
        assertEquals(setOf("ytm:ep1", "ytm:ep2"), list.keys)
        assertTrue(list.getValue("ytm:ep2").played)
        client.put("/api/account/episodes/ytm:ep2") { bearerAuth(anna); contentType(ContentType.Application.Json); setBody(MarkEpisodeRequest(false)) }
        client.put("/api/account/episodes/ytm:ep1") { bearerAuth(anna); contentType(ContentType.Application.Json); setBody(MarkEpisodeRequest(true)) }
        val marked = client.get("/api/account/episodes?ids=ytm:ep1,ytm:ep2") { bearerAuth(anna) }.body<EpisodeProgressList>().episodes.associateBy { it.id }
        assertEquals(EpisodeProgress("ytm:ep2", 0, hour, played = false), marked["ytm:ep2"])
        assertEquals(EpisodeProgress("ytm:ep1", 0, hour, played = true), marked["ytm:ep1"])
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/account/episodes?ids=ytm:ep1") { bearerAuth(friend) }.status)
    }

    @Test
    fun `preferences are kept on the account, for pages that may read the history`() = testApplication {
        setup(SignupMode.OPEN)
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>().sessionToken
        val phone = client.postJson("/api/account/host-token", HostTokenRequest(PHONE_APP_ORIGIN), anna).body<HostTokenResponse>().token
        val friend = client.postJson("/api/account/host-token", HostTokenRequest("http://192.168.1.50:8765"), anna).body<HostTokenResponse>().token
        val scoped = client.post("/api/account/history-token") { bearerAuth(anna) }.body<HostTokenResponse>().token
        suspend fun put(token: String, json: String) = client.put("/api/account/preferences") { bearerAuth(token); contentType(ContentType.Application.Json); setBody(json) }
        suspend fun get(token: String) = client.get("/api/account/preferences") { bearerAuth(token) }.bodyAsText()

        assertEquals("{}", get(anna))
        assertEquals(HttpStatusCode.OK, put(phone, """{"songMenu":{"items":["radio"]},"soloHidden":["karaoke"]}""").status)
        // A PUT changes only its own keys; null removes one.
        put(scoped, """{"soloHidden":null,"other":1}""")
        for (token in listOf(anna, phone, scoped)) assertEquals("""{"songMenu":{"items":["radio"]},"other":1}""", get(token))
        // Every host you join has a token like this: it can't see or change them.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/account/preferences") { bearerAuth(friend) }.status)
        assertEquals(HttpStatusCode.BadRequest, put(anna, "[1]").status)
        assertEquals(HttpStatusCode.BadRequest, put(anna, """{"big":"${"x".repeat(70_000)}"}""").status)
    }

    @Test
    fun `friends share songs with each other and with groups, and they show until put away`() = testApplication {
        val service = setup(SignupMode.OPEN)
        val client = jsonClient()
        fun signup(name: String) = kotlinx.coroutines.runBlocking { client.postJson("/api/account/signup", SignupRequest(name, "password123", name.replaceFirstChar { it.uppercase() })).body<SessionResponse>().sessionToken }
        val anna = signup("anna")
        val bob = signup("bob")
        val carl = signup("carl")
        val dana = signup("dana")
        suspend fun befriend(token: String, username: String) = client.postJson("/api/account/friends", FriendRequest(username), token)
        suspend fun overview(token: String) = client.get("/api/account/friends") { bearerAuth(token) }.body<FriendsOverview>()
        suspend fun shares(token: String) = client.get("/api/account/shares") { bearerAuth(token) }.body<ReceivedShares>().shares

        // Friends both ways: one asks, the other says yes.
        assertEquals(listOf(Person("bob", "Bob")), befriend(anna, "bob").body<FriendsOverview>().outgoing)
        assertEquals(listOf(Person("anna", "Anna")), overview(bob).incoming)
        assertEquals(listOf(Person("anna", "Anna")), befriend(bob, "anna").body<FriendsOverview>().friends)
        assertEquals(listOf(Person("bob", "Bob")), overview(anna).friends)
        befriend(anna, "carl"); befriend(carl, "anna@test.example")
        assertEquals(HttpStatusCode.NotFound, befriend(anna, "nobody").status)
        assertEquals(HttpStatusCode.BadRequest, befriend(anna, "anna").status)

        // A group of Anna's friends; Dana isn't one.
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/account/groups", GroupRequest("Hardcore", listOf("bob", "dana")), anna).status)
        val group = client.postJson("/api/account/groups", GroupRequest(" Hardcore ", listOf("bob", "carl")), anna).body<FriendGroup>()
        assertEquals("Hardcore", group.name)
        assertEquals(listOf("anna", "bob", "carl"), group.members.map { it.username })
        assertEquals(listOf("Hardcore"), overview(carl).groups.map { it.name })

        // Bob shares with the group: Anna and Carl get it, once each, not Bob himself.
        val song = Song("ytm:hc1", "Hardcore Song", listOf(ArtistRef(null, "Angerfist")), null, 200_000, emptyList())
        val shared = client.postJson("/api/account/shares", ShareRequest(song, groups = listOf(group.id), note = "  this one! "), bob).body<ShareResult>()
        assertEquals(2, shared.recipients)
        val got = shares(carl).single()
        assertEquals(song, got.song)
        assertEquals("Hardcore", got.group)
        assertEquals(Person("bob", "Bob"), got.from)
        assertEquals("this one!", got.note)
        assertTrue(shares(bob).isEmpty())
        // Not to someone who isn't your friend, nor to a group you're not in.
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/account/shares", ShareRequest(song, friends = listOf("carl")), bob).status)
        assertEquals(HttpStatusCode.NotFound, client.postJson("/api/account/shares", ShareRequest(song, groups = listOf(group.id)), dana).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/account/shares", ShareRequest(song), bob).status)

        // Directly and through the group: Anna gets it once, from Carl himself.
        val direct = client.postJson("/api/account/shares", ShareRequest(song.copy(id = "ytm:hc2"), friends = listOf("anna"), groups = listOf(group.id)), carl).body<ShareResult>()
        assertEquals(2, direct.recipients)
        assertEquals(listOf("ytm:hc2" to null, "ytm:hc1" to "Hardcore"), shares(anna).map { it.song.id to it.group })

        // Put away: gone for Anna only. Taken back by Carl: gone for everyone.
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/account/shares/${shared.id}") { bearerAuth(anna) }.status)
        assertEquals(listOf("ytm:hc2"), shares(anna).map { it.song.id })
        assertEquals(listOf("ytm:hc1"), shares(carl).map { it.song.id })
        assertEquals(listOf("ytm:hc2"), shares(bob).map { it.song.id })
        client.delete("/api/account/shares/${direct.id}") { bearerAuth(carl) }
        assertTrue(shares(anna).isEmpty())
        assertTrue(shares(bob).isEmpty())
        assertEquals(HttpStatusCode.NotFound, client.delete("/api/account/shares/${shared.id}") { bearerAuth(dana) }.status)

        // Pages on other hosts reach it with the history token, not with a host token (every host you join has one).
        val scoped = client.post("/api/account/history-token") { bearerAuth(anna) }.body<HostTokenResponse>().token
        val elsewhere = client.postJson("/api/account/host-token", HostTokenRequest("http://192.168.1.50:8765"), anna).body<HostTokenResponse>().token
        assertEquals(HttpStatusCode.OK, client.get("/api/account/shares") { bearerAuth(scoped) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/account/friends") { bearerAuth(elsewhere) }.status)

        // Only the owner changes the group; others leave it.
        assertEquals(HttpStatusCode.BadRequest, client.put("/api/account/groups/${group.id}") { bearerAuth(bob); contentType(ContentType.Application.Json); setBody(GroupRequest("Mine", emptyList())) }.status)
        val renamed = client.put("/api/account/groups/${group.id}") { bearerAuth(anna); contentType(ContentType.Application.Json); setBody(GroupRequest("Gabber", listOf("bob"))) }.body<FriendGroup>()
        assertEquals("Gabber" to listOf("anna", "bob"), renamed.name to renamed.members.map { it.username })
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/account/groups/${group.id}") { bearerAuth(bob) }.status)
        assertEquals(listOf("anna"), overview(anna).groups.single().members.map { it.username })

        // Unfriending, and deleting an account, take it all away.
        client.delete("/api/account/friends/carl") { bearerAuth(anna) }
        assertTrue(overview(carl).friends.isEmpty())
        client.postJson("/api/account/shares", ShareRequest(song, friends = listOf("anna")), bob)
        client.postJson("/api/account/groups", GroupRequest("Bob's", listOf("anna")), bob)
        service.delete(service.accounts.find("bob")!!)
        assertEquals(FriendsOverview(Person("anna", "Anna"), emptyList(), emptyList(), emptyList(), emptyList()), overview(anna).copy(groups = emptyList()))
        assertEquals(listOf("Gabber"), overview(anna).groups.map { it.name })
        assertTrue(shares(anna).isEmpty())
    }

    @Test
    fun `a friend's and a group's page keep what they shared, Undo puts one back, and they can be kept off Home`() = testApplication {
        setup(SignupMode.OPEN)
        val client = jsonClient()
        fun signup(name: String) = kotlinx.coroutines.runBlocking { client.postJson("/api/account/signup", SignupRequest(name, "password123", name.replaceFirstChar { it.uppercase() })).body<SessionResponse>().sessionToken }
        val anna = signup("anna")
        val bob = signup("bob")
        client.postJson("/api/account/friends", FriendRequest("bob"), anna)
        client.postJson("/api/account/friends", FriendRequest("anna"), bob)
        val group = client.postJson("/api/account/groups", GroupRequest("Hardcore", listOf("bob")), anna).body<FriendGroup>()
        suspend fun shares(query: String = "") = client.get("/api/account/shares$query") { bearerAuth(anna) }.body<ReceivedShares>().shares.map { it.song.id }
        suspend fun overview() = client.get("/api/account/friends") { bearerAuth(anna) }.body<FriendsOverview>()
        suspend fun show(path: String, show: Boolean) = client.put("/api/account/$path/home") { bearerAuth(anna); contentType(ContentType.Application.Json); setBody(ShowOnHome(show)) }
        fun song(id: String) = Song("ytm:$id", id, listOf(ArtistRef(null, "Someone")), null, 200_000, emptyList())

        val direct = client.postJson("/api/account/shares", ShareRequest(song("a"), friends = listOf("anna")), bob).body<ShareResult>()
        client.postJson("/api/account/shares", ShareRequest(song("b"), groups = listOf(group.id)), bob)
        assertEquals(listOf("ytm:b", "ytm:a"), shares())

        // Taken off Home: still on Bob's page; Undo puts it back.
        client.delete("/api/account/shares/${direct.id}") { bearerAuth(anna) }
        assertEquals(listOf("ytm:b"), shares())
        assertEquals(listOf("ytm:b", "ytm:a"), shares("?from=bob"))
        assertEquals(listOf("ytm:b"), shares("?group=${group.id}"))
        assertEquals(HttpStatusCode.NoContent, client.post("/api/account/shares/${direct.id}/restore") { bearerAuth(anna) }.status)
        assertEquals(listOf("ytm:b", "ytm:a"), shares())
        assertEquals(HttpStatusCode.NotFound, client.post("/api/account/shares/${direct.id}/restore") { bearerAuth(bob) }.status)

        // The group off Home: only what came through it goes; Bob off Home: all of his.
        assertEquals(listOf(group.id), show("groups/${group.id}", false).body<FriendsOverview>().hiddenGroups)
        assertEquals(listOf("ytm:a"), shares())
        show("friends/bob", false)
        assertEquals(listOf("bob"), overview().hiddenFriends)
        assertTrue(shares().isEmpty())
        assertEquals(listOf("ytm:b", "ytm:a"), shares("?from=bob"))
        show("friends/bob", true)
        show("groups/${group.id}", true)
        assertEquals(listOf("ytm:b", "ytm:a"), shares())
        assertTrue(overview().hiddenFriends.isEmpty() && overview().hiddenGroups.isEmpty())
        assertEquals(HttpStatusCode.NotFound, show("friends/nobody", false).status)
        assertEquals(HttpStatusCode.NotFound, show("groups/nope", false).status)
    }

    @Test
    fun `plays go to the history of everyone tracking, without people who opted out`() = testApplication {
        setup(SignupMode.OPEN)
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>().sessionToken
        val bob = client.postJson("/api/account/signup", SignupRequest("bob", "password123", "Bob")).body<SessionResponse>().sessionToken
        // Bob keeps no history and doesn't want to show up in others'.
        client.put("/api/account/settings") {
            contentType(ContentType.Application.Json)
            bearerAuth(bob)
            setBody(AccountSettings(tracking = false, hideFromOthers = true))
        }
        val annaToken = client.postJson("/api/account/host-token", HostTokenRequest(origin), anna).body<HostTokenResponse>().token
        val bobToken = client.postJson("/api/account/host-token", HostTokenRequest(origin), bob).body<HostTokenResponse>().token

        val created = client.post("/api/rooms") {
            contentType(ContentType.Application.Json)
            bearerAuth(annaToken)
            setBody(CreateRoomRequest("Party"))
        }.body<CreateRoomResponse>()

        suspend fun io.ktor.client.plugins.websocket.DefaultClientWebSocketSession.hello(name: String, token: String?) {
            send(Frame.Text(ProtocolJson.encodeToString(ClientMessage.serializer(), ClientMessage.Hello(PROTOCOL_VERSION, created.code, name, null, null, accountToken = token))))
            incoming.receive()
        }
        val song = Song("ytm:1", "One More Time", listOf(ArtistRef(null, "Daft Punk")), null, 320_000, emptyList())
        // Anna (the owner) plays a song with Bob and Carl (a guest) in the room, and skips it.
        client.webSocket("/ws") {
            hello("Anna", annaToken)
            val others = listOf(
                launchJoin(client, created.code, "Bob", bobToken),
                launchJoin(client, created.code, "Carl", null),
            )
            kotlinx.coroutines.delay(300)
            send(Frame.Text(ProtocolJson.encodeToString(ClientMessage.serializer(), ClientMessage.CommandMessage("1", Command.AddSongs(listOf(song), QueuePosition.END)))))
            kotlinx.coroutines.delay(300)
            send(Frame.Text(ProtocolJson.encodeToString(ClientMessage.serializer(), ClientMessage.CommandMessage("2", Command.Skip()))))
            kotlinx.coroutines.delay(500)
            others.forEach { it.cancel() }
        }

        val history = client.get("/api/account/history") { bearerAuth(anna) }.body<HistoryPage>()
        val play = history.plays.single()
        assertEquals("One More Time", play.song.title)
        assertTrue(play.skipped)
        assertTrue(play.shared)
        assertTrue(play.addedByMe)
        assertEquals(listOf("Carl"), play.listenedWith.map { it.name }) // Bob opted out
        assertTrue(client.get("/api/account/history") { bearerAuth(bob) }.body<HistoryPage>().plays.isEmpty())

        assertEquals(1, client.get("/api/account/history?q=daft") { bearerAuth(anna) }.body<HistoryPage>().plays.size)
        assertEquals(0, client.get("/api/account/history?q=abba") { bearerAuth(anna) }.body<HistoryPage>().plays.size)
        assertEquals(HttpStatusCode.BadRequest, client.delete("/api/account/history") { bearerAuth(anna) }.status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/account/history/${play.id}") { bearerAuth(anna) }.status)
        assertTrue(client.get("/api/account/history") { bearerAuth(anna) }.body<HistoryPage>().plays.isEmpty())
    }

    private fun kotlinx.coroutines.CoroutineScope.launchJoin(client: HttpClient, code: String, name: String, token: String?) = launch {
        client.webSocket("/ws") {
            send(Frame.Text(ProtocolJson.encodeToString(ClientMessage.serializer(), ClientMessage.Hello(PROTOCOL_VERSION, code, name, null, null, accountToken = token))))
            for (frame in incoming) Unit
        }
    }

    @Test
    fun `tokens from an untrusted key or with a bad signature are refused`() {
        val key = AccountTokens.newKeyPair()
        val now = System.currentTimeMillis() / 1000
        val token = AccountTokens.sign(AccountTokens.Claims("a", "anna", "Anna", origin, now, now + 60), key.private)
        val auth = TrustedAuthServers(isOwnOrigin = { it == origin })
        assertNull(auth.verify(token))

        auth.trust(AuthServerRef("https://a", "a"), key.public)
        assertEquals("anna@a", auth.verify(token)?.id)
        val tampered = token.split('.').let { (h, p, s) -> "$h.${p.dropLast(2)}xx.$s" }
        assertNull(auth.verify(tampered))
        assertNull(auth.verify(AccountTokens.sign(AccountTokens.Claims("a", "anna", "Anna", origin, now - 120, now - 60), key.private)))
    }

    @Test
    fun `a Takeout export can come in parts, for a reverse proxy that takes little at once`() = testApplication {
        setup(SignupMode.OPEN)
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>().sessionToken
        val export = """[{"header":"YouTube Music","title":"Watched Song","titleUrl":"https://music.youtube.com/watch?v=abcdefghijk",""" +
            """"subtitles":[{"name":"Artist - Topic"}],"time":"2026-10-01T10:00:00Z"}]"""
        val bytes = export.toByteArray()
        val half = bytes.size / 2
        for ((i, part) in listOf(bytes.copyOfRange(0, half), bytes.copyOfRange(half, bytes.size)).withIndex()) {
            val sent = client.post("/api/account/imports/part?upload=abcdefgh12&part=$i") { bearerAuth(anna); setBody(part) }
            assertEquals(HttpStatusCode.NoContent, sent.status)
        }
        val made = client.post("/api/account/imports?upload=abcdefgh12") { bearerAuth(anna) }.body<HistoryImport>()
        assertEquals(1, made.plays)
        // The parts are gone once imported.
        assertEquals(HttpStatusCode.BadRequest, client.post("/api/account/imports?upload=abcdefgh12") { bearerAuth(anna) }.status)
    }

    @Test
    fun `your own phone joins without the question, only when the server knows its key and the proof is for that address`() = testApplication {
        setup(SignupMode.OPEN)
        val client = jsonClient()
        val anna = client.postJson("/api/account/signup", SignupRequest("anna", "password123", "Anna")).body<SessionResponse>().sessionToken
        val sam = client.postJson("/api/account/signup", SignupRequest("sam", "password123", "Sam")).body<SessionResponse>().sessionToken
        val appToken = client.postJson("/api/account/host-token", HostTokenRequest(PHONE_APP_ORIGIN), anna).body<HostTokenResponse>().token
        val joinedToken = client.postJson("/api/account/host-token", HostTokenRequest("http://192.168.1.50:8765"), anna).body<HostTokenResponse>().token
        val youtubeToken = client.post("/api/account/youtube-token") { bearerAuth(anna) }.body<HostTokenResponse>().token
        val phoneKey = AccountTokens.newKeyPair()
        val device = OwnDeviceRequest("Pixel 7", AccountTokens.encodeKey(phoneKey.public))
        suspend fun register(token: String, id: String = "pixel-1", request: OwnDeviceRequest = device) = client.put("/api/auth/devices/$id") {
            contentType(ContentType.Application.Json)
            bearerAuth(token)
            setBody(request)
        }.status

        // Only the phone's own app may say a key is the account's: not a host you joined, not a scoped token.
        assertEquals(HttpStatusCode.Forbidden, register(joinedToken))
        assertEquals(HttpStatusCode.Unauthorized, register(youtubeToken))
        assertEquals(HttpStatusCode.BadRequest, register(appToken, request = OwnDeviceRequest("Pixel 7", "not a key")))
        assertEquals(HttpStatusCode.NoContent, register(appToken))

        val phone = "http://192.168.1.23:8765"
        fun proof(origin: String = phone, key: java.security.PrivateKey = phoneKey.private, dev: String = "pixel-1", at: Long = System.currentTimeMillis() / 1000) =
            OwnHostProofs.sign(OwnHostProofs.Claims(dev, origin, at, java.util.UUID.randomUUID().toString()), key)
        suspend fun check(origin: String, proof: String, session: String = anna) =
            client.postJson("/api/account/own-host", OwnHostCheck(origin, proof), session).body<OwnHostAnswer>()

        val good = proof()
        assertEquals(OwnHostAnswer(own = true, withoutAsking = true, device = "Pixel 7"), check(phone, good))
        // Each proof works once.
        assertFalse(check(phone, good).own)
        // A host elsewhere passing on the phone's proof: it's for the phone's address, not its own.
        assertFalse(check("http://192.168.1.66:8765", proof()).own)
        // Someone else's key under the phone's id, an old proof, another account's phone.
        assertFalse(check(phone, proof(key = AccountTokens.newKeyPair().private)).own)
        assertFalse(check(phone, proof(at = System.currentTimeMillis() / 1000 - 600)).own)
        assertFalse(check(phone, proof(dev = "other")).own)
        assertFalse(check(phone, proof(), sam).own)
        assertEquals(HttpStatusCode.Unauthorized, client.postJson("/api/account/own-host", OwnHostCheck(phone, proof()), appToken).status)

        // The setting: off, the server still knows it's yours, but /connect asks.
        val settings = client.get("/api/account/settings") { bearerAuth(anna) }.body<AccountSettings>()
        assertTrue(settings.ownDevicesWithoutAsking)
        client.put("/api/account/settings") {
            contentType(ContentType.Application.Json)
            bearerAuth(anna)
            setBody(settings.copy(ownDevicesWithoutAsking = false))
        }
        assertEquals(OwnHostAnswer(own = true, withoutAsking = false, device = "Pixel 7"), check(phone, proof()))
        client.put("/api/account/settings") {
            contentType(ContentType.Application.Json)
            bearerAuth(anna)
            setBody(settings)
        }
        assertTrue(check(phone, proof()).withoutAsking)

        // A new key for the phone (a new owner had it, or it was reset) replaces the old one.
        val newKey = AccountTokens.newKeyPair()
        assertEquals(HttpStatusCode.NoContent, register(appToken, request = OwnDeviceRequest("Pixel 7", AccountTokens.encodeKey(newKey.public))))
        assertFalse(check(phone, proof()).own)
        assertTrue(check(phone, proof(key = newKey.private)).own)
    }
}
