plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    application
}

group = "com.nadmm"
version = "1.0.0"

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.postgresql:postgresql:42.7.5")
    implementation("org.slf4j:slf4j-api:2.0.16")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.16")

    testImplementation(kotlin("test"))
    testImplementation("io.zonky.test:embedded-postgres:2.1.0")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.16")
}

application {
    mainClass = "com.nadmm.nms.MainKt"
}

tasks.test {
    useJUnitPlatform()
    // -Pnms.live=true runs LiveStagingTest against the NMS API in .env
    providers.gradleProperty("nms.live").orNull?.let { systemProperty("nms.live", it) }
    testLogging.showStandardStreams = providers.gradleProperty("nms.live").isPresent
}
