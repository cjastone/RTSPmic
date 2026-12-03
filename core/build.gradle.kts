import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
}

// This module is plain JVM code that is also dexed into the Android app (minSdk 24),
// so it targets Java 8 bytecode / API surface only.
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
        freeCompilerArgs.add("-Xjdk-release=8")
    }
}
tasks.withType<JavaCompile>().configureEach { options.release.set(8) }

dependencies {
    // Pure-Java port of libopus (BSD-3-Clause). No native code, so no ABI / NDK concerns.
    api("io.github.jaredmdobson:concentus:1.0.2")
    // org.json is provided by the Android platform at runtime; only needed on the JVM for tests.
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "failed", "skipped"); showStandardStreams = false }
    // Integration tests are real-time (they stream audio for a few seconds each).
    maxParallelForks = 1
}
