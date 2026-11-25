import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Pure Kotlin/JVM: data access and parsing, no Android dependency, fully unit-testable.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    // SSH client (maintained JSch fork); runs on the JVM and on Android.
    implementation("com.github.mwiede:jsch:0.2.20")
    testImplementation("junit:junit:4.13.2")
    // In-process SSH server for testing the client, including the jump-host path.
    testImplementation("org.apache.sshd:sshd-core:2.14.0")
}

tasks.test {
    // GOLEM_LIVE=1 enables tests against the real server.
    environment("GOLEM_LIVE", System.getenv("GOLEM_LIVE") ?: "")
    testLogging { events("failed"); showStandardStreams = System.getenv("GOLEM_LIVE") == "1" }
}
