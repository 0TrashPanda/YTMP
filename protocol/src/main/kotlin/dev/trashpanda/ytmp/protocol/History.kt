package dev.trashpanda.ytmp.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Listening history, see docs/features/music/history-and-recommendations.md. Stored on the
// account's auth server; hosts report plays there.

/** Someone you listened with. Guests by their name only; people who opted out are left out. */
@Serializable
@SerialName("ListenedWith")
data class ListenedWith(val accountId: String?, val name: String)

/** `POST /api/auth/plays` (with the account's host token): a song that finished playing in a room. */
@Serializable
@SerialName("PlayReport")
data class PlayReport(
    val song: Song,
    /** When it started, ms since the epoch. */
    val playedAt: Long,
    /** How much of it was heard, in ms. */
    val heardMs: Long,
    val skipped: Boolean,
    val roomCode: String,
    val roomName: String,
    val addedByMe: Boolean,
    val addedByName: String,
    val listenedWith: List<ListenedWith>,
    /** Others were in the room (also those who opted out of being named). */
    val shared: Boolean,
)

/** One entry of your history. */
@Serializable
@SerialName("HistoryEntry")
data class HistoryEntry(
    val id: String,
    val song: Song,
    val playedAt: Long,
    val heardMs: Long,
    val skipped: Boolean,
    val roomName: String,
    val addedByMe: Boolean,
    val addedByName: String,
    val listenedWith: List<ListenedWith>,
    val shared: Boolean,
    /** Imported from Google Takeout (a play in YouTube Music itself). */
    val imported: Boolean = false,
)

/**
 * `GET /api/account/history?before=&limit=&q=`, newest first. Also for the pages of your
 * phone's app and of rooms on other hosts (see docs/implementation/auth.md#your-history-on-other-pages).
 */
@Serializable
@SerialName("HistoryPage")
data class HistoryPage(val plays: List<HistoryEntry>, val more: Boolean)

/**
 * `GET /api/account/history/often?days=&min=&limit=`: the songs you played (and didn't skip) at
 * least `min` times in the last `days`, most played first. With `&fade=&perArtist=&tz=` (Home's
 * *Listen again*): a point for each day a song was played on, on at least `min` days, worth half
 * after `fade` days; at most `perArtist` songs of an artist. A server from before `fade` ignores
 * it and counts plays. Music only, no podcast episodes. Reached like [HistoryPage].
 */
@Serializable
@SerialName("PlayedOften")
data class PlayedOften(val songs: List<Song>)

/** `GET`/`PUT /api/account/settings` */
@Serializable
@SerialName("AccountSettings")
data class AccountSettings(
    /** Keep a listening history. */
    val tracking: Boolean,
    /** Don't name me in other people's history. Applies to rooms you join after changing it. */
    val hideFromOthers: Boolean,
    /** Opening one of your rooms on a host where it doesn't live (each room can override it). */
    val openElsewhere: RoomOpenMode = RoomOpenMode.ASK,
    /** Rooms you create start with your default password (set with `PUT /api/account/room-password`). */
    val hasRoomPassword: Boolean = false,
    /** Which of your listening radio and Find similar learn from (the song graph). */
    val historyRadio: HistoryRadio = HistoryRadio.ALL,
    /**
     * Joining a room on one of your own phones (one the server knows is yours, see
     * docs/implementation/auth.md#your-own-phones) goes straight in, with your YouTube Music and
     * history, without the `/connect` question.
     */
    val ownDevicesWithoutAsking: Boolean = true,
)

/** Which of your listening the song graph uses for your radio. */
@Serializable
@SerialName("HistoryRadio")
enum class HistoryRadio {
    /** Not your own listening (what everyone on the server listens to still counts). */
    @SerialName("off") OFF,

    /** Only your solo rooms. */
    @SerialName("solo") SOLO,

    /** Solo rooms and parties (parties count a bit less). */
    @SerialName("all") ALL,
}

/** `PUT /api/account/room-password`: your default room password, or none (null). */
@Serializable
@SerialName("RoomPasswordRequest")
data class RoomPasswordRequest(val password: String?)

/** How far you got in a podcast episode (kept on your account's auth server, see docs/features/ui/README.md#podcasts-). */
@Serializable
@SerialName("EpisodeProgress")
data class EpisodeProgress(
    /** The episode's song ID. */
    val id: String,
    /** Where you stopped, in ms (0 when played or not started). */
    val positionMs: Long,
    val durationMs: Long,
    /** Heard to the end (or marked played). */
    val played: Boolean,
)

/**
 * `POST /api/auth/episodes` (a host, with the account's host token): where the account is in an
 * episode, when it's paused, skipped or ends in a room.
 */
@Serializable
@SerialName("EpisodeProgressReport")
data class EpisodeProgressReport(val id: String, val positionMs: Long, val durationMs: Long)

/** `GET /api/account/episodes?ids=…`: the progress of those episodes that have some. */
@Serializable
@SerialName("EpisodeProgressList")
data class EpisodeProgressList(val episodes: List<EpisodeProgress>)

/** `PUT /api/account/episodes/{id}`: mark an episode played or unplayed. */
@Serializable
@SerialName("MarkEpisodeRequest")
data class MarkEpisodeRequest(val played: Boolean)

