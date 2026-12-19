package dev.trashpanda.ytmp.host

import dev.trashpanda.ytmp.protocol.GraphFull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The desktop app's host runs in 256 MB and exits when that's full. A big graph filled it: the
 * host started again, asked again, and so on, which also filled the server (Dec 2026).
 */
class GraphCopyMemoryTest {
    @Test
    fun `a graph of 800,000 links is copied, kept, replaced and read again in the desktop host's memory`() {
        val dir = Files.createTempDirectory("ytmp").toFile()
        val output = File(dir, "output.txt")
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            java, "-XX:+UseSerialGC", "-Xss512k", "-XX:TieredStopAtLevel=1", "-Xmx256m", "-XX:+ExitOnOutOfMemoryError",
            "-cp", System.getProperty("java.class.path"), "dev.trashpanda.ytmp.host.GraphCopyMemoryTestKt", dir.path,
        ).redirectErrorStream(true).redirectOutput(output).start()
        val done = process.waitFor(3, TimeUnit.MINUTES)
        if (!done) process.destroyForcibly()
        val said = output.readText()
        dir.deleteRecursively()
        assertEquals(0, if (done) process.exitValue() else -1, said)
    }
}

private const val NODES = 50_000
private const val EDGES = 800_000

/** What the desktop host does with the server's answer, in a JVM of its own. */
fun main(args: Array<String>) {
    val dir = File(args[0])
    val answer = File(dir, "answer.json.gz")
    val random = Random(1)
    GZIPOutputStream(answer.outputStream()).bufferedWriter().use { out ->
        out.write("""{"now":1795593000000,"tuning":{},"use":"all","nodes":[""")
        for (i in 0 until NODES) out.write("""${if (i > 0) "," else ""}{"sources":["ytm:video$i","ytm:other$i"],"key":"title of song $i|artist ${i / 10}","durationMs":${180_000 + i}}""")
        out.write("""],"groups":[""")
        for (i in 0 until NODES) out.write("${if (i > 0) "," else ""}${i % 300}")
        out.write("""],"version":"1:100/x","edges":[""")
        for (i in 0 until EDGES) out.write("${if (i > 0) "," else ""}[${random.nextInt(NODES)},${random.nextInt(NODES)},5,0,0,0,1,22,22,${1_795_593_000_000 + i},0]")
        out.write("]}")
    }
    val file = File(dir, "graph-copy.json")
    fun store() = GraphCopyStore(file, CoroutineScope(Dispatchers.Default), { emptyList() }, {
        GraphCopyAnswer.New(decodeJsonStream(GraphFull.serializer(), answer.inputStream(), "gzip"))
    })
    runBlocking {
        val store = store()
        check(store.refresh())
        check(store.refresh()) // The next day: the old copy is still in memory.
        check(store.status().links == EDGES)
    }
    check(store().status().links == EDGES) // Started again: read from the file.
    println("done")
}
