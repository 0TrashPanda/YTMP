package dev.trashpanda.ytmp.server

import dev.trashpanda.ytmp.host.GraphCopyAnswer
import dev.trashpanda.ytmp.host.GraphCopyStore
import dev.trashpanda.ytmp.host.decodeJsonStream
import dev.trashpanda.ytmp.protocol.ArtistRef
import dev.trashpanda.ytmp.core.GraphLinks
import dev.trashpanda.ytmp.protocol.GraphFull
import dev.trashpanda.ytmp.protocol.GraphTuning
import dev.trashpanda.ytmp.protocol.HistoryRadio
import dev.trashpanda.ytmp.protocol.PlayReport
import dev.trashpanda.ytmp.protocol.ProtocolJson
import dev.trashpanda.ytmp.protocol.RadioOptions
import dev.trashpanda.ytmp.protocol.RadioWay
import dev.trashpanda.ytmp.protocol.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.encodeToStream
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.system.exitProcess

/**
 * The parts of the song graph's bench, each run in a Java of its own by tools/graph-bench/bench.py:
 * `<part> <database> [file]`. Each prints lines `name<TAB>value`.
 */
fun main(args: Array<String>) {
    val file = File(args[1])
    when (args[0]) {
        "make" -> makeData(file, args[2].toInt(), SHAPES.getValue(args[3]))
        "prepare" -> prepare(file)
        "gate-graph" -> Bench(file).use { it.dump("graph"); it.answers(File(args[2])) }
        "gate-rebuild" -> Bench(file).use { it.graph.rebuild(); it.groupsAgain(); it.dump("rebuilt"); it.answers(File(args[2])) }
        "gate-learn" -> Bench(file).use { it.learn(); it.dump("learned", groups = false); it.graph.rebuild(); it.dump("learned, rebuilt", groups = false) }
        "gate-copy" -> Bench(file).use { it.copy(File(args[2]), File(args[3])) }
        "memory-make" -> Bench(file).use { b -> peak("memory make") { b.graph.full(b.accounts.first(), HistoryRadio.ALL, GraphTuning()).writeGzip(OutputStream.nullOutputStream()) } }
        "memory-load" -> peak("memory load") { check(copyStore(file, emptyList(), null).status().links > 0) }
        "time" -> Bench(file).use { it.times() }
        "time-rebuild" -> Bench(file).use { b -> Times("rebuild").let { t -> repeat(if (args.size > 2) 1 else 2) { t { b.graph.rebuild() } }; t.say() } }
        "time-copy" -> timeCopy(answer = file, File(args[2]))
        "time-phone" -> Bench(file).use { it.timePhone(File(args[2])) }
        else -> error("Unknown part ${args[0]}")
    }
    // The graph's own thread and the database may still be there.
    System.out.flush()
    exitProcess(0)
}

/** The database in [file], or the PostgreSQL one in `YTMP_TEST_POSTGRES` (then [file] only has to have a name). */
private fun open(file: File) = Database.open(System.getenv("YTMP_TEST_POSTGRES")?.let { DatabaseConfig(type = "postgres", url = it) } ?: DatabaseConfig(path = file.path))

private fun say(name: String, value: Any) = println("$name\t$value")

/** Brings a database of an older version up to date and compacts it: what the sizes are measured of. */
private fun prepare(file: File) {
    val start = System.nanoTime()
    val db = open(file)
    say("migrate ms", (System.nanoTime() - start) / 1_000_000)
    db.use { c -> c.createStatement().use { it.execute("VACUUM") } }
    db.close()
}

/** Other sliders than the usual ones. */
private val CHANGED = GraphTuning(personal = 1.0, ytm = 0.8, radioNear = 1.2, reverse = 0.9, secondHop = 0.6, sameGroup = 0.3, halfLifeDays = 60.0, radioDepth = 25, oneOff = 0.6)

private fun GraphFull.writeGzip(out: OutputStream) = GZIPOutputStream(out, 64 * 1024).use { gzip ->
    // As respondJsonStream sends it.
    val buffered = gzip.buffered(64 * 1024)
    ProtocolJson.encodeToStream(GraphFull.serializer(), this, buffered)
    buffered.flush()
}

private fun copyStore(file: File, songs: List<Song>, answer: (() -> GraphFull)?) =
    GraphCopyStore(file, CoroutineScope(Dispatchers.Default), { songs }, { answer?.let { GraphCopyAnswer.New(it()) } }, clock = { BENCH_NOW })

/** The hash of many lines, whatever order they come in: the sum of each line's. */
private class Lines {
    private val sha = MessageDigest.getInstance("SHA-256")
    private var a = 0L
    private var b = 0L
    private var count = 0

    fun add(line: String) {
        val d = java.nio.ByteBuffer.wrap(sha.digest(line.toByteArray()))
        a += d.long
        b += d.long
        count++
    }

    override fun toString() = "%016x%016x (%d)".format(a, b, count)
}

private class Bench(file: File) : AutoCloseable {
    val db = open(file)
    val history = History(db)
    val graph = SongGraph(db) { BENCH_NOW }

