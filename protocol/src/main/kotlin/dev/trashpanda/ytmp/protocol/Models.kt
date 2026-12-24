package dev.trashpanda.ytmp.protocol

import kotlin.math.abs
import kotlin.math.round
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Bumped on every incompatible protocol change. Client and host must match. */
const val PROTOCOL_VERSION = 1

/** How long (ms) a Clear room can be undone ([Command.UndoClearRoom]). */
const val CLEAR_ROOM_UNDO_MS = 120_000L

@Serializable
@SerialName("ArtistRef")
data class ArtistRef(
    val id: String?,
    val name: String,
)

@Serializable
@SerialName("AlbumRef")
data class AlbumRef(
    val id: String?,
    val name: String,
)

@Serializable
@SerialName("Thumbnail")
data class Thumbnail(
    val url: String,
    val width: Int,
    val height: Int,
)

/**
 * A song as returned by a source module. [id] is namespaced, e.g. `ytm:dQw4w9WgXcQ`.
 * Podcast episodes are songs too, with [podcast] set.
 */
@Serializable
@SerialName("Song")
data class Song(
    val id: String,
    val title: String,
    val artists: List<ArtistRef>,
    val album: AlbumRef?,
    val durationMs: Long,
    val thumbnails: List<Thumbnail>,
    val explicit: Boolean = false,
    /** The podcast this is an episode of; null for music. */
    val podcast: PodcastRef? = null,
    /** The song's genre (docs/implementation/sources/genres.md), when the host knows it; null: not (yet). */
    val genre: String? = null,
)

@Serializable
@SerialName("PodcastRef")
data class PodcastRef(val id: String, val name: String)

@Serializable
@SerialName("QueueItemResult")
enum class QueueItemResult {
    @SerialName("played") PLAYED,
    @SerialName("skipped") SKIPPED,
}

/** Where a queue item came from. */
@Serializable
@SerialName("QueueItemOrigin")
enum class QueueItemOrigin {
    @SerialName("manual") MANUAL,

    /** Start radio */
    @SerialName("radio") RADIO,

    /** The autoplay queue */
    @SerialName("autoplay") AUTOPLAY,
}

/** One entry in the queue, the history or "now playing". */
@Serializable
@SerialName("QueueItem")
data class QueueItem(
    val itemId: String,
    val song: Song,
    val addedBy: String,
    val addedByName: String,
    val addedAt: Long,
    val result: QueueItemResult? = null,
    val origin: QueueItemOrigin = QueueItemOrigin.MANUAL,
)

@Serializable
@SerialName("Participant")
data class Participant(
    val id: String,
    val name: String,
    val isOwner: Boolean,
    val online: Boolean,
    val listening: Boolean,
    /** `username@issuer`, or null for a guest. */
    val accountId: String? = null,
    val roleId: String = "",
    /** Per-person overrides on top of the role. */
    val allow: List<Permission> = emptyList(),
    val deny: List<Permission> = emptyList(),
    /**
     * Recognises this person in a clone of the room ([Migrant.tag]): a hash of their own
     * migration key ([ServerMessage.Welcome.migrationKey]), which only they get.
     */
    val tag: String = "",
    /** A party screen (a TV showing the room): it only watches, and doesn't count as a person here. */
    val screen: Boolean = false,
    /** Speakers near their phone that they play the room on ([Command.SetSpeakers]). */
    val speakers: List<String> = emptyList(),
    /**
     * How loud [speakers] play (0–1, the loudest of them), as the phone last said
     * ([Command.SetSpeakersVolume]); null: none, or it didn't say (an older app).
     */
    val speakersVolume: Double? = null,
    /**
     * Counts the times someone else here set [speakersVolume] (the room volume): the phone turns
     * its speakers to it when this goes up, keeping how loud they are next to each other.
     */
    val speakersVolumeChanges: Int = 0,
    /** Which device this is, e.g. "Pixel 8" or "Firefox on Windows" ([ClientMessage.Hello.device]); empty: it didn't say. */
    val device: String = "",
    /** This device's own volume (0–1), as it last said ([Command.SetDeviceVolume]); null: it didn't say. */
    val volume: Double? = null,
    /**
     * Counts the times [volume] was set from another device of the same account: the device
     * turns its volume to [volume] when this goes up.
     */
    val volumeChanges: Int = 0,
    /** Your other devices may switch its "Play here" on and off ([Command.SetRemotePlay]). */
    val remotePlay: Boolean = false,
    /** It can start sound now without a tap ([Command.SetRemotePlay]). */
    val canStartSound: Boolean = false,
    /**
     * "Play here" on or off, as another device of the same account last asked
     * ([Command.SetDeviceListening]): the device does so when [listenRequests] goes up.
     */
    val listenRequest: Boolean = false,
    val listenRequests: Int = 0,
)

