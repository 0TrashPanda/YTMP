plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktor)
    application
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("dev.trashpanda.ytmp.server.MainKt")
}

dependencies {
    implementation(project(":host"))
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.cors)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktoml.core)
    implementation(libs.jmdns)
    implementation(libs.logback.classic)
    implementation(libs.sqlite.jdbc)
    implementation(libs.postgresql)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}

// The song graph's bench (tools/graph-bench), with the tests: it uses the same internals.
sourceSets.test { kotlin.srcDir("../tools/graph-bench") }

/** The classpath tools/graph-bench/bench.py starts its own Java with. */
tasks.register("graphBenchClasspath") {
    dependsOn(tasks.testClasses)
    val classpath = sourceSets.test.get().runtimeClasspath
    val out = layout.buildDirectory.file("graph-bench.classpath")
    inputs.files(classpath)
    outputs.file(out)
    doLast { out.get().asFile.writeText(classpath.asPath) }
}