    private fun strings(sql: String) = db.use { c -> c.createStatement().use { s -> s.executeQuery(sql).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } } } }

    /** Who listens here, most plays first. */
    val accounts = strings("SELECT account_id FROM plays GROUP BY account_id ORDER BY COUNT(*) DESC, account_id")

    val songs: List<Song> by lazy { buildList { graph.eachSource { add(it.song) } }.sortedBy { it.id } }

    /** The start songs: the most played, and any. */
    val seeds: List<String> by lazy {
        val most = strings("SELECT song_id FROM plays GROUP BY song_id ORDER BY COUNT(*) DESC, song_id LIMIT 100")
        (most + songs.shuffled(Random(7)).map { it.id }).distinct().take(200)
    }

    override fun close() = db.close()

    /** Everything the graph holds, with songs named by their first version (node IDs may change). */
    fun dump(name: String, groups: Boolean = true) {
        val sources = Lines()
        val versions = HashMap<Any, MutableList<SongGraph.Source>>()
        graph.eachSource { versions.getOrPut(it.node) { mutableListOf() } += it }
        for (list in versions.values) {
            val first = list.minOf { it.id }
            // Learning writes when a version was last seen: the bench's clock stands still, so that's the same too.
            for (s in list) sources.add("$first|${s.id}|${s.key}|${s.durationMs}|${ProtocolJson.encodeToString(Song.serializer(), s.song)}|${s.updatedAt}")
        }
        say("$name: songs", sources)
        versions.clear()
        val fetches = Lines()
        graph.eachFetch { f -> fetches.add(if (f.at == BENCH_NOW) f.copy(id = "").toString() else f.toString()) }
        say("$name: radios", fetches)
        val links = Lines()
        val groupLines = Lines()
        for (account in listOf(null) + accounts) {
            val full = graph.full(account, HistoryRadio.ALL, GraphTuning())
            val names = full.nodes.map { it.sources.min() }
            full.nodes.forEachIndexed { i, n -> groupLines.add("$account|${names[i]}|${n.sources.sorted()}|${n.key}|${n.durationMs}|${if (groups) full.groups[i] else 0}") }
            for (e in GraphLinks(full).all()) links.add("$account|${names[e[0].toInt()]}|${names[e[1].toInt()]}|${e.subList(2, e.size)}")
        }
        say("$name: links", links)
        say("$name: groups", groupLines)
    }

    fun groupsAgain() {
        graph.findGroupsNow(null)
        accounts.forEach { graph.findGroupsNow(it) }
    }

    /** The radios from the start songs, one line each, in [out]. */
    fun answers(out: File) {
        val some = listOf(null) + accounts.take(2)
        val tunings = listOf(GraphTuning(), CHANGED)
        // Without groups kept yet, they'd be found meanwhile: some radios with, some without.
        for (account in some) graph.findGroupsNow(account, tuning = CHANGED)
        out.bufferedWriter().use { w ->
            for (seed in seeds) for ((t, tuning) in tunings.withIndex()) for ((a, account) in some.withIndex()) {
                w.write("similar $a $t $seed: ${graph.similar(seed, account, tuning = tuning).map { it.id }}\n")
                if (a == 2 || t == 1) continue
                val candidates = songs.shuffled(Random(seed.hashCode())).take(40).map { it.id }
                val hints = graph.hints(seed, account, candidates, RadioOptions(recentHours = 24 * 30, leaveOutSkipped = true), HistoryRadio.ALL, tuning, 50)
                w.write("hints $a $seed: ${hints.similar.map { it.id }} ${hints.heard} ${hints.avoid}\n")
            }
        }
    }

    private fun report(song: Song, at: Long, heard: Long, skipped: Boolean, room: String, shared: Boolean) =
        PlayReport(song, at, heard, skipped, room, "Room", true, "Me", emptyList(), shared)

    private fun newSong(i: Int) = Song("ytm:benchNew%03d".format(i), "Bench song $i", listOf(ArtistRef(null, "Bench artist ${i % 5}")), null, 200_000, emptyList())

    /** New plays: alone, in a party of two, skips, known and new songs. Calls [time] with each report's learning. */
    fun plays(count: Int, time: (() -> Unit) -> Unit = { it() }) {
        val r = Random(11)
        val known = songs.shuffled(Random(12))
        var at = BENCH_NOW - 40 * 3_600_000L
        for (i in 0 until count) {
            val song = if (i % 6 == 5) newSong(i) else known[r.nextInt(300)]
            val skipped = i % 9 == 4
            val heard = if (skipped) 12_000L else song.durationMs
            val party = i % 20 >= 14 && accounts.size > 1
            for (account in if (party) accounts.take(2) else accounts.take(1)) {
                val report = report(song, at, heard, skipped, if (party) "PARTY" else "SOLO", party)
                history.add(account, report)
                time { graph.played(account, report) }
            }
            at += heard + 1_000
        }
    }

    fun radios(count: Int, time: (() -> Unit) -> Unit = { it() }) {
        val known = songs.shuffled(Random(13))
        for (i in 0 until count) {
            val list = listOf(known[i]) + (0 until 49).map { if (it % 12 == 7) newSong(100 + i * 5 + it / 12) else known[100 + (i * 17 + it * 3) % 400] }
            time {
                graph.learnRadio(known[i].id, list, if (i % 4 == 3) accounts.first() else null, if (i % 2 == 0) RadioWay.CRAWL else RadioWay.ROOM, accounts.first())
                graph.awaitIdle()
            }
        }
    }

    fun learn() {
        plays(40)
        radios(8)
    }

    /** The copy on a phone: its size, the download's, and its radios ([out]), read back from the file. */
    fun copy(copyFile: File, out: File) {
        val phone = songs.shuffled(Random(21)).take(4_000).mapIndexed { i, s ->
            // Some are files only found by their title, artist and length.
            if (i % 10 == 0) s.copy(id = "local:phone:song:$i") else s
        }.distinctBy { it.id }
        out.bufferedWriter().use { w ->
            for ((name, account, tuning) in listOf(Triple("account", accounts.first(), GraphTuning()), Triple("everyone", null, CHANGED))) {
                graph.findGroupsNow(account, tuning = tuning)
                val full = graph.full(account, HistoryRadio.ALL, tuning)
                val file = if (account != null) copyFile else File(copyFile.path + ".everyone")
                if (account != null) {
                    val answer = File(copyFile.path + ".answer")
                    answer.outputStream().use { full.writeGzip(it) }
                    say("download bytes", answer.length())
                }
                runBlocking {
                    check(copyStore(file, phone, { full }).refresh())
                    if (account != null) say("copy bytes", file.length())
                    val store = copyStore(file, phone, null)
                    for (seed in phone.take(100).map { it.id } + seeds.take(100)) w.write("copy $name $seed: ${store.similar(seed).map { it.id }}\n")
                }
            }
        }
    }

    /** A radio from the copy [copyFile] on a phone with many songs: what it takes once the copy is read. */
    fun timePhone(copyFile: File) {
        val store = copyStore(copyFile, songs.shuffled(Random(21)).take(4_000), null)
        runBlocking {
            for (seed in seeds.take(50)) store.similar(seed)
            Times("phone radio").let { t -> for (seed in seeds) t { runBlocking { store.similar(seed) } }; t.say() }
        }
    }

    /** How long things take: each line is the name and every time in ms. */
    fun times() {
        val account = accounts.first()
        seeds.take(60).forEach { graph.similar(it, account) }
        val options = RadioOptions(recentHours = 12)
        val candidates = seeds.take(50)
        Times("similar").let { t -> seeds.forEach { seed -> t { graph.similar(seed, account) } }; t.say() }
        Times("hints").let { t -> seeds.forEach { seed -> t { graph.hints(seed, account, candidates, options, HistoryRadio.ALL, GraphTuning(), 50) } }; t.say() }
        Times("make copy").let { t -> repeat(3) { t { SongGraph(db) { BENCH_NOW }.full(account, HistoryRadio.ALL, GraphTuning()).writeGzip(OutputStream.nullOutputStream()) } }; t.say() }
        Times("play").let { t -> plays(30) { t(it) }; t.say() }
        Times("radio").let { t -> radios(10) { t(it) }; t.say() }
    }
}