/** Which plays a [Recap] counts. */
@Serializable
@SerialName("RecapKind")
enum class RecapKind {
    @SerialName("all") ALL,
    @SerialName("solo") SOLO,
    @SerialName("party") PARTY,
}

/** A song in a [Recap] with how often it counted, and minutes heard. */
@Serializable
@SerialName("RecapSong")
data class RecapSong(val song: Song, val plays: Int, val minutes: Long)

/** An artist, album, genre, podcast or person in a [Recap]; [song] is the one heard most (for its picture). */
@Serializable
@SerialName("RecapCount")
data class RecapCount(val name: String, val plays: Int, val minutes: Long, val song: Song? = null, val id: String? = null)

/** One calendar month of a [Recap]: minutes and its song. */
@Serializable
@SerialName("RecapMonth")
data class RecapMonth(
    /** `yyyy-MM`. */
    val month: String,
    val minutes: Long,
    val top: Song? = null,
)

/** The song played most in one day. */
@Serializable
@SerialName("RecapObsession")
data class RecapObsession(val song: Song, val plays: Int, /** `yyyy-MM-dd` */ val day: String)

/** The most days in a row with music. */
@Serializable
@SerialName("RecapStreak")
data class RecapStreak(val days: Int, /** `yyyy-MM-dd` */ val from: String, val to: String)

/** A song left alone for [gapDays], then played again (from [back]) [plays] times in the period. */
@Serializable
@SerialName("RecapComeback")
data class RecapComeback(val song: Song, val gapDays: Int, val back: Long, val plays: Int)

/** The longest stretch of listening with others in one room (a gap of over an hour ends it). */
@Serializable
@SerialName("RecapParty")
data class RecapParty(val roomName: String, val start: Long, val end: Long, val minutes: Long, val people: Int, val songs: List<Song>)

/** Someone you listened with, how long, and what you played most together. */
@Serializable
@SerialName("RecapBuddy")
data class RecapBuddy(val name: String, val accountId: String? = null, val minutes: Long, val song: Song? = null, val artist: String? = null)

/** A song someone else added in a party that you then played on your own. */
@Serializable
@SerialName("RecapFound")
data class RecapFound(val song: Song, val addedByName: String, val laterPlays: Int)

/** The period before, as long as this one: top artists then, and what changed. */
@Serializable
@SerialName("RecapCompare")
data class RecapCompare(
    val minutes: Long,
    /** In your top 5 now, lower or absent before (with the place before; 0: not in the top 50). */
    val risen: List<RecapRise>,
    /** In the top 5 before, not in the top 50 now. */
    val dropped: List<String>,
)

@Serializable
@SerialName("RecapRise")
data class RecapRise(val name: String, val before: Int, val now: Int)

/**
 * `GET /api/account/history/recap?from=&to=&tz=&kind=&imports=&minHeard=`: your history from
 * `from` to `to` (ms) added up, days and hours in time zone `tz` (IANA). Reached like
 * [HistoryPage]. See docs/features/music/history-and-recommendations.md#recap. A part is null
 * or empty when there's too little for it.
 */
@Serializable
@SerialName("Recap")
data class Recap(
    val from: Long,
    val to: Long,
    /** The first play in your whole history (null: none). "New to you" only reaches back to it. */
    val historySince: Long? = null,
    /** All of it, music and podcasts. */
    val minutes: Long = 0,
    val podcastMinutes: Long = 0,
    /** Plays that counted (music). */
    val plays: Int = 0,
    val songs: Int = 0,
    val artists: Int = 0,
    /** Songs and artists you first heard in this period. */
    val newSongs: Int = 0,
    val newArtists: Int = 0,
    /** Share of music plays skipped (0..1). */
    val skipRate: Double = 0.0,
    val days: Int = 0,
    val topSongs: List<RecapSong> = emptyList(),
    val topArtists: List<RecapCount> = emptyList(),
    val topAlbums: List<RecapCount> = emptyList(),
    val topGenres: List<RecapCount> = emptyList(),
    val podcasts: List<RecapCount> = emptyList(),
    val months: List<RecapMonth> = emptyList(),
    /** Minutes per hour of the day, 0-23. */
    val hours: List<Long> = emptyList(),
    val obsession: RecapObsession? = null,
    val streak: RecapStreak? = null,
    /** Played most between midnight and 5, and between 5 and 10. */
    val nightSong: RecapSong? = null,
    val morningSong: RecapSong? = null,
    val comeback: RecapComeback? = null,
    val firstSong: Song? = null,
    val firstSongAt: Long? = null,
    /** When you first heard your number one (as far as your history goes). */
    val numberOneSince: Long? = null,
    val lastPeriod: RecapCompare? = null,
    val soloMinutes: Long = 0,
    val partyMinutes: Long = 0,
    val soloTop: List<RecapSong> = emptyList(),
    val partyTop: List<RecapSong> = emptyList(),
    val biggestParty: RecapParty? = null,
    val buddies: List<RecapBuddy> = emptyList(),
    val found: List<RecapFound> = emptyList(),
)
