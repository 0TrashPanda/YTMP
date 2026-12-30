package dev.trashpanda.ytmp.core

import dev.trashpanda.ytmp.protocol.RadioOptions
import dev.trashpanda.ytmp.protocol.AdminRoomInfo
import dev.trashpanda.ytmp.protocol.BanInfo
import dev.trashpanda.ytmp.protocol.ClientMessage
import dev.trashpanda.ytmp.protocol.Command
import dev.trashpanda.ytmp.protocol.ErrorCode
import dev.trashpanda.ytmp.protocol.CLEAR_ROOM_UNDO_MS
import dev.trashpanda.ytmp.protocol.ErrorInfo
import dev.trashpanda.ytmp.protocol.EpisodeProgress
import dev.trashpanda.ytmp.protocol.Event
import dev.trashpanda.ytmp.protocol.ItemList
import dev.trashpanda.ytmp.protocol.MAX_START_WAIT_SECONDS
import dev.trashpanda.ytmp.protocol.Migrant
import dev.trashpanda.ytmp.protocol.MigrationMode
import dev.trashpanda.ytmp.protocol.MigrationOffer
import dev.trashpanda.ytmp.protocol.NowPlaying
import dev.trashpanda.ytmp.protocol.OutputKind
import dev.trashpanda.ytmp.protocol.OwnLookups
import dev.trashpanda.ytmp.protocol.PROTOCOL_VERSION
import dev.trashpanda.ytmp.protocol.Permission
import dev.trashpanda.ytmp.protocol.PlaybackStatus
import dev.trashpanda.ytmp.protocol.QueueItem
import dev.trashpanda.ytmp.protocol.QueueItemOrigin
import dev.trashpanda.ytmp.protocol.QueueItemResult
import dev.trashpanda.ytmp.protocol.QueuePosition
import dev.trashpanda.ytmp.protocol.ROOM_CODE
import dev.trashpanda.ytmp.protocol.RejectReason
import dev.trashpanda.ytmp.protocol.RepeatMode
import dev.trashpanda.ytmp.protocol.RoleTemplate
import dev.trashpanda.ytmp.protocol.RoomClone
import dev.trashpanda.ytmp.protocol.RoomInfo
import dev.trashpanda.ytmp.protocol.RoomSettings
import dev.trashpanda.ytmp.protocol.RoomState
import dev.trashpanda.ytmp.protocol.RoomVisibility
import dev.trashpanda.ytmp.protocol.ServerMessage
import dev.trashpanda.ytmp.protocol.SkipVotes
import dev.trashpanda.ytmp.protocol.SourceBlock
import dev.trashpanda.ytmp.protocol.Song
import dev.trashpanda.ytmp.protocol.isEpisodeSpeed
import java.net.URLEncoder
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import org.slf4j.LoggerFactory

/**
 * One room: participants, the queue, the history and the playback clock.
 *
 * All state changes happen under [mutex], and every change is broadcast as an [Event] with
 * an increasing sequence number. The host is the only one that decides what plays; clients
 * only follow [PlaybackStatus].
 *
 * The room is where everything meets: who's here, what plays and what comes next. Parts that
 * stand on their own have their own file, used with the room locked: [Member], [RoomRoles]
 * (permissions and ranking), [FairOrder], [QueueLimits], [SkipVote], [PlaybackClock] and
 * [StartTogether], [RoomOutputs] (speakers and TVs) and [Autoplay].
 */