private class Times(private val name: String) {
    private val ms = ArrayList<Double>()

    operator fun invoke(block: () -> Unit) {
        val start = System.nanoTime()
        block()
        ms += (System.nanoTime() - start) / 1e6
    }

    fun say() = say("time $name", ms.joinToString(" ") { "%.3f".format(java.util.Locale.ROOT, it) })
}

/** A phone saving its copy from the server's [answer] (gzipped JSON), and reading it. */
private fun timeCopy(answer: File, copyFile: File) {
    val saving = Times("save copy")
    repeat(4) { saving { runBlocking { check(copyStore(copyFile, emptyList()) { decodeJsonStream(GraphFull.serializer(), answer.inputStream(), "gzip") }.refresh()) } } }
    saving.say()
    val loading = Times("load copy")
    repeat(5) { loading { check(copyStore(copyFile, emptyList(), null).status().links > 0) } }
    loading.say()
}

/** The most memory in use (garbage left out, looked at all the time) while [block] runs. */
private fun peak(name: String, block: () -> Unit) {
    val runtime = Runtime.getRuntime()
    var most = 0L
    var looks = 0
    val watcher = thread(isDaemon = true) {
        while (!Thread.currentThread().isInterrupted) {
            val start = System.nanoTime()
            System.gc()
            most = maxOf(most, runtime.totalMemory() - runtime.freeMemory())
            looks++
            // Everything stands still during a look: without time in between, the work never gets done.
            try {
                Thread.sleep(maxOf(20, (System.nanoTime() - start) / 1_000_000))
            } catch (_: InterruptedException) {
                break
            }
        }
    }
    block()
    watcher.interrupt()
    watcher.join()
    say("$name bytes", most)
    say("$name looks", looks)
}