@Serializable
@SerialName("PlaybackStatus")
data class PlaybackStatus(
    val playing: Boolean,
    /** Position at [hostTimeMs]. While playing, the position moves on from there. */
    val positionMs: Long,
    val hostTimeMs: Long,
    /**
     * A new song is loading on the players: [playing] is false until they all have it (or a
     * few seconds passed), then everyone starts it together from [positionMs]. Show it as playing.
     */
    val starting: Boolean = false,
    /**
     * How fast it plays: the position moves on [speed] ms per ms. Only a podcast episode plays
     * at another speed than 1 (the room's episode speed, [Command.SetSpeed]).
     */
    val speed: Double = 1.0,
    /**
     * The song should play, but its stream is still being looked up: [playing] is false until
     * it's there. Show it as playing (and loading), not as paused.
     */
    val loading: Boolean = false,
)

/** The speeds to pick from for episodes ([Command.SetSpeed]); one in between can be typed. */
val EPISODE_SPEEDS = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0)

/** The slowest and fastest an episode can play (what Chromecasts can), in steps of [EPISODE_SPEED_STEP]. */
const val MIN_EPISODE_SPEED = 0.5
const val MAX_EPISODE_SPEED = 2.0
const val EPISODE_SPEED_STEP = 0.05

/** [speed] is one a room can play episodes at: [MIN_EPISODE_SPEED]–[MAX_EPISODE_SPEED], a whole number of steps. */
fun isEpisodeSpeed(speed: Double): Boolean {
    val steps = speed / EPISODE_SPEED_STEP
    return speed in MIN_EPISODE_SPEED..MAX_EPISODE_SPEED && abs(steps - round(steps)) < 1e-6
}

@Serializable
@SerialName("NowPlaying")
data class NowPlaying(
    val item: QueueItem,
    /**
     * Direct stream URL, or a path on the room's host (`/api/audio/…`) for a song it has cached,
     * or null while the host is still resolving it.
     */
    val streamUrl: String?,
)

@Serializable
@SerialName("RoomVisibility")
enum class RoomVisibility {
    /** Anyone who can reach the host and has the code can join. */
    @SerialName("public") PUBLIC,

    /** A solo room: only the device that hosts it can join. */
    @SerialName("private") PRIVATE,
}

@Serializable
@SerialName("RoomInfo")
data class RoomInfo(
    val code: String,
    val name: String,
    val visibility: RoomVisibility,
    /** Joining needs a password ([ClientMessage.Hello.password]). */
    val hasPassword: Boolean = false,
    /** What the room sounds like, for room lists; only in `GET /api/rooms` and `GET /api/rooms/{code}`. */
    val summary: RoomSummary? = null,
)

/**
 * What a room sounds like, so a room list can show it without a name
 * (docs/features/rooms/room-lifecycle.md#the-room-list): the covers of its last songs and the artists
 * it plays most, from what just played and what's up next.
 */