class Room(
    code: String,
    name: String,
    ownerToken: String,
    visibility: RoomVisibility,
    private val streams: StreamResolver,
    private val scope: CoroutineScope,
    /** The account that owns the room: it is the owner on any device. */
    ownerAccount: String? = null,
    /** The roles the room starts with (the creator's template, or the defaults). */
    template: RoleTemplate = DefaultRoles.template,
    /** Similar songs, for Start radio and the autoplay queue. Null: no radio. */
    private val radio: OptionsRadio? = null,
    /**
     * The same room on all the owner's hosts (docs/features/rooms/room-sync.md): only rooms with an
     * owner account have one.
     */
    syncId: String? = ownerAccount?.let { Ids.token() },
    /** Goes up every time the room moves to another host; the highest one is the real room. */
    epoch: Int = 0,
    /** Called when the room's [info] changes, e.g. it was made public. */
    private val onInfoChanged: () -> Unit = {},
    /**
     * The room got an owner with another account (or none): it's no longer the old owner's
     * room on their other devices ([oldSyncId]). Called with the room locked, must not block.
     */
    private val onOwnerChanged: (oldAccount: String?, oldSyncId: String?) -> Unit = { _, _ -> },
    /** Where people are in podcast episodes, on their accounts: to resume them in any room. Null: only this room's own. */
    private val bookmarks: EpisodeBookmarks? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : OutputRoom {
    /** Proves the owner (given to whoever created the room, and to a new owner). Changes when the owner does. */
    @Volatile
    var ownerToken: String = ownerToken
        private set

    @Volatile
    var ownerAccount: String? = ownerAccount
        private set

    @Volatile
    var syncId: String? = syncId
        private set

    @Volatile
    var epoch: Int = epoch
        private set

    @Volatile
    var visibility: RoomVisibility = visibility
        private set

    @Volatile
    var name: String = name
        private set

    val info: RoomInfo get() = RoomInfo(code, name, visibility, hasPassword = passwordHash != null)

    /** When the room was last used, for sorting room lists: now while someone is connected, otherwise [lastActive]. */
    suspend fun lastUsed(): Long = mutex.withLock {
        if (members.values.any { it.online && !it.screen }) clock() else lastActive
    }

    /** [info] with what the room sounds like ([RoomSummaries]), for room lists. */
    suspend fun listing(genreOf: (Song) -> String? = { null }): RoomInfo = mutex.withLock {
        info.copy(summary = RoomSummaries.of(history, current, queue, wantPlaying, genreOf))
    }

    /** The room's code; it can change ([Command.SetRoomCode]). */
    @Volatile
    override var code: String = code
        private set

    /** Codes the room had before, newest first: they still lead to it ([RoomManager.get]). */
    @Volatile
    var formerCodes: List<String> = emptyList()
        private set

    /**
     * Takes the new code for the room where it lives (its [RoomManager]), or throws
     * [RoomCodeTaken]. Null: the code can't change (a room on its own, in tests).
     */
    internal var claimCode: ((String) -> Unit)? = null

    /** Joining needs this password (hashed, see [RoomPasswords]); null: none. */
    @Volatile
    private var passwordHash: String? = null

    private val mutex = Mutex()
    private val members = LinkedHashMap<String, Member>()
    private val queue = ArrayList<QueueItem>()
    private val history = ArrayList<QueueItem>()
    /** How the room's radio is made (Start radio and the *Radio from* chips set it). */
    private var radioOptions = RadioOptions()

    /** Songs of a history that Start radio cleared, before [history]: for [recentSongIds]. */
    private var cleared = emptyList<String>()
    private var seq = 0L

    private val autoplay = Autoplay(clock) { withGenre(it) }

    /** Where podcast episodes were left off (song ID -> ms), to resume them. Oldest first. */
    private val episodePositions = LinkedHashMap<String, Long>()

    private var repeat = RepeatMode.OFF

    /** The first song (item id) of the run of queue songs playing now: what repeat queue plays again. */
    private var runStart: String? = null

    /** The speed podcast episodes play at ([Command.SetSpeed]); music always plays at 1. */
    private var episodeSpeed = 1.0
    /** The speed each podcast was last played at (podcast ID -> speed): its next episodes start at it. */
    private val podcastSpeeds = LinkedHashMap<String, Double>()

    private val skipVote = SkipVote()
    private val limits = QueueLimits(clock)
    /** When wrong passwords were tried lately, and until when no more are tried. */
    private val passwordFailures = ArrayList<Long>()
    private var passwordLockedUntil = 0L

    private val roles: RoomRoles
    @Volatile
    private var settings: RoomSettings
    private val bans = ArrayList<Ban>()

    /** People from the room this one is a clone of, until they come ([Migrant]). */
    private val migrants = ArrayList<Migrant>()

    /** An invite to another room (see [Command.SendMigration]). */
    private var migration: MigrationOffer? = null

    /** Nobody who runs the room has been here for a while (see [checkAdminless]). */
    private var adminless = false

    /** YouTube's bot check stops songs that aren't saved ([RoomState.sourceBlock]), or null. */
    private var sourceBlock: SourceBlock? = null
    /** The song YouTube refused: asked for again at [SourceBlock.retryAtMs]; getting it ends the block. */
    private var blockedSong: String? = null
    /** The music was playing when the block came (or someone pressed play since): it plays once it's over. */
    private var resumeAfterBlock = false
    private var unblockJob: Job? = null
    /** YouTube's bot check stopped a player's own lookup of the starting song: until then. Null: none said so. */
    private var playersBlockedUntil: Long? = null
    /** Who said so: speakers near their device get the audio from it, so they don't have the song either. */
    private val blockedPlayers = HashSet<String>()
    /** Songs skipped in a row for not being saved ([SourceBlock.savedOnly]). */
    private var skippedUnsaved = 0
    private var adminSeenAt = clock()

    /** Never deleted for being empty. */
    val alwaysOn: Boolean get() = settings.alwaysOn

    init {
        val start = Permissions.sanitize(template)
        roles = RoomRoles(start.roles)
        settings = start.settings
    }

    private var current: QueueItem? = null
    private var streamUrl: String? = null
    private var currentStartedAt = 0L

    /** The user wants music to play. It actually plays once the stream is resolved. */
    private var wantPlaying = false

    /** When each participant last changed something (a command that worked), for [changedByOthers]. */
    private val changedAt = HashMap<String, Long>()
    private val playback = PlaybackClock(clock)
    /**
     * A new song waits for the players to load it ([Command.PlayerReady], [outputReady]), so
     * nobody misses its start; then everyone starts it together. For everyone at most
     * [RoomSettings.startWaitSeconds]; for the first one as long as it takes.
     */
    private val startGate = StartTogether(clock)

    private val outputs = RoomOutputs()
    private val changeListeners = CopyOnWriteArrayList<() -> Unit>()

    private var resolveJob: Job? = null
    /** The song after this one whose stream was looked up ahead of time (see [warmUpNext]). */
    private var warmedUp: String? = null
    /** A warm-up waits for the change at hand to finish (see [warmUpNext]). */
    private var warmUpPending = false
    private var endJob: Job? = null
    /** Pauses the music when nothing plays it any more (see [pauseWhenNobodyHears]). */
    private var emptyJob: Job? = null

    /** Songs in a row that couldn't load; after [MAX_FAILED_IN_A_ROW] the room pauses (likely no internet). */
    private var failedInARow = 0
    /** Songs in a row that no player could play (see [playersFailed]). */
    private var playersFailedInARow = 0

    /** Called (with the room locked, so it must not block) when a song finished playing. */
    @Volatile
    var onPlayFinished: ((FinishedPlay) -> Unit)? = null

    /** Called (with the room locked, so it must not block) when a song starts, before its stream is looked up. */
    @Volatile
    var onSongStarted: ((Song) -> Unit)? = null

    /** A song's genre when the host knows it ([RoomHooks.genreOf]). */
    @Volatile
    var genreOf: (Song) -> String? = { null }

    /** [song] with its genre, when it has none yet and the host knows it now. */
    private fun withGenre(song: Song): Song =
        if (song.genre != null) song else runCatching { genreOf(song) }.getOrNull()?.let { song.copy(genre = it) } ?: song

    /** Last time someone was connected. Used to delete empty rooms. */
    @Volatile
    var lastActive: Long = clock()
        private set

    /** The room wants music to play (it may still be loading the stream). */
    @Volatile
    var isPlaying: Boolean = false
        private set

    /**
     * Adds a participant. [local] means the connection comes from the hosting device itself;
     * a private (solo) room only lets in local connections and its owner (by owner token or
     * account, e.g. on a server). [account] is set when the
     * participant proved an account; it then shows on them, and the room's account owner
     * is recognised on any device.
     */
    suspend fun join(hello: ClientMessage.Hello, outbox: Outbox, local: Boolean = true, account: AccountIdentity? = null): String? = mutex.withLock {
        val isOwner = hello.ownerToken == ownerToken || (account != null && account.id == ownerAccount)
        // A party screen someone here linked (see [addScreen]): it may watch a solo room too.
        val screen = members.values.firstOrNull { it.screen && it.token == hello.guestToken }
        if (visibility == RoomVisibility.PRIVATE && !local && !isOwner && screen == null) {
            outbox.send(ServerMessage.Rejected(RejectReason.PRIVATE_ROOM))
            return null
        }
        if (hello.protocolVersion != PROTOCOL_VERSION) {
            outbox.send(ServerMessage.Rejected(RejectReason.VERSION_MISMATCH))
            return null
        }
        val name = hello.guestName.trim()
        if (name.isEmpty() || name.length > MAX_NAME_LENGTH) {
            outbox.send(ServerMessage.Rejected(RejectReason.INVALID_NAME))
            return null
        }

        val banned = bans.any { (account != null && it.info.accountId == account.id) || (it.guestToken != null && it.guestToken == hello.guestToken) }
        if (banned && !isOwner) {
            outbox.send(ServerMessage.Rejected(RejectReason.BANNED))
            return null
        }
        val returning = members.values.firstOrNull { it.token == hello.guestToken }
        // Moved here from the room this is a clone of: their role (and id, so their songs are theirs) comes along.
        val migrant = if (returning == null) hello.migrationKey?.let { key -> Ids.sha256(key).let { tag -> migrants.firstOrNull { it.tag == tag } } } else null
        // The password: not for the owner, people already here, the hosting device, or people moved here.
        val hash = passwordHash
        if (hash != null && returning == null && migrant == null && !isOwner && !local) {
            val password = hello.password
            val now = clock()
            // Guessing: after a few wrong passwords nobody new tries one for a while (people who know it are inside already).
            if (password != null && now < passwordLockedUntil) {
                outbox.send(ServerMessage.Rejected(RejectReason.TOO_MANY_ATTEMPTS))
                return null
            }
            if (password == null || !RoomPasswords.verify(password, hash)) {
                if (password != null) {
                    passwordFailures.removeAll { now - it > PASSWORD_WINDOW_MS }
                    passwordFailures += now
                    if (passwordFailures.size >= PASSWORD_MAX_FAILURES) {
                        passwordLockedUntil = now + PASSWORD_LOCK_MS
                        passwordFailures.clear()
                    }
                }
                outbox.send(ServerMessage.Rejected(if (password == null) RejectReason.PASSWORD_REQUIRED else RejectReason.WRONG_PASSWORD))
                return null
            }
        }
        if (migrant != null) migrants.remove(migrant)
        val member = returning ?: Member(
            id = migrant?.id?.takeIf { it.isNotBlank() && it !in members } ?: Ids.short(),
            token = Ids.token(),
            name = name,
            isOwner = isOwner,
            outbox = null,
            roleId = when {
                isOwner -> roles.top.id
                migrant != null && roles.has(migrant.roleId) -> migrant.roleId
                account != null -> settings.defaultAccountRole
                else -> settings.defaultGuestRole
            },
            allow = migrant?.allow?.toSet().orEmpty(),
            deny = migrant?.deny?.toSet().orEmpty(),
            joinedAt = clock(),
        ).also { members[it.id] = it }

        member.outbox?.takeIf { it !== outbox }?.send(ServerMessage.Rejected(RejectReason.REPLACED))
        member.outbox = outbox
        if (!member.screen) member.name = account?.displayName ?: name
        member.accountId = account?.id.takeUnless { member.screen }
        hello.device?.trim()?.take(MAX_NAME_LENGTH)?.let { member.device = it }
        member.accountToken = hello.accountToken.takeIf { account != null }
        member.hideFromHistory = hello.hideFromHistory || account?.hideFromHistory == true
        // Logging in later (same guest token, now with the owner's account) makes you the owner.
        member.isOwner = (member.isOwner || isOwner) && !member.screen
        member.offlineSince = null
        lastActive = clock()

        outbox.send(ServerMessage.Welcome(member.id, member.token, seq, snapshot(), accountId = account?.id, migrationKey = member.migrationKey))
        emit(if (returning == null) Event.ParticipantJoined(member.toParticipant()) else Event.ParticipantUpdated(member.toParticipant()))
        if (adminless && roles.isAdmin(member)) {
            adminless = false
            adminSeenAt = clock()
            emit(Event.AdminlessChanged(false))
        }
        updateSkipVotes()
        member.id
    }

    /**
     * Adds a second connection for a participant who is already here (see
     * [ClientMessage.Attach]). It gets everything the participant gets, but doesn't make
     * them online or replace their connection. Returns the participant's id. [accountsOnly]:
     * only for participants who joined with an account.
     */
    suspend fun attach(message: ClientMessage.Attach, outbox: Outbox, local: Boolean = true, accountsOnly: Boolean = false): String? = mutex.withLock {
        if (message.protocolVersion != PROTOCOL_VERSION) {
            outbox.send(ServerMessage.Rejected(RejectReason.VERSION_MISMATCH))
            return null
        }
        val member = members.values.firstOrNull { it.token == message.guestToken }
        if (member == null) {
            // Not (or no longer) in the room, e.g. kicked or removed after being away.
            outbox.send(ServerMessage.Rejected(RejectReason.KICKED))
            return null
        }
        if (visibility == RoomVisibility.PRIVATE && !local && !member.isOwner) {
            outbox.send(ServerMessage.Rejected(RejectReason.PRIVATE_ROOM))
            return null
        }
        if (accountsOnly && member.accountId == null) {
            outbox.send(ServerMessage.Rejected(RejectReason.ACCOUNT_REQUIRED))
            return null
        }
        member.attached += outbox
        outbox.send(ServerMessage.Welcome(member.id, member.token, seq, snapshot(), accountId = member.accountId, migrationKey = member.migrationKey))
        member.id
    }

    /**
     * Someone here ([byGuestToken]) shows the room on a TV: a party screen participant, which
     * only watches (no role). Returns the guest token it joins with, or null when [byGuestToken]
     * isn't anyone here or the room has [MAX_SCREENS] already.
     */
    suspend fun addScreen(byGuestToken: String): String? = mutex.withLock {
        val by = members.values.firstOrNull { it.token == byGuestToken && !it.screen } ?: return@withLock null
        if (members.values.count { it.screen } >= MAX_SCREENS) return@withLock null
        val screen = newScreen(SCREEN_NAME, plays = false)
        emit(Event.Notice("${by.name} shows the room on a TV"))
        log.info("Room {}: {} linked a party screen", code, by.name)
        screen.token
    }

    /**
     * Someone here ([byGuestToken]) shows the room on a TV on their own network, with the app
     * (a Chromecast the host can't reach): a party screen named [name] that plays the music
     * too, like their own device, so they need *play on their own device*. Returns its guest
     * token, or why not.
     */
    suspend fun addPlayingScreen(byGuestToken: String, name: String): Result<String> = mutex.withLock {
        val by = members.values.firstOrNull { it.token == byGuestToken && !it.screen }
            ?: return@withLock Result.failure(ScreenRefused(ErrorInfo(ErrorCode.NOT_FOUND, "You're not in this room")))
        need(by, Permission.LISTEN_LOCALLY)?.let { return@withLock Result.failure(ScreenRefused(it)) }
        if (members.values.count { it.screen } >= MAX_SCREENS) return@withLock Result.failure(ScreenRefused(invalid("This room can't show on another screen")))
        val screen = newScreen(name.trim().ifEmpty { SCREEN_NAME }, plays = true)
        emit(Event.Notice("${by.name} shows the room on ${screen.name}"))
        log.info("Room {}: {} shows the party screen on their own TV", code, by.name)
        Result.success(screen.token)
    }

    /** The party screen with [screenToken] goes (its TV stopped showing it). False if there's none. */
    suspend fun removeScreen(screenToken: String): Boolean = mutex.withLock {
        val screen = members.values.firstOrNull { it.screen && it.token == screenToken } ?: return@withLock false
        outputs.screens.entries.removeIf { it.value == screen.id }
        dropScreen(screen)
        true
    }

    /** A party screen participant; [plays]: its page plays the music too (a Chromecast output). */
    private fun newScreen(name: String, plays: Boolean): Member {
        val screen = Member(
            id = Ids.short(), token = Ids.token(), name = name.take(MAX_NAME_LENGTH), isOwner = false, outbox = null, roleId = "",
            offlineSince = clock(), joinedAt = clock(), screen = true,
            allow = if (plays) setOf(Permission.LISTEN_LOCALLY) else emptySet(),
        )
        members[screen.id] = screen
        emit(Event.ParticipantJoined(screen.toParticipant()))
        return screen
    }

    /** An output stops showing the party screen: its screen participant goes. */
    private fun dropScreenOutput(outputId: String) {
        val screen = outputs.screens.remove(outputId)?.let(members::get) ?: return
        dropScreen(screen)
    }

    private fun dropScreen(screen: Member) {
        members.remove(screen.id)
        screen.disconnectAll(RejectReason.KICKED)
        emit(Event.ParticipantLeft(screen.id))
    }

    /** [guestToken] is a party screen's: it may join without an account. */
    /** For the server admin's list of rooms: who's here and what plays. */
    suspend fun adminInfo(): AdminRoomInfo = mutex.withLock {
        val people = members.values.filter { !it.screen }
        AdminRoomInfo(
            code = code,
            name = name,
            visibility = visibility,
            owner = ownerAccount,
            online = people.count { it.online },
            members = people.size,
            playing = isPlaying,
            current = current?.song?.title,
            queued = queue.size,
            alwaysOn = alwaysOn,
            lastActive = lastActive,
        )
    }

    suspend fun isScreen(guestToken: String?): Boolean = mutex.withLock {
        guestToken != null && members.values.any { it.screen && it.token == guestToken }
    }

    /** The name of participant [participantId], for the log; null when not (or no longer) here. */
    suspend fun participantName(participantId: String): String? = mutex.withLock { members[participantId]?.name }

    suspend fun disconnect(participantId: String, outbox: Outbox) = mutex.withLock {
        val member = members[participantId] ?: return@withLock
        if (!member.attached.remove(outbox)) {
            if (member.outbox !== outbox) return@withLock
            member.outbox = null
        }
        lastActive = clock()
        // Still connected another way (the app's player while its page is frozen): still here.
        if (member.online) return@withLock
        member.offlineSince = clock()
        emit(Event.ParticipantUpdated(member.toParticipant()))
        if (member.listening || member.speakers.isNotEmpty()) holdPlayer(member) else pauseWhenNobodyHears(GONE_PAUSE_MS)
        updateSkipVotes()
    }

    /**
     * [member]'s device played the music and its connection dropped: it still counts as playing
     * for [GONE_PAUSE_MS], so a short network drop or a reload doesn't pause the music. Back by
     * then and saying it plays (Command.SetListening, SetSpeakers), it's kept; otherwise it's
     * forgotten then, and the music pauses if nothing else plays it. Called with [mutex] held.
     */
    private fun holdPlayer(member: Member) {
        val until = clock() + GONE_PAUSE_MS
        member.heldUntil = until
        scope.launch {
            delay(GONE_PAUSE_MS)
            mutex.withLock {
                // Said it plays again, or dropped again later (that hold decides).
                if (member.heldUntil != until) return@withLock
                member.heldUntil = null
                member.listening = false
                member.speakers = emptyList()
                if (members[member.id] === member) emit(Event.ParticipantUpdated(member.toParticipant()))
                pauseWhenNobodyHears(0)
            }
        }
    }

    /**
     * Something plays the room's music: a device with "Play here" on, speakers near someone's
     * phone (also while its connection is briefly gone, see [holdPlayer]), or a speaker or TV.
     */
    private fun heard() = members.values.any { (it.online || it.heldUntil != null) && (it.listening || it.speakers.isNotEmpty()) } ||
        outputs.active.isNotEmpty()

    /**
     * The last device or speaker playing the music went: the music pauses after [afterMs] (0
     * when it was switched off on purpose; a while when a device disconnected, since a reload or
     * a short network drop isn't leaving). Called with [mutex] held.
     */
    private fun pauseWhenNobodyHears(afterMs: Long) {
        emptyJob?.cancel()
        if (!wantPlaying || heard()) return
        emptyJob = scope.launch {
            delay(afterMs)
            mutex.withLock {
                if (wantPlaying && !heard()) {
                    log.info("Room {}: nothing plays the music any more, pausing", code)
                    pausePlayback()
                    emit(Event.Notice("Nothing is playing the music any more, so it paused"))
                }
            }
        }
    }

    /** Handles a message from [from], one of [participantId]'s connections (by default their main one). */
    suspend fun handle(participantId: String, message: ClientMessage, from: Outbox? = null) {
        mutex.withLock {
            val member = members[participantId] ?: return@withLock
            val outbox = from ?: member.outbox ?: return@withLock
            // A replaced or dropped connection can't act anymore.
            if (outbox !== member.outbox && outbox !in member.attached) return@withLock
            when (message) {
                is ClientMessage.Ping -> outbox.send(ServerMessage.Pong(message.clientTime, clock()))
                is ClientMessage.RequestSnapshot -> outbox.send(ServerMessage.Snapshot(seq, snapshot()))
                is ClientMessage.CommandMessage -> {
                    val before = Before(wantPlaying, current?.itemId, current?.song?.title, playback.rate, outputs.active.keys.toSet())
                    val error = runCatching { execute(member, message.command) }
                        .fold({ it }, { e -> if (e is CancellationException) throw e else ErrorInfo(ErrorCode.INVALID, e.message ?: "error") })
                    // Who's here, their permissions or the settings may have changed what a vote needs.
                    updateSkipVotes()
                    if (error == null) {
                        changedAt[member.id] = clock()
                        announce(member, message.command, before)
                    }
                    outbox.send(ServerMessage.Result(message.id, error))
                }
                is ClientMessage.Hello, is ClientMessage.Attach -> Unit
            }
        }
    }

    /** Removes participants that have been offline for too long. Returns true if nobody is left online. */
    suspend fun cleanup(offlineTimeoutMs: Long): Boolean = mutex.withLock {
        val now = clock()
        val expired = members.values.filter { it.offlineSince?.let { since -> now - since > offlineTimeoutMs } == true }
        for (member in expired) {
            members.remove(member.id)
            member.dropAttached(RejectReason.KICKED)
            emit(Event.ParticipantLeft(member.id))
        }
        members.values.none { it.online }
    }

    /** Pauses playback, e.g. when the phone stops hosting. */
    suspend fun pause() = mutex.withLock { pausePlayback() }

    /** Everything needed to bring this room back after a restart. */
    suspend fun save(): SavedRoom = mutex.withLock {
        SavedRoom(
            code = code,
            formerCodes = formerCodes,
            name = name,
            ownerToken = ownerToken,
            visibility = visibility,
            members = members.values.map { SavedMember(it.id, it.token, it.name, it.isOwner, it.accountId, it.roleId, it.allow.sorted(), it.deny.sorted(), it.joinedAt, it.screen) },
            queue = queue.toList(),
            history = history.takeLast(SAVED_HISTORY),
            current = current,
            positionMs = position(),
            // Someone connected right now counts as activity, so the room isn't deleted as stale on restore.
            lastActive = if (members.values.any { it.online }) clock() else lastActive,
            ownerAccount = ownerAccount,
            roles = roles.all,
            settings = settings,
            bans = bans.map { SavedBan(it.info, it.guestToken) },
            autoplay = autoplay.items.toList(),
            autoplaySeed = autoplay.seed,
            radioOptions = radioOptions,
            knownPermissions = Permission.entries,
            episodePositions = episodePositions.toMap(),
            syncId = syncId,
            epoch = epoch,
            savedAt = clock(),
            playing = wantPlaying && current != null,
            migrants = migrants.toList(),
            migration = migration,
            passwordHash = passwordHash,
            repeat = repeat,
            runStart = runStart,
            episodeSpeed = episodeSpeed,
            podcastSpeeds = podcastSpeeds.toMap(),
        )
    }

    /**
     * The room moved to another of the owner's hosts: everyone here is sent there ([url], if
     * known). Call before closing it.
     */
    suspend fun movedAway(url: String?) = mutex.withLock {
        for (member in members.values) member.disconnectAll(RejectReason.ROOM_MOVED, movedTo = url)
    }

    /** Fills a new room from [saved]. Everyone starts offline and playback starts paused. */
    private fun restore(saved: SavedRoom) {
        val now = clock()
        if (saved.roles != null && saved.settings != null) {
            val upgraded = Permissions.upgrade(saved.roles, saved.knownPermissions?.toSet() ?: Permissions.BEFORE_RADIO)
            val restored = Permissions.sanitize(RoleTemplate(upgraded, saved.settings))
            roles.replaceAll(restored.roles)
            settings = restored.settings.copy(openElsewhere = saved.settings.openElsewhere, alwaysOn = saved.settings.alwaysOn)
        }
        migrants += saved.migrants
        migration = saved.migration
        formerCodes = saved.formerCodes.filter { it != code }.distinct().take(MAX_FORMER_CODES)
        passwordHash = saved.passwordHash
        repeat = saved.repeat
        runStart = saved.runStart
        episodeSpeed = saved.episodeSpeed.takeIf { isEpisodeSpeed(it) } ?: 1.0
        saved.podcastSpeeds.filterValues(::isEpisodeSpeed).forEach { (id, speed) -> podcastSpeeds[id] = speed }
        for (b in saved.bans) bans += Ban(b.info, b.guestToken)
        autoplay.items += saved.autoplay
        autoplay.seed = saved.autoplaySeed
        radioOptions = saved.radioOptions
        episodePositions += saved.episodePositions
        for (m in saved.members) {
            val roleId = m.roleId?.takeIf { roles.has(it) || m.screen }
                ?: if (m.isOwner) roles.top.id else if (m.accountId != null) settings.defaultAccountRole else settings.defaultGuestRole
            members[m.id] = Member(
                m.id, m.token, m.name, m.isOwner, outbox = null, roleId = roleId, accountId = m.accountId,
                offlineSince = now, allow = m.allow.toSet(), deny = m.deny.toSet(), joinedAt = m.joinedAt, screen = m.screen,
            )
        }
        queue += saved.queue
        history += saved.history
        // The stream URL has probably expired; it is resolved again when someone presses play.
        current = saved.current
        currentStartedAt = now
        playback.set(saved.positionMs)
        playback.setRate(speedOf(current), moving = false)
        lastActive = saved.lastActive
    }

    fun close() {
        emptyJob?.cancel()
        autoplay.job?.cancel()
        resolveJob?.cancel()
        endJob?.cancel()
        changeListeners.clear()
    }

    // --- outputs ----------------------------------------------------------------------

    /** Called by the host when it finds or loses speakers. */
    suspend fun setAvailableOutputs(devices: List<OutputDevice>) = mutex.withLock {
        for (gone in outputs.setAvailable(devices)) dropScreenOutput(gone)
        emit(Event.OutputsChanged(outputs.infos()))
    }

    /** Called by an output driver with the volume the device actually has. */
    override suspend fun reportOutputVolume(outputId: String, volume: Double): Unit = mutex.withLock {
        if (outputId in outputs.active && outputs.active[outputId] != volume) {
            outputs.active[outputId] = volume
            emit(Event.OutputsChanged(outputs.infos()))
        }
    }

    /**
     * A speaker or TV started playing something else (another app, like Spotify, took it):
     * the room lets go of it instead of taking it back at the next song.
     */
    override suspend fun outputTakenOver(outputId: String): Unit = mutex.withLock {
        if (outputId !in outputs.active) return@withLock
        outputs.active.remove(outputId)
        dropScreenOutput(outputId)
        val name = outputs.device(outputId)?.name ?: "A speaker"
        log.info("Room {}: {} plays something else now, letting go of it", code, name)
        emit(Event.OutputsChanged(outputs.infos()))
        emit(Event.Notice("$name is playing something else now, so this room stopped playing there"))
        pauseWhenNobodyHears(0)
    }

    /** Tells everyone in the room about a problem, e.g. a speaker that couldn't play a song. */
    override suspend fun notice(message: String): Unit = mutex.withLock { emit(Event.Notice(message)) }

    /** [listener] is called (on any thread, without waiting) after every change. Read [view] to see what changed. */
    override fun addChangeListener(listener: () -> Unit) {
        changeListeners += listener
    }

    override suspend fun view(): RoomView = mutex.withLock {
        RoomView(
            current = current.takeIf { streamUrl != null },
            streamUrl = streamUrl,
            playing = playingNow(),
            positionMs = position(),
            hostTimeMs = clock(),
            starting = startGate.waiting,
            speed = playback.rate,
            activeOutputs = LinkedHashMap(outputs.active),
            screens = outputs.screens.mapNotNull { (output, id) -> members[id]?.let { output to it.token } }.toMap(),
            previous = history.lastOrNull(),
            // Speakers move on to the next song by themselves (and the room follows them). With
            // repeat one, or repeat queue at the end of the queue, the room decides what comes next.
            next = when {
                repeat == RepeatMode.ONE -> null
                queue.isNotEmpty() -> queue.first()
                repeat == RepeatMode.QUEUE -> null
                else -> autoplay.items.firstOrNull()
            },
        )
    }

    /**
     * A speaker skipped by itself (its own buttons, its app, or Google Home): follow it. Only
     * if [fromItemId] is still the current song, so a skip isn't done twice. A speaker moving
     * on at the very end of a song counts as the song having played.
     */
    override suspend fun outputReady(outputId: String, itemId: String): Unit = mutex.withLock { ready(itemId, "o:$outputId") }

    override suspend fun outputSkipped(fromItemId: String, forward: Boolean): Unit = mutex.withLock {
        val item = current ?: return@withLock
        if (item.itemId != fromItemId) return@withLock
        if (forward) {
            val ended = item.song.durationMs > 0 && position() >= item.song.durationMs - END_GRACE_MS
            retireCurrent(if (ended) QueueItemResult.PLAYED else QueueItemResult.SKIPPED)
            playNextFromQueue()
        } else {
            history.lastOrNull()?.let { jumpTo(it.itemId) }
        }
    }

    /** The room just before a command, to tell what it changed ([announce]). */
    private data class Before(val playing: Boolean, val itemId: String?, val title: String?, val rate: Double, val outputs: Set<String>)

    /**
     * In a party room, tells the others who paused, skipped, seeked or played something else
     * (docs/features/playback-and-outputs.md): the music changed for them too. Not the one who
     * did it, nor when everyone else is on their account.
     */
    private fun announce(member: Member, command: Command, before: Before) {
        if (visibility == RoomVisibility.PRIVATE) return
        val others = members.values.filter { it.id != member.id && it.online && !it.screen }
        if (others.isEmpty() || (member.accountId != null && others.all { it.accountId == member.accountId })) return
        val who = member.name
        val message = when (command) {
            Command.Pause -> if (before.playing && !wantPlaying) "$who paused" else null
            // A vote that's not enough yet changes nothing; one that is, isn't theirs alone.
            is Command.Skip -> if (current?.itemId != before.itemId && can(member, Permission.SKIP)) "$who skipped “${before.title}”" else null
            Command.Previous -> "$who went back"
            Command.ClearRoom -> if (before.itemId != null && current == null) "$who cleared the room" else null
            Command.UndoClearRoom -> if (current != null && before.itemId == null) "$who put the room back" else null
            is Command.Seek -> "$who jumped to ${minutes(command.positionMs)}"
            is Command.JumpTo, is Command.PlayNow -> current?.takeIf { it.itemId != before.itemId }?.let { "$who is playing “${it.song.title}” now" }
            is Command.StartRadio -> "$who started a radio"
            is Command.SetSpeed -> if (playback.rate != before.rate) "$who set the speed to ${"%.2f".format(java.util.Locale.ROOT, command.speed).trimEnd('0').trimEnd('.')}×" else null
            is Command.SetOutput -> if (!command.active && command.outputId in before.outputs) "$who stopped the music on ${outputs.device(command.outputId)?.name ?: "a speaker"}" else null
            else -> null
        } ?: return
        emit(Event.Notice(message, notFor = member.id))
    }

    private fun minutes(ms: Long): String {
        val s = ms / 1000
        return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
    }

    // --- commands ---------------------------------------------------------------------

    /** Runs a command. Returns an error, or null on success. Called with [mutex] held. */
    private fun execute(member: Member, command: Command): ErrorInfo? {
        when (command) {
            is Command.AddSongs -> {
                need(member, Permission.ADD_SONGS)?.let { return it }
                if (command.songs.isEmpty()) return invalid("No songs")
                val (songs, leftOut) = withinLimits(member, command.songs, countPerPerson = true)
                if (songs.isEmpty()) return leftOut
                autoplay.dismissed = false
                val items = songs.map { newItem(it, member) }
                if (command.position == QueuePosition.AUTOPLAY) {
                    autoplay.addFirst(items)
                    emit(autoplay.changed())
                    startIfIdle()
                    return leftOut
                }
                // Fair order: each song in the next round where they have none yet ("play next"
                // too, unless they may reorder the queue anyway).
                if (settings.fairOrder && (command.position == QueuePosition.END || !can(member, Permission.REORDER))) {
                    for (item in items) queue.add(FairOrder.indexFor(member.id, queue, current), item)
                    if (items.size == 1) emit(Event.QueueItemsAdded(items, queue.indexOf(items[0]))) else emit(Event.QueueReplaced(queue.toList()))
                } else {
                    val index = if (command.position == QueuePosition.NEXT) 0 else queue.size
                    queue.addAll(index, items)
                    emit(Event.QueueItemsAdded(items, index))
                }
                if (current == null) {
                    wantPlaying = true
                    playNextFromQueue()
                }
                return leftOut
            }
            is Command.RestoreSongs -> {
                need(member, Permission.ADD_SONGS)?.let { return it }
                if (command.songs.isEmpty()) return invalid("No songs")
                // Songs that were here a moment ago: not counted against what one person may add.
                val (songs, leftOut) = withinLimits(member, command.songs, countPerPerson = false)
                if (songs.isEmpty()) return leftOut
                autoplay.dismissed = false
                val items = songs.map { newItem(it, member) }
                val index = command.index.coerceIn(0, queue.size)
                queue.addAll(index, items)
                emit(Event.QueueItemsAdded(items, index))
                if (current == null) {
                    wantPlaying = true
                    playNextFromQueue()
                }
                return leftOut
            }
            is Command.PlayNow -> {
                need(member, Permission.PLAY_NOW)?.let { return it }
                val (songs, leftOut) = withinLimits(member, listOf(command.song), countPerPerson = false)
                if (songs.isEmpty()) return leftOut
                autoplay.dismissed = false
                retireCurrent(QueueItemResult.SKIPPED)
                wantPlaying = true
                setCurrent(newItem(command.song, member))
            }
            Command.ShuffleQueue -> {
                need(member, Permission.REORDER)?.let { return it }
                if (queue.size < 2) return null
                replaceQueue(FairOrder.shuffled(queue, current, settings.fairOrder))
            }
            Command.ShuffleAutoplay -> {
                need(member, Permission.AUTOPLAY_FROM_HERE)?.let { return it }
                if (autoplay.items.size < 2) return null
                autoplay.items.shuffle()
                emit(autoplay.changed())
            }
            is Command.SetRepeat -> {
                need(member, Permission.REPEAT)?.let { return it }
                if (repeat != command.mode) {
                    repeat = command.mode
                    emit(Event.RepeatChanged(repeat))
                }
            }
            is Command.VoteSkip -> {
                need(member, Permission.VOTE_SKIP)?.let { return it }
                return vote(member, command.on)
            }
            is Command.RemoveQueueItem -> {
                // The current song: it stops, and doesn't stay in the history.
                val playing = current
                if (playing != null && playing.itemId == command.itemId) {
                    need(member, if (playing.addedBy == member.id) Permission.REMOVE_OWN else Permission.REMOVE_OTHERS)?.let { return it }
                    retireCurrent(QueueItemResult.SKIPPED)
                    history.removeLastOrNull()?.let { emit(Event.HistoryItemRemoved(it.itemId)) }
                    playNextFromQueue()
                    return null
                }
                // Any other item: upcoming, played or autoplay.
                val (list, item) = find(command.itemId) ?: return notFound()
                need(member, if (item.addedBy == member.id) Permission.REMOVE_OWN else Permission.REMOVE_OTHERS)?.let { return it }
                when (list) {
                    ItemList.QUEUE -> {
                        queue.remove(item)
                        emit(Event.QueueItemRemoved(command.itemId))
                        refillAutoplay()
                    }
                    ItemList.HISTORY -> {
                        history.remove(item)
                        emit(Event.HistoryItemRemoved(command.itemId))
                    }
                    ItemList.AUTOPLAY -> {
                        autoplay.items.remove(item)
                        emit(autoplay.changed())
                        refillAutoplay()
                    }
                }
            }
            is Command.RemoveItems -> return removeItems(member, command.itemIds)
            Command.ClearHistory -> return clearHistory(member)
            Command.UndoRemoveItems -> return undoRemoveItems(member)
            is Command.MoveItem -> return moveItem(member, command)
            is Command.MoveToAutoplay -> {
                need(member, Permission.REORDER)?.let { return it }
                val from = queue.indexOfFirst { it.itemId == command.itemId }
                if (from < 0) return notFound()
                val moved = queue.subList(from, queue.size).toList()
                queue.subList(from, queue.size).clear()
                autoplay.items.addAll(0, moved.map { it.copy(result = null) })
                emit(Event.QueueReplaced(queue.toList()))
                emit(autoplay.changed())
            }
            Command.ClearQueue -> {
                if (queue.isEmpty()) return null
                need(member, if (queue.all { it.addedBy == member.id }) Permission.REMOVE_OWN else Permission.REMOVE_OTHERS)?.let { return it }
                queue.clear()
                emit(Event.QueueReplaced(emptyList()))
                refillAutoplay()
            }
            Command.ClearRoom -> return clearRoom(member)
            Command.UndoClearRoom -> return undoClearRoom(member)
            Command.ClearAutoplay -> {
                need(member, Permission.AUTOPLAY_FROM_HERE)?.let { return it }
                clearAutoplay()
                autoplay.dismissed = true
            }
            is Command.MoveQueueItem -> {
                need(member, Permission.REORDER)?.let { return it }
                val from = queue.indexOfFirst { it.itemId == command.itemId }
                if (from < 0) return notFound()
                val item = queue.removeAt(from)
                val to = command.toIndex.coerceIn(0, queue.size)
                queue.add(to, item)
                emit(Event.QueueItemMoved(item.itemId, to))
            }
            is Command.JumpTo -> {
                need(member, Permission.PLAY_NOW)?.let { return it }
                return jumpTo(command.itemId, command.keepBefore)
            }
            is Command.StartRadio -> {
                need(member, Permission.START_RADIO)?.let { return it }
                // The history goes too if they asked, and may remove those songs (like Clear queue).
                val clearHistory = command.clearHistory &&
                    can(member, if ((history + listOfNotNull(current)).all { it.addedBy == member.id }) Permission.REMOVE_OWN else Permission.REMOVE_OTHERS)
                command.options?.let(::setRadioOptions)
                startRadio(command.song, member.id to member.name, command.songs?.take(MAX_BROUGHT_RADIO), command.follows, clearHistory)
            }
            is Command.AutoplayFromHere -> {
                need(member, Permission.AUTOPLAY_FROM_HERE)?.let { return it }
                command.options?.let(::setRadioOptions)
                autoplayFromHere(command.song, member.id to member.name, command.songs?.take(MAX_BROUGHT_RADIO))
            }
            is Command.SetRadioOptions -> {
                need(member, Permission.AUTOPLAY_FROM_HERE)?.let { return it }
                setRadioOptions(command.options)
                // The radio playing now is made again from its seed; what people queued stays.
                val seed = autoplay.seed ?: current?.song
                if (seed != null && seed.podcast == null) autoplayFromHere(seed, member.id to member.name) else emit(autoplay.changed())
            }
            is Command.AutoplaySongs -> {
                need(member, Permission.AUTOPLAY_FROM_HERE)?.let { return it }
                if (command.songs.isEmpty()) return invalid("No songs")
                autoplaySongs(command.songs, member.id to member.name)
            }
            Command.Play -> {
                need(member, Permission.PLAY_PAUSE)?.let { return it }
                if (current == null) {
                    if (queue.isEmpty()) return invalid("The queue is empty")
                    wantPlaying = true
                    playNextFromQueue()
                } else if (!wantPlaying) {
                    wantPlaying = true
                    playback.resume()
                    emitPlayback()
                    // A restored room has a current song but no stream yet. The song YouTube's
                    // bot check refused: pressing play is trying again now.
                    val retry = sourceBlock != null && current!!.song.id == blockedSong
                    if (retry) resumeAfterBlock = true
                    if (streamUrl == null && resolveJob?.isActive != true) resolve(current!!, tryNow = retry)
                }
            }
            Command.Pause -> {
                need(member, Permission.PLAY_PAUSE)?.let { return it }
                resumeAfterBlock = false
                pausePlayback()
            }
            Command.TryAgainNow -> {
                need(member, Permission.PLAY_PAUSE)?.let { return it }
                if (sourceBlock == null) return null
                resumeAfterBlock = true
                scope.launch { tryUnblock(now = true) }
            }
            Command.PlaySavedMeanwhile -> {
                need(member, Permission.PLAY_PAUSE)?.let { return it }
                val block = sourceBlock ?: return null
                if (!block.savedOnly) {
                    sourceBlock = block.copy(savedOnly = true)
                    emit(Event.SourceBlockChanged(sourceBlock))
                }
                skippedUnsaved = 0
                resumeAfterBlock = true
                wantPlaying = true
                val item = current
                if (item == null || (item.song.id == blockedSong && streamUrl == null)) {
                    if (item != null) retireCurrent(QueueItemResult.SKIPPED)
                    playNextFromQueue()
                } else {
                    playback.resume()
                    emitPlayback()
                }
            }
            is Command.Skip -> {
                if (!mayVoteOrSkip(member)) return need(member, Permission.SKIP)
                if (current == null) return invalid("Nothing is playing")
                // Someone who may only vote: their skip is a vote.
                if (!can(member, Permission.SKIP) && settings.voteSkip) return vote(member, true)
                retireCurrent(QueueItemResult.SKIPPED)
                // Next while paused plays (if they asked, and may press play).
                if (command.play && can(member, Permission.PLAY_PAUSE)) wantPlaying = true
                playNextFromQueue()
            }
            Command.Previous -> {
                if (!can(member, Permission.SKIP) && !(can(member, Permission.VOTE_SKIP) && !settings.voteSkip)) return need(member, Permission.SKIP)
                val last = history.lastOrNull()
                if (position() > PREVIOUS_RESTART_MS || last == null) seek(0) else return jumpTo(last.itemId)
            }
            is Command.Seek -> {
                need(member, Permission.SEEK)?.let { return it }
                if (current == null) return invalid("Nothing is playing")
                seek(command.positionMs)
            }
            is Command.SetSpeed -> {
                need(member, Permission.PLAY_PAUSE)?.let { return it }
                if (!isEpisodeSpeed(command.speed)) return invalid("Episodes play at 0.5× to 2×, in steps of 0.05")
                episodeSpeed = command.speed
                current?.song?.podcast?.let { podcast ->
                    podcastSpeeds.remove(podcast.id)
                    podcastSpeeds[podcast.id] = command.speed
                    while (podcastSpeeds.size > MAX_PODCAST_SPEEDS) podcastSpeeds.remove(podcastSpeeds.keys.first())
                }
                // Only an episode changes speed; music plays at 1 (the speed waits for the next episode).
                if (current?.song?.podcast != null && playback.rate != episodeSpeed) {
                    playback.setRate(episodeSpeed, moving = playingNow())
                    emitPlayback()
                }
            }
            is Command.SetListening -> {
                if (command.on) need(member, Permission.LISTEN_LOCALLY)?.let { return it }
                member.listening = command.on
                member.startsTogether = command.on && command.startsTogether
                member.ownLookups = if (command.on) command.ownLookups else OwnLookups.NONE
                member.endsSongs = command.on && command.endsSongs
                member.heldUntil = null
                emit(Event.ParticipantUpdated(member.toParticipant()))
                // Whether the room waits for a player's end at the song's length changed.
                scheduleEnd()
                if (command.on) emptyJob?.cancel() else pauseWhenNobodyHears(0)
            }
            is Command.SetSpeakers -> {
                val names = command.names.map { it.trim().take(MAX_NAME_LENGTH) }.filter { it.isNotEmpty() }.distinct()
                if (names.isNotEmpty()) need(member, Permission.LISTEN_LOCALLY)?.let { return it }
                if (names.size > MAX_SPEAKERS) return invalid("Too many speakers")
                member.speakersStartTogether = command.startsTogether
                member.heldUntil = null
                if (names == member.speakers) return null
                member.speakers = names
                if (names.isEmpty()) member.speakersVolume = null
                emit(Event.ParticipantUpdated(member.toParticipant()))
                if (names.isNotEmpty()) emptyJob?.cancel() else pauseWhenNobodyHears(0)
            }
            is Command.PlayerReady -> {
                lengthFromPlayer(command.itemId, command.durationMs)
                ready(command.itemId, if (command.speakers) "${member.id}:speakers" else member.id, command.failed, command.blockedForMs)
            }
            is Command.PlayerStalled -> stalled(member, command.itemId, command.positionMs)
            is Command.PlayerEnded -> playerEnded(member, command.itemId, command.positionMs)
            is Command.SetOutput -> {
                need(member, Permission.CHANGE_OUTPUTS)?.let { return it }
                val device = outputs.device(command.outputId) ?: return ErrorInfo(ErrorCode.NOT_FOUND, "That speaker isn't available")
                if (command.active && command.screen && device.kind != OutputKind.CHROMECAST) return invalid("Only TVs and displays with Chromecast can show the party screen")
                if (command.active) outputs.active.putIfAbsent(command.outputId, null) else outputs.active.remove(command.outputId)
                // The party screen plays the music itself, as a screen participant that may listen.
                if (command.active && command.screen) {
                    if (command.outputId !in outputs.screens) outputs.screens[command.outputId] = newScreen(device.name, plays = true).id
                } else {
                    dropScreenOutput(command.outputId)
                }
                emit(Event.OutputsChanged(outputs.infos()))
                if (command.active) emptyJob?.cancel() else pauseWhenNobodyHears(0)
            }
            is Command.SetOutputVolume -> {
                need(member, Permission.OUTPUT_VOLUME)?.let { return it }
                if (command.outputId !in outputs.active) return ErrorInfo(ErrorCode.NOT_FOUND, "Not playing on that speaker")
                outputs.active[command.outputId] = command.volume.coerceIn(0.0, 1.0)
                emit(Event.OutputsChanged(outputs.infos()))
            }
            is Command.SetSpeakersVolume -> {
                if (!command.volume.isFinite()) return invalid("Not a volume")
                val volume = command.volume.coerceIn(0.0, 1.0)
                val asked = command.participantId?.let { members[it] ?: return notFoundPerson() }
                if (asked != null) {
                    // Set (the room volume; your own too, from another screen): the phone follows the count.
                    if (asked !== member) need(member, Permission.OUTPUT_VOLUME)?.let { return it }
                    if (asked.speakers.isEmpty() || !asked.online) return ErrorInfo(ErrorCode.NOT_FOUND, "Not playing on those speakers")
                    asked.speakersVolumeChanges++
                } else if (member.speakersVolume == volume) {
                    return null
                }
                val target = asked ?: member
                target.speakersVolume = volume
                emit(Event.ParticipantUpdated(target.toParticipant()))
            }
            is Command.SetDeviceVolume -> {
                if (!command.volume.isFinite()) return invalid("Not a volume")
                val volume = command.volume.coerceIn(0.0, 1.0)
                val target = command.participantId?.let { members[it] ?: return notFoundPerson() } ?: member
                if (target !== member) {
                    // Only your own devices: someone here with the same account.
                    if (member.accountId == null || target.accountId != member.accountId || target.screen) {
                        return ErrorInfo(ErrorCode.PERMISSION_DENIED, "That's not one of your devices")
                    }
                    target.volumeChanges++
                } else if (target.volume == volume) {
                    return null
                }
                target.volume = volume
                emit(Event.ParticipantUpdated(target.toParticipant()))
            }
            is Command.SetRemotePlay -> {
                if (member.remotePlay == command.allowed && member.canStartSound == command.canStart) return null
                member.remotePlay = command.allowed
                member.canStartSound = command.canStart
                emit(Event.ParticipantUpdated(member.toParticipant()))
            }
            is Command.SetDeviceListening -> {
                val target = members[command.participantId] ?: return notFoundPerson()
                // Only your own devices: someone else here with the same account.
                if (target === member || member.accountId == null || target.accountId != member.accountId || target.screen || !target.online) {
                    return ErrorInfo(ErrorCode.PERMISSION_DENIED, "That's not one of your devices")
                }
                if (!target.remotePlay) return ErrorInfo(ErrorCode.PERMISSION_DENIED, "That device doesn't allow it (its Settings → Playback)")
                if (command.on) {
                    need(target, Permission.LISTEN_LOCALLY)?.let { return it }
                    if (!target.canStartSound) return invalid("Click or tap in YTMP on that device once first: a browser only plays sound after that")
                }
                target.listenRequest = command.on
                target.listenRequests++
                emit(Event.ParticipantUpdated(target.toParticipant()))
            }
            is Command.SetOpenElsewhere -> {
                if (!member.isOwner) return ErrorInfo(ErrorCode.PERMISSION_DENIED, "Only the owner can change this")
                if (settings.openElsewhere != command.mode) {
                    settings = settings.copy(openElsewhere = command.mode)
                    emit(Event.SettingsChanged(settings))
                }
            }
            is Command.SetVisibility -> {
                if (!member.isOwner) return ErrorInfo(ErrorCode.PERMISSION_DENIED, "Only the owner can change this")
                if (visibility != command.visibility) {
                    visibility = command.visibility
                    emit(Event.RoomUpdated(info))
                    onInfoChanged()
                }
            }
            is Command.ChangeOwner -> {
                if (!member.isOwner) return ErrorInfo(ErrorCode.PERMISSION_DENIED, "Only the owner can hand the room over")
                val target = members[command.participantId] ?: return notFoundPerson()
                if (target === member) return invalid("You're the owner already")
                if (target.screen) return invalid("A party screen can't own the room")
                changeOwner(target)
            }
            is Command.LeaveRoom -> return leave(member, command.newOwnerId, command.stayOwner)
            is Command.SetRoomCode -> return setRoomCode(member, command.code)
            is Command.SetPassword -> {
                need(member, Permission.CHANGE_SETTINGS)?.let { return it }
                val password = command.password
                if (password != null && !RoomPasswords.valid(password)) return invalid("A password is 1–${RoomPasswords.MAX_LENGTH} characters")
                passwordHash = password?.let(RoomPasswords::hash)
                emit(Event.RoomUpdated(info))
                emit(Event.Notice(if (password == null) "${member.name} removed the room's password" else "${member.name} set a password for the room"))
                onInfoChanged()
            }
            is Command.SendMigration -> {
                need(member, Permission.SEND_MIGRATION)?.let { return it }
                val target = command.target
                if (!target.url.startsWith("http://") && !target.url.startsWith("https://") || target.url.length > MAX_URL_LENGTH) return invalid("Not a room link")
                if (target.code.isBlank() || target.code.length > 16 || target.name.length > 64) return invalid("Not a room")
                if (target.code.equals(code, ignoreCase = true) && target.url.contains("/room/$code")) return invalid("That's this room")
                migration = MigrationOffer(target.copy(name = target.name.trim()), command.mode, member.name)
                emit(Event.MigrationChanged(migration))
                if (command.mode == MigrationMode.FORCED) moveEveryone(member, target.url)
            }
            Command.CancelMigration -> {
                need(member, Permission.SEND_MIGRATION)?.let { return it }
                if (migration != null) {
                    migration = null
                    emit(Event.MigrationChanged(null))
                }
            }
            is Command.CreateRole, is Command.UpdateRole, is Command.DeleteRole, is Command.MoveRole ->
                return roles.handle(member, command, setOf(settings.defaultGuestRole, settings.defaultAccountRole), ::emit, ::roleDeleted)
            is Command.Kick, is Command.Ban, is Command.Unban, is Command.AssignRole, is Command.SetParticipantPermissions -> return managePeople(member, command)
            is Command.UpdateSettings -> return updateSettings(member, command)
        }
        return null
    }

    private fun setRoomCode(member: Member, code: String): ErrorInfo? {
        need(member, Permission.CHANGE_SETTINGS)?.let { return it }
        val wanted = code.trim().uppercase()
        if (!ROOM_CODE.matches(wanted)) return invalid("Room codes are 3 to 12 letters and digits")
        if (wanted == this.code) return null
        val claim = claimCode ?: return invalid("This room's code can't be changed here")
        try {
            claim(wanted)
        } catch (e: RoomCodeTaken) {
            return invalid("The code $wanted is taken. Pick another one")
        }
        log.info("Room {} is now {}", this.code, wanted)
        formerCodes = (listOf(this.code) + formerCodes - wanted).take(MAX_FORMER_CODES)
        this.code = wanted
        emit(Event.RoomUpdated(info))
        onInfoChanged()
        return null
    }

    // --- people, roles, settings --------------------------------------------------------

    /** Kicks, bans, and people's roles and permissions. Called with [mutex] held. */
    private fun managePeople(actor: Member, command: Command): ErrorInfo? {
        when (command) {
            is Command.Kick, is Command.Ban -> {
                val targetId = if (command is Command.Kick) command.participantId else (command as Command.Ban).participantId
                val ban = command is Command.Ban
                need(actor, if (ban) Permission.BAN else Permission.KICK)?.let { return it }
                val target = members[targetId] ?: return notFoundPerson()
                if (target === actor) return invalid("You can't remove yourself")
                if (!roles.outranks(actor, target)) return RoomRoles.outranked()
                members.remove(target.id)
                if (ban) bans += Ban(BanInfo(Ids.short(), target.name, target.accountId), target.token)
                target.disconnectAll(if (ban) RejectReason.BANNED else RejectReason.KICKED)
                emit(Event.ParticipantLeft(target.id))
                if (ban) emit(Event.BansChanged(banInfos()))
            }
            is Command.Unban -> {
                need(actor, Permission.BAN)?.let { return it }
                if (!bans.removeIf { it.info.id == command.banId }) return ErrorInfo(ErrorCode.NOT_FOUND, "Not banned")
                emit(Event.BansChanged(banInfos()))
            }
            is Command.AssignRole -> {
                need(actor, Permission.ASSIGN_ROLES)?.let { return it }
                val target = members[command.participantId] ?: return notFoundPerson()
                roles.assign(actor, target, command.roleId)?.let { return it }
                emit(Event.ParticipantUpdated(target.toParticipant()))
            }
            is Command.SetParticipantPermissions -> {
                need(actor, Permission.ASSIGN_ROLES)?.let { return it }
                val target = members[command.participantId] ?: return notFoundPerson()
                if (!roles.outranks(actor, target)) return RoomRoles.outranked()
                val allow = command.allow.toSet()
                roles.cannotGrant(actor, allow - target.allow)?.let { return it }
                target.allow = allow
                target.deny = command.deny.toSet() - allow
                emit(Event.ParticipantUpdated(target.toParticipant()))
            }
            else -> Unit
        }
        return null
    }

    /** A role was deleted: whoever had it gets the role new people get. */
    private fun roleDeleted(roleId: String) {
        for (m in members.values.filter { it.roleId == roleId }) {
            m.roleId = if (m.accountId != null) settings.defaultAccountRole else settings.defaultGuestRole
            emit(Event.ParticipantUpdated(m.toParticipant()))
        }
    }

    private fun updateSettings(actor: Member, command: Command.UpdateSettings): ErrorInfo? {
        need(actor, Permission.CHANGE_SETTINGS)?.let { return it }
        val newName = command.name?.trim()
        if (newName != null && (newName.isEmpty() || newName.length > 64)) return invalid("Room names are 1–64 characters")
        if (listOfNotNull(command.defaultGuestRole, command.defaultAccountRole).any { !roles.has(it) }) return RoomRoles.notFound()
        if (command.voteSkipPercent != null && command.voteSkipPercent !in 1..100) return invalid("The share of votes is 1–100%")
        val newLimits = listOfNotNull(command.maxSongsPerPerson, command.maxSongMinutes, command.noRepeatMinutes)
        if (newLimits.any { it !in 0..Permissions.MAX_LIMIT }) return invalid("Limits are 0 (off) to ${Permissions.MAX_LIMIT}")
        if (command.startWaitSeconds != null && command.startWaitSeconds !in 0..MAX_START_WAIT_SECONDS) return invalid("Waiting for the players is 0 (off) to $MAX_START_WAIT_SECONDS seconds")
        if (newName != null && newName != name) {
            name = newName
            emit(Event.RoomUpdated(info))
            onInfoChanged()
        }
        val updated = settings.copy(
            defaultGuestRole = command.defaultGuestRole ?: settings.defaultGuestRole,
            defaultAccountRole = command.defaultAccountRole ?: settings.defaultAccountRole,
            autoplay = command.autoplay ?: settings.autoplay,
            alwaysOn = command.alwaysOn ?: settings.alwaysOn,
            fairOrder = command.fairOrder ?: settings.fairOrder,
            voteSkip = command.voteSkip ?: settings.voteSkip,
            voteSkipPercent = command.voteSkipPercent ?: settings.voteSkipPercent,
            maxSongsPerPerson = command.maxSongsPerPerson ?: settings.maxSongsPerPerson,
            maxSongMinutes = command.maxSongMinutes ?: settings.maxSongMinutes,
            noRepeatMinutes = command.noRepeatMinutes ?: settings.noRepeatMinutes,
            noDuplicates = command.noDuplicates ?: settings.noDuplicates,
            startWaitSeconds = command.startWaitSeconds ?: settings.startWaitSeconds,
            karaoke = command.karaoke ?: settings.karaoke,
        )
        if (updated == settings) return null
        val autoplayChanged = updated.autoplay != settings.autoplay
        val fairNow = updated.fairOrder && !settings.fairOrder
        settings = updated
        emit(Event.SettingsChanged(settings))
        if (autoplayChanged) {
            autoplay.dismissed = false
            if (!settings.autoplay) clearAutoplay() else refillAutoplay()
        }
        // Fair order from now on: the queue is put in rounds right away.
        if (fairNow && queue.size > 1) {
            val fair = FairOrder.inRounds(queue, current)
            if (fair != queue) replaceQueue(fair)
        }
        if (!settings.voteSkip) skipVote.clear()
        return null
    }

    // --- owner, leaving, moving everyone ----------------------------------------------

    /** Makes [target] the owner. Whoever was owner keeps the top role. Called with [mutex] held. */
    private fun changeOwner(target: Member) {
        val oldAccount = ownerAccount
        val oldSyncId = syncId
        for (m in members.values) {
            if (m.isOwner && m !== target) {
                m.isOwner = false
                m.roleId = roles.top.id
                emit(Event.ParticipantUpdated(m.toParticipant()))
            }
        }
        target.isOwner = true
        target.roleId = roles.top.id
        // The old owner's token (kept by their browser) and account don't make them the owner any more.
        ownerToken = Ids.token()
        ownerAccount = target.accountId
        if (ownerAccount != oldAccount) {
            // Someone else's room now: not the old owner's on their other devices.
            syncId = ownerAccount?.let { Ids.token() }
            epoch = 0
            onOwnerChanged(oldAccount, oldSyncId)
        }
        emit(Event.ParticipantUpdated(target.toParticipant()))
        target.send(ServerMessage.OwnerToken(ownerToken))
        emit(Event.Notice("${target.name} is the owner now"))
        log.info("Room {}: {} is the owner now", code, target.name)
        onInfoChanged()
    }

    /**
     * [member] leaves for good. The owner of a party room hands it over first (unless they
     * [stayOwner]): to [newOwnerId], or to whoever has the top role and has been here the
     * longest (if anyone).
     */
    private fun leave(member: Member, newOwnerId: String?, stayOwner: Boolean): ErrorInfo? {
        if (member.isOwner && visibility == RoomVisibility.PUBLIC && !stayOwner) {
            val chosen = newOwnerId?.let { members[it] ?: return notFoundPerson() }?.takeIf { it !== member }
            val next = chosen ?: members.values
                .filter { it !== member && !it.isOwner && it.online && it.roleId == roles.top.id }
                .minByOrNull { it.joinedAt }
            if (next != null) changeOwner(next)
        }
        members.remove(member.id)
        member.dropAttached(RejectReason.LEFT)
        member.outbox = null
        emit(Event.ParticipantLeft(member.id))
        // The last one out: no need to wait.
        pauseWhenNobodyHears(0)
        return null
    }

    /** Forced migration: everyone but [sender] is sent to [url] and leaves; the music stops here. */
    private fun moveEveryone(sender: Member, url: String) {
        pausePlayback()
        for (m in members.values.filter { it !== sender }) {
            members.remove(m.id)
            m.disconnectAll(RejectReason.MIGRATED, movedTo = url)
            emit(Event.ParticipantLeft(m.id))
        }
    }

    /**
     * Marks a party room as [RoomState.adminless] when nobody who runs it has been connected
     * for [afterMs], so people know they can clone it. Called now and then by the host.
     */
    suspend fun checkAdminless(afterMs: Long) = mutex.withLock {
        val now = clock()
        if (members.values.any { it.online && roles.isAdmin(it) }) adminSeenAt = now
        val value = visibility == RoomVisibility.PUBLIC && now - adminSeenAt > afterMs
        if (value != adminless) {
            adminless = value
            emit(Event.AdminlessChanged(value))
        }
    }

    /** A new room starts with this password ([RoomPasswords.hash]). Only before anyone can join. */
    internal fun startWithPassword(hash: String) {
        passwordHash = hash
    }

    /** A new room starts as a copy of another one ([clone]). Only before anyone can join. */
    /**
     * Whether anyone but you changed this room since [since] (a command that worked), or is in
     * it now. You: participant [mine], or anyone logged in with [account]. A room that played on
     * by itself (its song ended, autoplay) hasn't been changed by anyone.
     */
    suspend fun changedByOthers(since: Long, mine: String?, account: String?): Boolean = mutex.withLock {
        fun isMe(id: String) = id == mine || (account != null && members[id]?.accountId == account)
        changedAt.any { (id, at) -> at >= since && !isMe(id) } || members.values.any { it.online && !it.screen && !isMe(it.id) }
    }

    /**
     * The room as it went on elsewhere while it couldn't be reached (the desktop app offline):
     * its queue, what played, autoplay, the song and where in it, playing or not. Who's in it,
     * the roles and the settings stay as they are here. Everyone in it gets the new state.
     */
    suspend fun takeBack(clone: RoomClone, playing: Boolean) = mutex.withLock {
        queue.clear()
        queue += clone.queue.take(MAX_CLONE_QUEUE)
        history.clear()
        history += clone.history.takeLast(SAVED_HISTORY)
        autoplay.items.clear()
        autoplay.items += clone.autoplay.take(MAX_CLONE_QUEUE)
        autoplay.seed = clone.autoplaySeed
        emitList(ItemList.QUEUE)
        emitList(ItemList.HISTORY)
        emitList(ItemList.AUTOPLAY)
        wantPlaying = playing && clone.current != null
        setCurrent(clone.current)
        if (clone.current != null && clone.positionMs > 0) {
            playback.set(clone.positionMs)
            emitPlayback()
        }
    }

    /** The room as it is now, as a clone (to take it back somewhere else), and whether it plays. */
    suspend fun asClone(): Pair<RoomClone, Boolean> = mutex.withLock {
        RoomClone(
            queue = queue.toList(),
            history = history.takeLast(SAVED_HISTORY),
            current = current,
            positionMs = position(),
            autoplay = autoplay.items.toList(),
            autoplaySeed = autoplay.seed,
            roles = roles.all,
            settings = settings,
            migrants = emptyList(),
        ) to wantPlaying
    }

    internal fun startFrom(clone: RoomClone) {
        val cloneSettings = clone.settings
        if (clone.roles.isNotEmpty() && cloneSettings != null) {
            val copied = Permissions.sanitize(RoleTemplate(clone.roles, cloneSettings))
            roles.replaceAll(copied.roles)
            settings = copied.settings
        }
        queue += clone.queue.take(MAX_CLONE_QUEUE)
        history += clone.history.takeLast(SAVED_HISTORY)
        autoplay.items += clone.autoplay.take(MAX_CLONE_QUEUE)
        autoplay.seed = clone.autoplaySeed
        current = clone.current
        currentStartedAt = clock()
        playback.set(clone.positionMs.coerceAtLeast(0))
        migrants += clone.migrants.filter { it.tag.isNotBlank() }.distinctBy { it.tag }.take(MAX_MIGRANTS)
    }

    private fun can(member: Member, permission: Permission) = roles.can(member, permission)

    private fun need(member: Member, permission: Permission) = roles.need(member, permission)

    private fun notFoundPerson() = ErrorInfo(ErrorCode.NOT_FOUND, "That person isn't in the room")

    private fun banInfos() = bans.map { it.info }

    // --- the queue, the history and the autoplay queue ------------------------------------

    /** The list an item is in (not the current song). */
    private fun find(itemId: String): Pair<ItemList, QueueItem>? =
        queue.firstOrNull { it.itemId == itemId }?.let { ItemList.QUEUE to it }
            ?: history.firstOrNull { it.itemId == itemId }?.let { ItemList.HISTORY to it }
            ?: autoplay.items.firstOrNull { it.itemId == itemId }?.let { ItemList.AUTOPLAY to it }

    private fun listOf(list: ItemList): MutableList<QueueItem> = when (list) {
        ItemList.HISTORY -> history
        ItemList.QUEUE -> queue
        ItemList.AUTOPLAY -> autoplay.items
    }

    /** The queue becomes [items] (the same songs in another order, or none). */
    private fun replaceQueue(items: List<QueueItem>) {
        queue.clear()
        queue += items
        emit(Event.QueueReplaced(queue.toList()))
    }

    private fun moveItem(member: Member, command: Command.MoveItem): ErrorInfo? {
        val playing = current
        if (playing != null && playing.itemId == command.itemId) return moveCurrent(member, command)
        val (from, original) = find(command.itemId) ?: return notFound()
        // Taking an autoplay song into the queue (next or last) is like adding it; anything else is reordering.
        val toEnd = command.toIndex >= queue.size
        val adding = from == ItemList.AUTOPLAY && command.list == ItemList.QUEUE && (command.toIndex == 0 || toEnd)
        need(member, if (adding) Permission.ADD_SONGS else Permission.REORDER)?.let { return it }

        // History indexes count from the first song clients see (the snapshot only has the last ones).
        val historyOffset = maxOf(0, history.size - SNAPSHOT_HISTORY)
        val source = listOf(from)
        val fromIndex = source.indexOf(original)
        source.removeAt(fromIndex)
        val item = when {
            command.list == ItemList.HISTORY -> original
            from == ItemList.AUTOPLAY && command.list == ItemList.QUEUE ->
                original.copy(addedBy = member.id, addedByName = member.name, addedAt = clock(), origin = QueueItemOrigin.MANUAL)
            else -> original.copy(result = null)
        }
        val target = listOf(command.list)
        // The client saw history from historyOffset on, without the moved item: count from there.
        val to = if (adding && settings.fairOrder && !can(member, Permission.REORDER)) FairOrder.indexFor(member.id, queue, current)
        else (command.toIndex + if (command.list == ItemList.HISTORY) historyOffset else 0).coerceIn(0, target.size)
        target.add(to, item)

        if (from == ItemList.QUEUE && command.list == ItemList.QUEUE) {
            emit(Event.QueueItemMoved(item.itemId, to))
        } else {
            for (list in setOf(from, command.list)) when (list) {
                ItemList.QUEUE -> emit(Event.QueueReplaced(queue.toList()))
                ItemList.HISTORY -> emit(Event.HistoryReplaced(history.takeLast(SNAPSHOT_HISTORY)))
                ItemList.AUTOPLAY -> emit(autoplay.changed())
            }
        }
        // Nothing playing and a song lands in the queue: start it, as adding would.
        if (current == null && queue.isNotEmpty() && command.list == ItemList.QUEUE) {
            wantPlaying = true
            playNextFromQueue()
        } else {
            refillAutoplay()
        }
        return null
    }

    /**
     * The current song dragged somewhere else, like YTM's one list: it keeps playing at its new
     * place, and the songs it was dragged past change sides. Down past queued songs: they count
     * as played (skipped); into autoplay: the whole queue too, and the autoplay songs before it
     * go (they never played). Up past played songs: they play again, after it.
     */
    private fun moveCurrent(member: Member, command: Command.MoveItem): ErrorInfo? {
        need(member, Permission.REORDER)?.let { return it }
        when (command.list) {
            ItemList.QUEUE, ItemList.AUTOPLAY -> {
                val passed = if (command.list == ItemList.QUEUE) command.toIndex.coerceIn(0, queue.size) else queue.size
                skipQueued(passed)
                if (command.list == ItemList.AUTOPLAY) {
                    val dropped = command.toIndex.coerceIn(0, autoplay.items.size)
                    if (dropped > 0) {
                        autoplay.items.subList(0, dropped).clear()
                        emit(autoplay.changed())
                    }
                }
            }
            ItemList.HISTORY -> {
                // History indexes count from the first song clients see (the snapshot only has the last ones).
                val from = (command.toIndex + maxOf(0, history.size - SNAPSHOT_HISTORY)).coerceIn(0, history.size)
                val reopened = history.subList(from, history.size).toList()
                if (reopened.isEmpty()) return null
                history.subList(from, history.size).clear()
                reopened.forEach { emit(Event.HistoryItemRemoved(it.itemId)) }
                val items = reopened.map { it.copy(result = null) }
                queue.addAll(0, items)
                emit(Event.QueueItemsAdded(items, 0))
            }
        }
        refillAutoplay()
        return null
    }

    /** The first [count] queued songs go to the history as skipped. */
    private fun skipQueued(count: Int) {
        repeat(count) {
            val skipped = queue.removeAt(0)
            emit(Event.QueueItemRemoved(skipped.itemId))
            appendHistory(skipped, QueueItemResult.SKIPPED)
        }
    }

    private fun jumpTo(itemId: String, keepBefore: Boolean = false): ErrorInfo? {
        val autoplayIndex = autoplay.items.indexOfFirst { it.itemId == itemId }
        if (autoplayIndex >= 0) {
            // Like YTM: the autoplay songs before it are dropped (they never played).
            retireCurrent(QueueItemResult.SKIPPED)
            val item = autoplay.items[autoplayIndex]
            if (keepBefore) autoplay.items.removeAt(autoplayIndex) else autoplay.items.subList(0, autoplayIndex + 1).clear()
            emit(autoplay.changed())
            wantPlaying = true
            setCurrent(item)
            refillAutoplay()
            return null
        }
        val queueIndex = queue.indexOfFirst { it.itemId == itemId }
        if (queueIndex >= 0) {
            // Songs before the target are skipped, like jumping ahead in YTM.
            retireCurrent(QueueItemResult.SKIPPED)
            skipQueued(queueIndex)
            wantPlaying = true
            playNextFromQueue()
            return null
        }

        val historyIndex = history.indexOfFirst { it.itemId == itemId }
        if (historyIndex < 0) return notFound()
        // Jumping back: everything after the target becomes upcoming again.
        val target = history[historyIndex]
        val reopened = history.subList(historyIndex + 1, history.size).toList() + listOfNotNull(current)
        for (item in listOf(target) + reopened.filter { it !== current }) {
            history.remove(item)
            emit(Event.HistoryItemRemoved(item.itemId))
        }
        if (reopened.isNotEmpty()) {
            val items = reopened.map { it.copy(result = null) }
            queue.addAll(0, items)
            emit(Event.QueueItemsAdded(items, 0))
        }
        current = null
        wantPlaying = true
        setCurrent(target.copy(result = null))
        return null
    }

    /**
     * Repeat queue, and the queue ran out: the songs of this run (since the queue last started
     * playing, autoplay songs left out) are queued again.
     */
    private fun requeueRun() {
        val start = runStart?.let { id -> history.indexOfLast { it.itemId == id } } ?: -1
        val run = if (start >= 0) history.subList(start, history.size).toList() else history.takeLastWhile { it.origin != QueueItemOrigin.AUTOPLAY }
        val items = run.filter { it.origin != QueueItemOrigin.AUTOPLAY }.takeLast(MAX_REPEAT_RUN)
            .map { it.copy(itemId = Ids.short(), result = null) }
        if (items.isEmpty()) return
        queue += items
        emit(Event.QueueItemsAdded(items, 0))
        // The first of them starts the next run.
        runStart = null
    }

    // --- votes and limits ---------------------------------------------------------------

    /** May skip right away, or vote to (also right away when the room doesn't vote). */
    private fun mayVoteOrSkip(member: Member) = can(member, Permission.SKIP) || can(member, Permission.VOTE_SKIP)

    private fun vote(member: Member, on: Boolean): ErrorInfo? {
        if (!settings.voteSkip) return invalid("This room doesn't vote to skip")
        if (current == null) return invalid("Nothing is playing")
        skipVote.vote(member.id, on)
        return null
    }

    /** The vote on the current song, or null when the room doesn't vote (or nothing plays). */
    private fun skipVotes(): SkipVotes? =
        skipVote.votes(settings, playing = current != null, people = members.values.count { it.online && mayVoteOrSkip(it) })

    /**
     * Tells everyone when the vote changed (a vote, people coming or going, the settings), and
     * skips the song once enough people voted. Called with [mutex] held.
     */
    private fun updateSkipVotes() {
        skipVote.keepOnly { id -> members[id]?.let { it.online && mayVoteOrSkip(it) } == true }
        val votes = skipVotes()
        if (skipVote.changed(votes)) emit(Event.SkipVotesChanged(votes))
        val item = current
        if (votes == null || item == null || !votes.passed()) return
        log.info("Room {}: {} voted to skip \"{}\"", code, votes.voters.size, item.song.title)
        emit(Event.Notice("Skipped \"${item.song.title}\": enough votes"))
        retireCurrent(QueueItemResult.SKIPPED)
        playNextFromQueue()
        // A new song: no votes yet.
        updateSkipVotes()
    }

    /**
     * The room's queue limits ([QueueLimits]): the songs of [songs] that [member] may add, and
     * why the others were left out (null: none were). People who can change the room's
     * settings aren't limited (they could turn the limits off anyway). [countPerPerson]: the
     * songs stay in the queue (adding), so the songs-per-person limit counts too.
     */
    private fun withinLimits(member: Member, songs: List<Song>, countPerPerson: Boolean): Pair<List<Song>, ErrorInfo?> {
        if (can(member, Permission.CHANGE_SETTINGS)) return songs to null
        return limits.check(
            settings, songs,
            queuedByThem = if (countPerPerson) queue.count { it.addedBy == member.id } else null,
            queued = if (countPerPerson) queue.mapTo(HashSet()) { it.song.id } else null,
        )
    }

    // --- playback ---------------------------------------------------------------------

    private fun pausePlayback() {
        if (!wantPlaying) return
        current?.takeIf { it.song.podcast != null && streamUrl != null }?.let { bookmark(it.song, position()) }
        playback.set(position())
        wantPlaying = false
        startGate.stop()
        emitPlayback()
    }

    /** The song plays now (not paused, its stream is ready, and it isn't waiting for the players). */
    private fun playingNow() = wantPlaying && streamUrl != null && !startGate.waiting

    private fun position(): Long = playback.position(playingNow())

    private fun seek(positionMs: Long) {
        playback.set(withinSong(positionMs, current?.song?.durationMs ?: 0))
        // Seeking while it waits for the players: it plays from there now.
        startGate.stop()
        emitPlayback()
    }

    /**
     * [positionMs] within the song. A length of 0 is unknown (some listings leave it out), not
     * "ends at 0": clamped to it, every seek of a long DJ set went back to the start.
     */
    private fun withinSong(positionMs: Long, durationMs: Long): Long =
        if (durationMs > 0) positionMs.coerceIn(0, durationMs) else maxOf(0, positionMs)

    /** Players and outputs that load a starting song and say when they have it. */
    private fun players(): List<String> = buildList {
        for (m in members.values) {
            if (!m.online) continue
            if (m.listening && m.startsTogether) add(m.id)
            if (m.speakers.isNotEmpty() && m.speakersStartTogether) add("${m.id}:speakers")
        }
        // A TV showing the party screen plays through its page, a participant.
        for (id in outputs.active.keys) if (id !in outputs.screens) add("o:$id")
    }

    /** Players and outputs that should load a starting song and haven't said so yet. */
    private fun notReady(): List<String> = startGate.missing(players())

    /**
     * The only player stalled in the middle of a song (it ran out of data): the room waits there,
     * like for a new song, until it has data again ([Command.PlayerReady]) or [STALL_WAIT_MS] is up.
     * With other players the song goes on for them and the stalled one catches up as usual.
     */
    private fun stalled(member: Member, itemId: String, positionMs: Long) {
        val item = current ?: return
        if (item.itemId != itemId || !playingNow() || players() != listOf(member.id)) return
        playback.set(withinSong(positionMs, item.song.durationMs))
        startGate.reset()
        startGate.wait(scope, mutex) {
            if (startGate.waiting && (notReady().isEmpty() || startGate.waitedMs >= STALL_WAIT_MS)) startTogether(notReady())
        }
        emitPlayback()
    }

    /**
     * The new song's stream is ready: wait for the players to load it, if any will say so. Never
     * started before one of them has it: a player that starts late comes in seconds into the
     * song, and alone in a room that's all you'd hear.
     */
    private fun waitForPlayers() {
        startGate.reset()
        playersBlockedUntil = null
        blockedPlayers.clear()
        if (!wantPlaying || notReady().isEmpty()) return
        startGate.wait(scope, mutex) { if (startGate.waiting) startWhenReady() }
    }

    private fun ready(itemId: String, who: String, failed: Boolean = false, blockedForMs: Long? = null) {
        if (!startGate.waiting || current?.itemId != itemId) return
        if (failed && blockedForMs != null) {
            playersBlockedUntil = maxOf(playersBlockedUntil ?: 0L, clock() + blockedForMs.coerceIn(0, MAX_PLAYER_BLOCK_MS))
            blockedPlayers += who
            startGate.has("$who:speakers", cantPlay = true)
        }
        // Speakers say they have a song once it's sent to them, whether its audio comes or not.
        startGate.has(who, failed || who.removeSuffix(":speakers") in blockedPlayers)
        startWhenReady()
    }

    /**
     * Everyone answered: it starts, or it's skipped when nobody could play it. Late players are
     * waited for up to [RoomSettings.startWaitSeconds], once at least one has the song.
     */
    private fun startWhenReady() {
        val players = players()
        val late = startGate.missing(players)
        val anyReady = startGate.anyReady(players)
        when {
            // Nobody left to wait for (they left or stopped listening).
            players.isEmpty() -> startTogether(emptyList())
            late.isEmpty() -> if (anyReady) startTogether(emptyList()) else playersFailed()
            anyReady && startGate.waitedMs >= settings.startWaitSeconds * 1000L -> startTogether(late)
        }
    }

    /** Everyone has the song (or it waited long enough for [late]): it starts now, for all of them. */
    private fun startTogether(late: List<String>) {
        log.info("Room {}: starts {} after {} ms{}", code, current?.song?.id, startGate.waitedMs, if (late.isEmpty()) "" else " without $late")
        if (startGate.anyReady(players())) {
            playersFailedInARow = 0
            gotSong()
        }
        startGate.stop()
        playback.resume()
        emitPlayback()
    }

    /** No player could play the new song: on to the next one, unless that keeps happening (no internet there?). */
    private fun playersFailed() {
        val item = current ?: return
        log.info("Room {}: no player can play {} after {} ms", code, item.song.id, startGate.waitedMs)
        startGate.stop()
        playersBlockedUntil?.let { until ->
            // The song is fine: wait on it, like when the host's own lookup is refused.
            playersFailedInARow = 0
            return refused(item, BLOCKED_PLAYERS, until)
        }
        if (++playersFailedInARow >= MAX_FAILED_IN_A_ROW) {
            playersFailedInARow = 0
            // Play gets it anew and waits for the players again.
            streamUrl = null
            emit(Event.Notice("Couldn't play songs on the devices here. Paused: press play to try again."))
            pausePlayback()
            return
        }
        emit(Event.Notice("Couldn't play \"${item.song.title}\" here: skipped"))
        retireCurrent(QueueItemResult.SKIPPED)
        playNextFromQueue()
    }

    private fun retireCurrent(result: QueueItemResult) {
        val item = current ?: return
        if (item.song.podcast != null) {
            val at = if (result == QueueItemResult.PLAYED) item.song.durationMs else position()
            rememberEpisodePosition(item.song, at)
            if (streamUrl != null) bookmark(item.song, at)
        }
        reportFinished(item, result)
        current = null
        appendHistory(item, result)
    }

    /** For the listening history; only songs that actually played count. */
    private fun reportFinished(item: QueueItem, result: QueueItemResult) {
        if (streamUrl == null) return
        val heard = if (result == QueueItemResult.PLAYED) item.song.durationMs else position()
        val listeners = members.values.filter { it.online && !it.screen }.map {
            FinishedPlay.Listener(it.id, it.name, it.accountId, it.accountToken, it.hideFromHistory)
        }
        onPlayFinished?.invoke(FinishedPlay(item, currentStartedAt, heard, result == QueueItemResult.SKIPPED, code, name, listeners, visibility))
    }

    /** Repeat one: the song ended and starts over (it counts as played for the listening history). */
    private fun replayCurrent() {
        val item = current ?: return
        reportFinished(item, QueueItemResult.PLAYED)
        onSongStarted?.invoke(item.song)
        currentStartedAt = clock()
        limits.started(item.song.id)
        playback.set(0)
        skipVote.clear()
        emitPlayback()
    }

    /** Remembers where an episode was left; one that's (nearly) done or barely started starts over. */
    private fun rememberEpisodePosition(song: Song, positionMs: Long) {
        episodePositions.remove(song.id)
        if (positionMs < RESUME_MIN_MS || positionMs > song.durationMs - RESUME_END_MS) return
        episodePositions[song.id] = positionMs
        while (episodePositions.size > MAX_EPISODE_POSITIONS) episodePositions.remove(episodePositions.keys.first())
    }

    /** Everyone listening is at [positionMs] in [episode]: their accounts keep it ([bookmarks]). */
    private fun bookmark(episode: Song, positionMs: Long) {
        val store = bookmarks ?: return
        for (m in members.values) if (m.online && !m.screen) m.accountToken?.let { store.report(it, episode, positionMs) }
    }

    /**
     * An episode starts where whoever added it stopped, on any room or device ([bookmarks]),
     * unless this room has a place of its own for it or it was played. Before its stream is ready.
     */
    private fun resumeFrom(progress: EpisodeProgress?, item: QueueItem) {
        if (progress == null || progress.played || position() >= RESUME_MIN_MS) return
        val at = progress.positionMs
        val duration = item.song.durationMs
        if (at >= RESUME_MIN_MS && (duration <= 0 || at <= duration - RESUME_END_MS)) playback.set(at)
    }

    private fun appendHistory(item: QueueItem, result: QueueItemResult) {
        val done = item.copy(result = result)
        history.add(done)
        emit(Event.HistoryAppended(done))
    }

    private fun playNextFromQueue() {
        if (queue.isEmpty() && repeat == RepeatMode.QUEUE) requeueRun()
        val next = queue.removeFirstOrNull()?.also { emit(Event.QueueItemRemoved(it.itemId)) }
            ?: autoplay.items.removeFirstOrNull()?.also { emit(autoplay.changed()) }
        // Out of songs, but autoplay is still loading: it starts when it's there.
        autoplay.startWhenLoaded = next == null && wantPlaying && autoplayActive()
        setCurrent(next)
        refillAutoplay()
    }

    /** Makes [item] the current song and starts resolving its stream. */
    private fun setCurrent(next: QueueItem?) {
        // Its genre may have been looked up since it was added.
        val item = next?.let { if (it.song.genre == null) it.copy(song = withGenre(it.song)) else it }
        resolveJob?.cancel()
        current = item
        // A run of queue songs (for repeat queue) starts with the first that isn't autoplay's.
        if (item == null || item.origin == QueueItemOrigin.AUTOPLAY) runStart = null else if (runStart == null) runStart = item.itemId
        skipVote.clear()
        if (item != null) limits.started(item.song.id)
        streamUrl = null
        startGate.stop()
        currentStartedAt = clock()
        // An episode that was left halfway goes on from there, at the room's episode speed.
        playback.set(item?.song?.takeIf { it.podcast != null }?.let { episodePositions[it.id] } ?: 0)
        playback.setRate(speedOf(item), moving = false)
        if (item == null) wantPlaying = false
        emit(Event.NowPlayingChanged(item))
        emitPlayback()
        if (item != null) {
            onSongStarted?.invoke(item.song)
            resolve(item)
        }
    }

    /**
     * Resolves the stream of the current [item], then starts it (or skips it if it can't play).
     * When everyone playing the room looks songs up themselves first, the host doesn't: they get
     * [ownLookupLink]. When the host's lookup fails and someone playing can look it up, too.
     */
    private fun resolve(item: QueueItem, tryNow: Boolean = false) {
        resolveJob?.cancel()
        val theirsFirst = listenersLookUp(item.song, first = true)
        // An episode: where whoever added it stopped, looked up while the stream loads.
        val bookmarkToken = item.song.takeIf { it.podcast != null && bookmarks != null }?.let { members[item.addedBy]?.accountToken }
        resolveJob = scope.launch {
            val progress = bookmarkToken?.let { token ->
                async {
                    try {
                        bookmarks?.progress(token, item.song.id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.info("Room {}: no episode progress for {}: {}", code, item.song.id, e.message)
                        null
                    }
                }
            }
            val started = System.nanoTime()
            val stream = if (theirsFirst) Result.success(ResolvedStream(ownLookupLink(item.song.id), durationMs = null))
                else runCatching { if (tryNow) withContext(TryAgainNow) { streams.resolve(item.song.id) } else streams.resolve(item.song.id) }
            val took = (System.nanoTime() - started) / 1_000_000
            stream.onSuccess { log.info("Room {}: {} \"{}\" ready in {} ms", code, item.song.id, item.song.title, took) }
                .onFailure { if (it !is CancellationException) log.warn("Room {}: {} \"{}\" can't play after {} ms: {}", code, item.song.id, item.song.title, took, it.message) }
            // Not while holding the room: the lookup may take a moment.
            val saved = progress?.await()
            val next = mutex.withLock {
                if (current?.itemId != item.itemId) return@withLock null
                val failed = stream.exceptionOrNull()
                val usable = if (failed != null && failed !is CancellationException && listenersLookUp(item.song, first = false)) {
                    log.info("Room {}: {} plays from the listeners' own lookups (the host's failed: {})", code, item.song.id, failed.message)
                    Result.success(ResolvedStream(ownLookupLink(item.song.id), durationMs = null))
                } else {
                    stream
                }
                usable.onSuccess {
                    failedInARow = 0
                    exactDuration(item, it.durationMs)
                    resumeFrom(saved, current ?: item)
                    streamUrl = it.url
                    playback.resume()
                    emit(Event.StreamReady(item.itemId, it.url))
                    waitForPlayers()
                    // The listeners' own lookup still has to work: then it's theirs to say.
                    if (!startGate.waiting || it.url != ownLookupLink(item.song.id)) gotSong()
                    emitPlayback()
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    if (e is SourceBlocked) {
                        failedInARow = 0
                        refused(item, e.message, e.retryAtMs)
                        // Paused on it: nothing to warm up.
                        if (current?.itemId == item.itemId) return@withLock null
                        return@withLock queue.firstOrNull()?.takeIf { !listenersLookUp(it.song, first = true) }
                    }
                    if (e !is NotOnDevice && ++failedInARow >= MAX_FAILED_IN_A_ROW) {
                        // Probably no internet: don't skip through the whole queue, wait on this song.
                        failedInARow = 0
                        emit(Event.Notice("Couldn't load songs (no internet?). Paused: press play to try again."))
                        pausePlayback()
                        return@withLock null
                    }
                    emit(Event.Notice("Couldn't play \"${item.song.title}\": ${e.message}"))
                    retireCurrent(QueueItemResult.SKIPPED)
                    playNextFromQueue()
                }
                // Not when the listeners look it up themselves.
                queue.firstOrNull()?.takeIf { !listenersLookUp(it.song, first = true) }
            }
            // Warm up the next song so it starts quickly.
            if (next != null) {
                warmedUp = next.song.id
                warm(next.song)
            }
        }
    }

    /**
     * Listings round some lengths (podcasts: "3 hr 36 min") or leave them out, but the song
     * ends by its length. When the stream knows better, the current song gets its exact length.
     */
    /**
     * A player has the song's length: taken when the host didn't look the song up itself
     * ([ownLookupLink]), so it has no exact length of its own. Without one a song whose listing
     * leaves the length out shows 0:00 and never ends by itself.
     */
    private fun lengthFromPlayer(itemId: String, durationMs: Long?) {
        val item = current?.takeIf { it.itemId == itemId } ?: return
        if (durationMs == null || streamUrl != ownLookupLink(item.song.id)) return
        val before = item.song.durationMs
        // The player's length is the audio it plays: exactly, so the song doesn't end a moment early.
        exactDuration(item, durationMs, toleranceMs = PLAYER_LENGTH_TOLERANCE_MS)
        if (current?.song?.durationMs != before) emitPlayback()
    }

    /**
     * A player played the current song to its end ([Command.PlayerEnded]): the room moves on now,
     * as when its own clock gets there ([scheduleEnd]). Only from someone playing along, while
     * the room plays, when the player is where the room is, and (with a known length) in the
     * song's last part: a player that's behind, or one whose audio broke off early, can't skip
     * the song for everyone. Without a known length that's the only way the song ends by itself.
     */
    private fun playerEnded(member: Member, itemId: String, positionMs: Long) {
        val item = current ?: return
        if (item.itemId != itemId || !member.listening || !playingNow()) return
        val at = position()
        val length = item.song.durationMs
        if (abs(positionMs - at) > PLAYER_END_MATCH_MS || (length > 0 && positionMs < length * 9 / 10)) {
            log.info("Room {}: {}'s player ended {} at {} ms, the room is at {} of {} ms: not taken", code, member.name, item.song.id, positionMs, at, length)
            return
        }
        log.info("Room {}: {}'s player ended {} at {} ms (the room at {} of {} ms)", code, member.name, item.song.id, positionMs, at, length)
        endJob?.cancel()
        if (repeat == RepeatMode.ONE) {
            replayCurrent()
            return
        }
        retireCurrent(QueueItemResult.PLAYED)
        playNextFromQueue()
    }

    private fun exactDuration(item: QueueItem, durationMs: Long?, toleranceMs: Long = DURATION_TOLERANCE_MS) {
        if (durationMs == null || durationMs <= 0 || abs(durationMs - item.song.durationMs) < toleranceMs) return
        val exact = item.copy(song = item.song.copy(durationMs = durationMs))
        current = exact
        // Clients take it as the same song (same item ID) with a new length and keep its stream.
        emit(Event.NowPlayingChanged(exact))
        // Apps from before that took it as a new song without a stream: loading forever, no sound.
        streamUrl?.let { emit(Event.StreamReady(exact.itemId, it)) }
    }

    private fun emitPlayback() {
        emit(Event.PlaybackChanged(playbackStatus()))
        scheduleEnd()
    }

    /** Moves to the next song when the current one ends. */
    private fun scheduleEnd() {
        endJob?.cancel()
        val item = current ?: return
        // Without a known duration the song can't end on its own; it plays until skipped.
        if (!playingNow() || item.song.durationMs <= 0) return
        // At another speed, the rest of the song takes longer or shorter. A player that says
        // when it played the song to its end (PlayerEnded, which moves on at once) gets a
        // moment more: one a little behind the room would lose the song's last moment.
        val wait = if (members.values.any { it.listening && it.endsSongs }) PLAYER_END_WAIT_MS else 0L
        val remaining = ((item.song.durationMs - position()) / playback.rate).toLong() + wait
        endJob = scope.launch {
            delay(maxOf(0, remaining))
            mutex.withLock {
                if (current?.itemId != item.itemId) return@withLock
                if (repeat == RepeatMode.ONE) {
                    replayCurrent()
                    return@withLock
                }
                retireCurrent(QueueItemResult.PLAYED)
                playNextFromQueue()
            }
        }
    }

    // --- radio and autoplay -----------------------------------------------------------

    private fun autoplayActive() = autoplay.active(hasRadio = radio != null, setting = settings.autoplay)

    /** What the last Clear room took away, for its Undo. */
    private class ClearedRoom(
        val current: QueueItem?,
        val positionMs: Long,
        val playing: Boolean,
        val queue: List<QueueItem>,
        val autoplay: List<QueueItem>,
        val seed: Song?,
        val dismissed: Boolean,
        val at: Long,
    )

    private var clearedRoom: ClearedRoom? = null

    /** The permissions to take [songs] and [autoplay] out of the room. */
    private fun needToClear(member: Member, songs: List<QueueItem>, autoplay: List<QueueItem>): ErrorInfo? {
        if (songs.isNotEmpty()) need(member, if (songs.all { it.addedBy == member.id }) Permission.REMOVE_OWN else Permission.REMOVE_OTHERS)?.let { return it }
        if (autoplay.isNotEmpty()) need(member, Permission.AUTOPLAY_FROM_HERE)?.let { return it }
        return null
    }

    private fun clearRoom(member: Member): ErrorInfo? {
        val songs = listOfNotNull(current) + queue
        if (songs.isEmpty() && autoplay.items.isEmpty()) return null
        needToClear(member, songs, autoplay.items)?.let { return it }
        clearedRoom = ClearedRoom(
            current, position(), wantPlaying, queue.toList(), autoplay.items.toList(), autoplay.seed, autoplay.dismissed, clock(),
        )
        log.info("Room {}: {} cleared the room ({} songs, {} in autoplay)", code, member.name, songs.size, autoplay.items.size)
        if (queue.isNotEmpty()) {
            queue.clear()
            emit(Event.QueueReplaced(emptyList()))
        }
        clearAutoplay()
        autoplay.dismissed = true
        autoplay.startWhenLoaded = false
        retireCurrent(QueueItemResult.SKIPPED)
        setCurrent(null)
        return null
    }

    private fun undoClearRoom(member: Member): ErrorInfo? {
        val cleared = clearedRoom?.takeIf { clock() - it.at <= CLEAR_ROOM_UNDO_MS }
            ?: return invalid("Clearing the room can only be undone for ${CLEAR_ROOM_UNDO_MS / 60_000} minutes")
        if (current != null || queue.isNotEmpty()) return invalid("Something else is playing now")
        needToClear(member, listOfNotNull(cleared.current) + cleared.queue, cleared.autoplay)?.let { return it }
        clearedRoom = null
        log.info("Room {}: {} undid clearing the room", code, member.name)
        if (cleared.queue.isNotEmpty()) {
            queue.addAll(cleared.queue)
            emit(Event.QueueItemsAdded(cleared.queue, 0))
        }
        autoplay.items.clear()
        autoplay.items.addAll(cleared.autoplay)
        autoplay.seed = cleared.seed
        autoplay.dismissed = cleared.dismissed
        emit(autoplay.changed())
        val item = cleared.current ?: return null
        // Out of the history again, where it went as skipped.
        history.indexOfLast { it.itemId == item.itemId }.takeIf { it >= 0 }?.let { at ->
            history.removeAt(at)
            emit(Event.HistoryItemRemoved(item.itemId))
        }
        wantPlaying = cleared.playing
        setCurrent(item.copy(result = null))
        seek(cleared.positionMs)
        return null
    }

    private fun clearAutoplay() {
        if (autoplay.clear()) emit(autoplay.changed())
    }

    /** What the last RemoveItems or ClearHistory took out and where it was, for [undoRemoveItems]. */
    private class RemovedItems(val lists: Map<ItemList, List<IndexedValue<QueueItem>>>, val at: Long) {
        val songs get() = lists.values.flatten().map { it.value }
    }

    private var removedItems: RemovedItems? = null

    private fun removeItems(member: Member, itemIds: List<String>): ErrorInfo? {
        val ids = itemIds.toSet()
        val lists = ItemList.entries.associateWith { list -> listOf(list).withIndex().filter { it.value.itemId in ids } }.filterValues { it.isNotEmpty() }
        val removed = RemovedItems(lists, clock())
        if (removed.songs.isEmpty()) return notFound()
        removed.songs.firstNotNullOfOrNull { need(member, if (it.addedBy == member.id) Permission.REMOVE_OWN else Permission.REMOVE_OTHERS) }?.let { return it }
        removedItems = removed
        for ((list, taken) in lists) {
            listOf(list).removeAll { it.itemId in ids }
            // A few songs out of the queue: just those, not the whole queue again to everyone.
            if (list == ItemList.QUEUE && taken.size <= FEW_REMOVED) taken.forEach { emit(Event.QueueItemRemoved(it.value.itemId)) }
            else emitList(list)
        }
        refillAutoplay()
        return null
    }

    private fun clearHistory(member: Member): ErrorInfo? {
        if (history.isEmpty()) return null
        needToClear(member, history, emptyList())?.let { return it }
        removedItems = RemovedItems(mapOf(ItemList.HISTORY to history.withIndex().toList()), clock())
        // Out of sight, but radio and autoplay still don't bring those songs back soon.
        cleared = (cleared + history.map { it.song.id }).takeLast(RECENT_SONGS)
        history.clear()
        emitList(ItemList.HISTORY)
        return null
    }

    private fun undoRemoveItems(member: Member): ErrorInfo? {
        val removed = removedItems?.takeIf { clock() - it.at <= CLEAR_ROOM_UNDO_MS }
            ?: return invalid("Removing songs can only be undone for ${CLEAR_ROOM_UNDO_MS / 60_000} minutes")
        needToClear(member, removed.songs, emptyList())?.let { return it }
        removedItems = null
        for ((list, items) in removed.lists) {
            val target = listOf(list)
            for ((index, item) in items) target.add(index.coerceAtMost(target.size), item)
            emitList(list)
        }
        if (current == null && queue.isNotEmpty()) {
            wantPlaying = true
            playNextFromQueue()
        }
        return null
    }

    /** Tells everyone what [list] looks like now. */
    private fun emitList(list: ItemList) = when (list) {
        ItemList.HISTORY -> emit(Event.HistoryReplaced(history.takeLast(SNAPSHOT_HISTORY)))
        ItemList.QUEUE -> emit(Event.QueueReplaced(queue.toList()))
        ItemList.AUTOPLAY -> emit(autoplay.changed())
    }

    /** Songs that shouldn't come up again soon (also from a history Start radio cleared). */
    private fun recentSongIds(): Set<String> =
        ((cleared + history.map { it.song.id }).takeLast(RECENT_SONGS) + (queue + autoplay.items + listOfNotNull(current)).map { it.song.id }).toSet()

    /** Nothing plays and nothing is queued: start what autoplay has. */
    private fun startIfIdle() {
        if (current == null && queue.isEmpty()) {
            wantPlaying = true
            playNextFromQueue()
        }
    }

    /**
     * Start radio: plays [song] now, and the queue becomes a radio from it. On the song that's
     * playing, it keeps playing (like YTM) and only the queue changes. [brought]: the radio the
     * one who starts it brought (their own account's); null: the room's. The song starts right
     * away; the room's radio follows while it plays. [follows]: the one who starts it sends their
     * own radio in a moment (another Start radio for the same song): the room doesn't look up its own.
     */
    private fun startRadio(song: Song, by: Pair<String, String>, brought: List<Song>? = null, follows: Boolean = false, clearHistory: Boolean = false) {
        val source = radio
        if (source == null && brought == null && !follows) return
        // The queue is cleared and the radio goes into autoplay, the song itself first: it plays
        // from there, so it's heard once, and the radio keeps going after it.
        autoplay.job?.cancel()
        val keepPlaying = current?.song?.id == song.id
        if (!keepPlaying) retireCurrent(QueueItemResult.SKIPPED)
        if (queue.isNotEmpty()) replaceQueue(emptyList())
        if (clearHistory && history.isNotEmpty()) {
            // Out of sight, but radio and autoplay still don't bring those songs back soon.
            cleared = (cleared + history.map { it.song.id }).takeLast(RECENT_SONGS)
            history.clear()
            emit(Event.HistoryReplaced(emptyList()))
        }
        val radioSongs = listOf(song).takeUnless { keepPlaying }.orEmpty() + brought.orEmpty().filter { it.id != song.id }
        autoplay.replace(song, by, radioSongs, QueueItemOrigin.RADIO)
        // Set before the song starts, so autoplay doesn't top itself up from it in the meantime.
        if (brought == null) autoplay.job = if (follows) waitForBroughtRadio() else loadRadio(source!!, song)
        emit(autoplay.changed())
        if (keepPlaying) return
        wantPlaying = true
        playNextFromQueue()
    }

    private fun setRadioOptions(options: RadioOptions) {
        if (options == radioOptions) return
        radioOptions = options
        emit(Event.RadioOptionsChanged(options))
    }

    /** The room's radio from [song], after it in the autoplay queue (while [song] already plays). */
    private fun loadRadio(source: OptionsRadio, song: Song): Job = scope.launch {
        val songs = runCatching { source.radio(song.id, radioOptions) }
        mutex.withLock {
            if (autoplay.job != coroutineContext[Job]) return@withLock
            autoplay.job = null
            val start = autoplay.startWhenLoaded
            autoplay.startWhenLoaded = false
            songs.onFailure { e ->
                if (e is CancellationException) throw e
                emit(Event.Notice("Couldn't start a radio from \"${song.title}\": ${e.message}"))
                refillAutoplay()
                return@withLock
            }
            val have = autoplay.items.map { it.song.id }.toSet() + listOfNotNull(current?.song?.id)
            autoplay.add(songs.getOrThrow().filter { it.id != song.id && it.id !in have }.distinctBy { it.id }, QueueItemOrigin.RADIO)
            emit(autoplay.changed())
            if (start && current == null) {
                wantPlaying = true
                playNextFromQueue()
            } else {
                // A short radio is topped up from its last song.
                refillAutoplay()
            }
        }
    }

    /** Waits a while for a radio someone brings; if it doesn't come, autoplay goes on as usual. */
    private fun waitForBroughtRadio(): Job = scope.launch {
        delay(BROUGHT_RADIO_WAIT_MS)
        mutex.withLock {
            if (autoplay.job != coroutineContext[Job]) return@withLock
            autoplay.job = null
            refillAutoplay()
        }
    }

    /** Autoplay from here: the autoplay queue becomes a radio from [song]; the queue stays. */
    private fun autoplayFromHere(song: Song, by: Pair<String, String>, brought: List<Song>? = null) {
        val source = radio
        if (source == null && brought == null) return
        autoplay.job?.cancel()
        autoplay.job = scope.launch {
            val songs = runCatching { brought ?: source!!.radio(song.id, radioOptions) }
            mutex.withLock {
                songs.onFailure { e ->
                    if (e is CancellationException) throw e
                    emit(Event.Notice("Couldn't load songs like \"${song.title}\": ${e.message}"))
                    return@withLock
                }
                val skip = recentSongIds() - autoplay.items.map { it.song.id }.toSet()
                autoplay.replace(song, by, songs.getOrThrow().filter { it.id != song.id && it.id !in skip }, QueueItemOrigin.AUTOPLAY)
                emit(autoplay.changed())
                startIfIdle()
            }
        }
    }

    /**
     * The room's own autoplay keeps to the genres the room plays (RadioOptions.keepGenres): those
     * songs first, then ones whose genre isn't known yet; songs of other genres only when that
     * leaves fewer than [AUTOPLAY_LOW]. A radio or Autoplay this someone started is left as it is.
     */
    private fun keepToGenres(songs: List<Song>): List<Song> {
        if (!radioOptions.keepGenres || autoplay.seed != null) return songs
        val played = history.takeLast(RECENT_SONGS).map { it.song } + listOfNotNull(current?.song) + queue.map { it.song }
        val genres = RoomSummaries.topGenres(played, genreOf).toSet()
        if (genres.isEmpty()) return songs
        val withGenres = songs.map(::withGenre)
        val (fits, rest) = withGenres.partition { it.genre in genres }
        val (unknown, other) = rest.partition { it.genre.isNullOrEmpty() || it.podcast != null }
        val kept = fits + unknown
        return if (kept.size >= AUTOPLAY_LOW) kept else kept + other
    }

    /** A playlist as the autoplay queue; when it runs low, the radio goes on from its last song. Called with [mutex] held. */
    private fun autoplaySongs(songs: List<Song>, by: Pair<String, String>) {
        autoplay.job?.cancel()
        autoplay.startWhenLoaded = false
        autoplay.replace(songs.first(), by, songs, QueueItemOrigin.AUTOPLAY)
        emit(autoplay.changed())
        startIfIdle()
    }

    /**
     * Keeps the autoplay queue topped up while the queue is (nearly) empty: a radio from the
     * last song that will play. Called with [mutex] held.
     */
    private fun refillAutoplay() {
        val source = radio ?: return
        // Repeating the queue, the autoplay queue never plays: no need for more songs.
        if (repeat == RepeatMode.QUEUE) return
        if (!autoplayActive() || autoplay.items.size >= AUTOPLAY_LOW || queue.size > 1 || autoplay.loading) return
        val first = (autoplay.items.lastOrNull() ?: queue.lastOrNull() ?: current ?: history.lastOrNull())?.song ?: return
        // After a podcast episode the room stops, like a podcast app: a music radio from it makes no sense.
        if (first.podcast != null) return
        // If a radio only has songs we just heard, try one from a few other recent songs.
        val recentMusic = history.takeLast(RECENT_SONGS).map { it.song }.filter { it.podcast == null }
        val seeds = (listOf(first) + recentMusic.shuffled().take(2)).distinctBy { it.id }
        autoplay.job = scope.launch {
            var songs: Result<List<Song>> = Result.success(emptyList())
            for (seed in seeds) {
                songs = runCatching { source.radio(seed.id, radioOptions) }
                val skip = mutex.withLock { recentSongIds() }
                if (songs.isFailure || songs.getOrThrow().any { it.id !in skip }) break
            }
            mutex.withLock {
                val start = autoplay.startWhenLoaded
                autoplay.startWhenLoaded = false
                songs.onFailure { e ->
                    if (e is CancellationException) throw e
                    // Only worth a message when the music stops because of it.
                    if (start) emit(Event.Notice("Autoplay couldn't find more songs: ${e.message}"))
                    return@withLock
                }
                if (!autoplayActive()) return@withLock
                val skip = recentSongIds()
                val fresh = keepToGenres(songs.getOrThrow().filter { it.id !in skip }.distinctBy { it.id })
                if (fresh.isEmpty()) return@withLock
                autoplay.add(fresh)
                emit(autoplay.changed())
                if (start && current == null) {
                    wantPlaying = true
                    playNextFromQueue()
                }
            }
        }
    }

    // --- helpers ----------------------------------------------------------------------

    /**
     * Whether those playing the room look [song] up themselves, with their own module
     * ([OwnLookups]). [first]: everyone playing does, before the room's link, and no speaker
     * plays it, so the host needn't look it up at all. Otherwise: at least one of them can,
     * after the host's lookup failed.
     */
    private fun listenersLookUp(song: Song, first: Boolean): Boolean {
        if (!song.id.startsWith("ytm:")) return false
        val listeners = members.values.filter { (it.online || it.heldUntil != null) && it.listening }
        if (!first) return listeners.any { it.ownLookups != OwnLookups.NONE }
        val speakers = outputs.active.isNotEmpty() || members.values.any { (it.online || it.heldUntil != null) && it.speakers.isNotEmpty() }
        return !speakers && listeners.isNotEmpty() && listeners.all { it.ownLookups == OwnLookups.FIRST }
    }

    /**
     * The room's link for a song its listeners look up themselves: the host's proxy
     * (`/api/audio/…`), which looks it up only for a player or speaker that asks for it.
     */
    private fun ownLookupLink(songId: String) = "/api/audio/" + URLEncoder.encode(songId, "UTF-8")

    private fun playbackStatus() = PlaybackStatus(
        playing = playingNow(),
        positionMs = position(),
        hostTimeMs = clock(),
        starting = startGate.waiting,
        speed = playback.rate,
        loading = wantPlaying && current != null && streamUrl == null,
    )

    /** How fast [item] plays: an episode at the room's episode speed, music at 1. */
    private fun speedOf(item: QueueItem?): Double {
        val podcast = item?.song?.podcast ?: return 1.0
        return podcastSpeeds[podcast.id] ?: episodeSpeed
    }

    private fun snapshot() = RoomState(
        room = info,
        participants = members.values.map { it.toParticipant() },
        queue = queue.toList(),
        history = history.takeLast(SNAPSHOT_HISTORY),
        nowPlaying = current?.let { NowPlaying(it, streamUrl) },
        playback = playbackStatus(),
        outputs = outputs.infos(),
        roles = roles.all,
        settings = settings,
        bans = banInfos(),
        autoplay = autoplay.items.toList(),
        autoplaySeed = autoplay.seed,
        radioOptions = radioOptions,
        migration = migration,
        adminless = adminless,
        sourceBlock = sourceBlock,
        repeat = repeat,
        skipVotes = skipVotes(),
    )

    private fun newItem(song: Song, member: Member) =
        QueueItem(Ids.short(), withGenre(song), member.id, member.name, clock(), result = null)

    private fun emit(event: Event) {
        val message = ServerMessage.EventMessage(++seq, event)
        isPlaying = wantPlaying
        for (member in members.values) member.send(message)
        for (listener in changeListeners) listener()
        if (event is Event.QueueItemsAdded || event is Event.QueueItemMoved || event is Event.QueueItemRemoved || event is Event.QueueReplaced) warmUpNext()
    }

    /**
     * A new song is next (added to play next, moved up): its stream is looked up now, while
     * this one plays, instead of when this one ends. Once per song.
     */
    private fun warmUpNext() {
        if (warmUpPending) return
        warmUpPending = true
        // Once the change at hand is done (a jump takes the songs before it off one by one):
        // only the song that ends up next, not each one on the way.
        scope.launch {
            val next = mutex.withLock {
                warmUpPending = false
                val next = queue.firstOrNull()?.song
                if (next == null || streamUrl == null || next.id == warmedUp || listenersLookUp(next, first = true)) return@launch
                warmedUp = next.id
                next
            }
            warm(next)
        }
    }

    /**
     * YouTube's bot check refused the current [item], in the host's lookup or in those of
     * everyone playing: the room pauses on it and tries again by itself, or skips it while only
     * saved songs play ([SourceBlock.savedOnly]).
     */
    private fun refused(item: QueueItem, message: String?, retryAtMs: Long?) {
        // The next try gets the song anew and waits for the players again.
        streamUrl = null
        val new = sourceBlock == null
        if (new) resumeAfterBlock = wantPlaying
        blocked(item.song.id, retryAtMs)
        if (sourceBlock?.savedOnly != true) {
            // Once (older apps show only this; newer ones the icon too).
            if (new) emit(Event.Notice("Paused: $message"))
            pausePlayback()
            return
        }
        // Play saved songs meanwhile: on to the next, unless none comes up.
        if (++skippedUnsaved >= MAX_UNSAVED_SKIPS) {
            skippedUnsaved = 0
            emit(Event.Notice("No saved songs coming up: paused until YouTube lets songs through again"))
            pausePlayback()
            return
        }
        retireCurrent(QueueItemResult.SKIPPED)
        playNextFromQueue()
    }

    /** The current song really is there (its lookup worked): the one YouTube refused ends the block. */
    private fun gotSong() {
        skippedUnsaved = 0
        if (current?.song?.id == blockedSong) unblocked()
    }

    /** YouTube's bot check refused [songId]: the icon, and another try at its retry time. */
    private fun blocked(songId: String, retryAtMs: Long?) {
        blockedSong = songId
        val retryAt = retryAtMs?.takeIf { it > clock() } ?: (clock() + BLOCK_RETRY_MS)
        sourceBlock = SourceBlock(retryAt, savedOnly = sourceBlock?.savedOnly == true)
        emit(Event.SourceBlockChanged(sourceBlock))
        unblockJob?.cancel()
        val at = sourceBlock!!.retryAtMs
        unblockJob = scope.launch {
            delay((at - clock()).coerceAtLeast(0) + 1_000)
            tryUnblock(now = false)
        }
    }

    /** YouTube answers again: the icon goes. */
    private fun unblocked() {
        if (sourceBlock == null) return
        sourceBlock = null
        blockedSong = null
        skippedUnsaved = 0
        unblockJob?.cancel()
        emit(Event.SourceBlockChanged(null))
    }

    /**
     * Asks YouTube again for the song its bot check refused ([now]: *Try again now*, also while
     * the source pauses lookups). The song still playing: it plays once it works, if the music
     * was playing; otherwise only asked (a saved song plays meanwhile). Called without [mutex].
     */
    private suspend fun tryUnblock(now: Boolean) {
        val songId = mutex.withLock {
            if (sourceBlock == null) return
            val item = current
            if (item != null && item.song.id == blockedSong && streamUrl == null && resolveJob?.isActive != true) {
                if (resumeAfterBlock && !wantPlaying) {
                    wantPlaying = true
                    playback.resume()
                    emitPlayback()
                }
                // Paused, and the listeners look it up themselves: pressing play finds out.
                if (!wantPlaying && listenersLookUp(item.song, first = true)) return unblocked()
                resolve(item, tryNow = now)
                return
            }
            blockedSong ?: return
        }
        val result = runCatching { if (now) withContext(TryAgainNow) { streams.resolve(songId) } else streams.resolve(songId) }
        mutex.withLock {
            if (sourceBlock == null || blockedSong != songId) return
            when (val e = result.exceptionOrNull()) {
                is CancellationException -> throw e
                is SourceBlocked -> blocked(songId, e.retryAtMs)
                // It plays, or fails for its own reasons: YouTube answers again.
                else -> unblocked()
            }
        }
    }

    private suspend fun warm(song: Song) {
        // Nobody needs it for minutes: after what people are looking at (docs: urgency).
        runCatching { withContext(Urgency.SOON) { streams.resolveStream(song.id) } }
            .onFailure { if (it !is CancellationException) log.info("Room {}: warming up the next song {} failed: {}", code, song.id, it.message) }
    }

    private fun invalid(message: String) = ErrorInfo(ErrorCode.INVALID, message)

    private fun notFound() = ErrorInfo(ErrorCode.NOT_FOUND, "Not in the queue")

    companion object {
        private val log = LoggerFactory.getLogger(Room::class.java)
        /** This many wrong passwords within [PASSWORD_WINDOW_MS] lock new tries for [PASSWORD_LOCK_MS]. */
        const val PASSWORD_MAX_FAILURES = 5
        const val PASSWORD_WINDOW_MS = 10 * 60_000L
        const val PASSWORD_LOCK_MS = 10 * 60_000L
        const val MAX_NAME_LENGTH = 32
        const val MAX_URL_LENGTH = 300
        /** A clone's queue (and autoplay queue) keeps at most this many songs. */
        const val MAX_CLONE_QUEUE = 1000
        /** How many podcasts' speeds a room remembers. */
        const val MAX_PODCAST_SPEEDS = 100
        /** The room waits at most this long for its only player to get data again after a stall. */
        const val STALL_WAIT_MS = 30_000L
        const val MAX_MIGRANTS = 200
        /** Party screens one room can have. */
        const val MAX_SCREENS = 5
        /** Speakers one person plays the room on near their phone ([Command.SetSpeakers]). */
        const val MAX_SPEAKERS = 10
        const val SCREEN_NAME = "Party screen"
        /** A radio someone brings ([Command.StartRadio.songs]) keeps at most this many songs. */
        const val MAX_BROUGHT_RADIO = 100
        /** How long a room waits for a radio someone said they'd bring ([Command.StartRadio.follows]). */
        const val BROUGHT_RADIO_WAIT_MS = 15_000L
        /** The last listening device disconnected this long ago: the music pauses (a reload isn't leaving). */
        const val GONE_PAUSE_MS = 60_000L
        const val PREVIOUS_RESTART_MS = 3_000L
        const val SNAPSHOT_HISTORY = 200
        /** Up to this many songs taken out of the queue at once are sent one by one; more: the whole queue. */
        private const val FEW_REMOVED = 20
        const val SAVED_HISTORY = 500
        /** A speaker moving to the next song this close to the end means the song finished. */
        const val END_GRACE_MS = 5_000L
        /** A stream length this close to the listed one is the same; no need to update it. */
        const val DURATION_TOLERANCE_MS = 1_500L
        /** A player's length ([Command.PlayerReady.durationMs]) is taken unless it's this close already. */
        const val PLAYER_LENGTH_TOLERANCE_MS = 250L
        /** A player's end ([Command.PlayerEnded]) counts only this close to the room's own position. */
        const val PLAYER_END_MATCH_MS = 5_000L
        /**
         * At a song's length, how long the room waits for a PlayerEnded from players that send
         * one ([Member.endsSongs]): a player listening alone may be up to 1.5 s behind (it
         * doesn't jump for less, sync.ts `ALONE_TOLERANCE_MS`).
         */
        const val PLAYER_END_WAIT_MS = 1_500L

        /** Songs that fail to load in a row before the room pauses instead of skipping on. */
        const val MAX_FAILED_IN_A_ROW = 3
        /** YouTube's bot check without a time to try again: the room tries after this long. */
        const val BLOCK_RETRY_MS = 2 * 60_000L
        /** A player's bot check pause ([Command.PlayerReady.blockedForMs]) is waited for at most this long. */
        const val MAX_PLAYER_BLOCK_MS = 10 * 60_000L
        private const val BLOCKED_PLAYERS = "YouTube is blocking requests from the network of the devices playing here (bot check)."
        /** Play saved songs meanwhile: songs skipped in a row (none saved) before the room pauses. */
        const val MAX_UNSAVED_SKIPS = 25
        /** Episodes resume from where they were left after this much... */
        const val RESUME_MIN_MS = 30_000L
        /** ...unless less than this was left. */
        const val RESUME_END_MS = 60_000L
        const val MAX_EPISODE_POSITIONS = 200
        /** Fetch more autoplay songs when fewer than this are left. */
        const val AUTOPLAY_LOW = 5
        /** Radio songs don't repeat anything from the last this many songs. */
        const val RECENT_SONGS = 50
        /** Repeat queue plays at most this many songs again. */
        const val MAX_REPEAT_RUN = 500
        /** Earlier codes a room keeps leading to. */
        const val MAX_FORMER_CODES = 10

        /** Brings back a room saved with [save]. */
        fun restore(
            saved: SavedRoom,
            streams: StreamResolver,
            scope: CoroutineScope,
            onInfoChanged: () -> Unit = {},
            onOwnerChanged: (oldAccount: String?, oldSyncId: String?) -> Unit = { _, _ -> },
            radio: OptionsRadio? = null,
            bookmarks: EpisodeBookmarks? = null,
            /** The code here, when it's not [SavedRoom.code] (a room that moved here, whose code was taken). */
            code: String = saved.code,
            /** The epoch here: one more when it moved here. */
            epoch: Int = saved.epoch,
            clock: () -> Long = System::currentTimeMillis,
        ) = Room(
            code, saved.name, saved.ownerToken, saved.visibility, streams, scope, saved.ownerAccount, radio = radio,
            onInfoChanged = onInfoChanged, onOwnerChanged = onOwnerChanged, bookmarks = bookmarks, clock = clock,
            // Rooms saved before syncing get their ID now.
            syncId = saved.syncId ?: saved.ownerAccount?.let { Ids.token() },
            epoch = epoch,
        ).apply { restore(saved) }
    }
}

/** A party screen can't be added: [error] says why. */
class ScreenRefused(val error: ErrorInfo) : Exception(error.message)