@Serializable
@SerialName("RoomSummary")
data class RoomSummary(
    /** Cover images of the last songs (the one playing first), at most 4, all different. */
    val covers: List<String> = emptyList(),
    /** The artists (or podcasts) it plays most right now, at most 3. */
    val artists: List<String> = emptyList(),
    /** "Title · Artist" of the song it's on, or the last one it played. */
    val song: String? = null,
    /** [song] is playing now. */
    val playing: Boolean = false,
    /** The genres it plays most right now, at most 2 (docs/implementation/sources/genres.md); empty when too few songs have one. */
    val genres: List<String> = emptyList(),
    /** No artist stands out (the top one is at most a quarter of its songs): a list names it after [genres]. */
    val mixed: Boolean = false,
)

@Serializable
@SerialName("OutputKind")
enum class OutputKind {
    @SerialName("chromecast") CHROMECAST,
    @SerialName("sonos") SONOS,
    /** MPD (Music Player Daemon), e.g. on a Raspberry Pi with a speaker. */
    @SerialName("mpd") MPD,
    /** A room of a multi-room amplifier, fed by a player (an MPD) that other zones may share. */
    @SerialName("zone") ZONE,
    /** A TV with only the YouTube app (no Chromecast): the host remote-controls that app. */
    @SerialName("youtube_tv") YOUTUBE_TV,
}

/** A speaker or TV the host can play the room on. */
@Serializable
@SerialName("OutputInfo")
data class OutputInfo(
    val id: String,
    val name: String,
    val kind: OutputKind,
    /** The room is playing on it. */
    val active: Boolean,
    /** 0.0–1.0, or null if unknown (not active). */
    val volume: Double?,
    /** It shows the party screen (and plays the music with it). */
    val screen: Boolean = false,
)

/**
 * Whether a player looks YouTube songs up itself, with its own module (the desktop app, a
 * browser with one), instead of playing the link the room's host looked up.
 */
@Serializable
@SerialName("OwnLookups")
enum class OwnLookups {
    /** It plays the room's link (or through the host). */
    @SerialName("none") NONE,

    /** The room's link first; its own module when that doesn't work. */
    @SerialName("fallback") FALLBACK,

    /** Its own module first: the host doesn't need to look the song up for it. */
    @SerialName("first") FIRST,
}

@Serializable
@SerialName("RepeatMode")
enum class RepeatMode {
    /** When the queue ends, the autoplay queue takes over. */
    @SerialName("off") OFF,

    /** When the queue ends, the songs it played are queued again. */
    @SerialName("queue") QUEUE,

    /** The current song plays again and again (skipping still moves on). */
    @SerialName("one") ONE,
}

/** Votes to skip the current song ([RoomSettings.voteSkip]). */
@Serializable
@SerialName("SkipVotes")
data class SkipVotes(
    /** Who voted (participant ids). */
    val voters: List<String>,
    /** Votes it takes to skip, from the people here now. */
    val needed: Int,
)

/** Full room state, sent on connect and on [ClientMessage.RequestSnapshot]. */
@Serializable
@SerialName("RoomState")
data class RoomState(
    val room: RoomInfo,
    val participants: List<Participant>,
    val queue: List<QueueItem>,
    val history: List<QueueItem>,
    val nowPlaying: NowPlaying?,
    val playback: PlaybackStatus,
    val outputs: List<OutputInfo>,
    /** Ranked, highest first. */
    val roles: List<Role> = emptyList(),
    val settings: RoomSettings = RoomSettings("", ""),
    val bans: List<BanInfo> = emptyList(),
    /** Plays when the queue runs out; refilled endlessly. */
    val autoplay: List<QueueItem> = emptyList(),
    /** The song the autoplay queue is a radio of, or null. */
    val autoplaySeed: Song? = null,
    /** How the room's radio is made (the *Radio from* chips). */
    val radioOptions: RadioOptions = RadioOptions(),
    /** Someone invited everyone to another room (a clone), or null. */
    val migration: MigrationOffer? = null,
    /** Nobody who runs the room (the owner, or someone with the top role) has been here for a while. */
    val adminless: Boolean = false,
    val repeat: RepeatMode = RepeatMode.OFF,
    /** Null when the room doesn't vote to skip (or nothing plays). */
    val skipVotes: SkipVotes? = null,
    /** YouTube's bot check stops songs that aren't saved, or null (the icon on the mini player). */
    val sourceBlock: SourceBlock? = null,
)

/**
 * YouTube's bot check stops songs that aren't saved (docs/features/music/sources.md).
 * The room tries again at [retryAtMs] by itself; [Command.TryAgainNow] tries at once.
 */
@Serializable
@SerialName("SourceBlock")
data class SourceBlock(
    /** When the room tries again (epoch ms). */
    val retryAtMs: Long,
    /** [Command.PlaySavedMeanwhile]: songs that aren't saved are skipped until it's over. */
    val savedOnly: Boolean = false,
)

/** A room people can be moved to, e.g. a clone of this one. */
@Serializable
@SerialName("MigrationTarget")
data class MigrationTarget(
    /** Its link, e.g. `https://ytmp.example.com/room/ABCD`. */
    val url: String,
    val code: String,
    val name: String,
)

@Serializable
@SerialName("MigrationMode")
enum class MigrationMode {
    /** Everyone sees a message and can follow. */
    @SerialName("invite") INVITE,

    /** Everyone is moved; this room empties. */
    @SerialName("forced") FORCED,
}

@Serializable
@SerialName("MigrationOffer")
data class MigrationOffer(
    val target: MigrationTarget,
    val mode: MigrationMode,
    /** Who sent it. */
    val fromName: String,
)

/**
 * Someone from the room a clone was made of: whoever comes with the key behind [tag] gets
 * this name, role and id back (so their songs are still theirs).
 */
@Serializable
@SerialName("Migrant")
data class Migrant(
    val tag: String,
    /** Their participant id in the old room. */
    val id: String,
    val name: String,
    val roleId: String,
    val accountId: String? = null,
    val allow: List<Permission> = emptyList(),
    val deny: List<Permission> = emptyList(),
)

/** What a clone starts with: a copy of another room, as its page saw it. */
@Serializable
@SerialName("RoomClone")
data class RoomClone(
    val queue: List<QueueItem>,
    val history: List<QueueItem>,
    val current: QueueItem? = null,
    val positionMs: Long = 0,
    val autoplay: List<QueueItem> = emptyList(),
    val autoplaySeed: Song? = null,
    val roles: List<Role> = emptyList(),
    val settings: RoomSettings? = null,
    val migrants: List<Migrant> = emptyList(),
)

/** A song's lyrics (`GET /api/lyrics`). */
@Serializable
@SerialName("Lyrics")
data class Lyrics(
    /** The whole text, a line per line. */
    val plain: String,
    /** Each line with when it starts, when the lyrics are timed; null: only [plain]. */
    val synced: List<LyricLine>?,
    /** Where they're from, to credit it: "LRCLIB", "YouTube Music (LyricFind)". */
    val source: String,
)

@Serializable
@SerialName("LyricLine")
data class LyricLine(val timeMs: Long, val text: String)

/**
 * `POST /api/auth/genres` (a phone, with the account's host token): the server's list of songs'
 * genres, shared by all the owner's devices (docs/implementation/sources/genres.md).
 */
@Serializable
@SerialName("GenreExchange")
data class GenreExchange(
    /** Genres the device looked up itself, by song ID ("": none found), for the list. */
    val found: Map<String, String> = emptyMap(),
    /** Song IDs whose genre the device wants. */
    val wanted: List<String> = emptyList(),
)

/** The answer: the genres of [GenreExchange.wanted] that the list has ("": none found); others aren't known yet. */
@Serializable
@SerialName("GenreAnswer")
data class GenreAnswer(val genres: Map<String, String> = emptyMap())
