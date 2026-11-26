plugins {
    java
    kotlin("jvm") version "2.2.20"
    kotlin("plugin.serialization") version "2.2.20"
    id("dev.architectury.loom") version "1.11-SNAPSHOT"
}

group = "com.gashi"
version = "2.4.46-t6.1"

repositories {
    mavenCentral()
    maven("https://maven.fabricmc.net/")
    maven("https://maven.architectury.dev/")
    maven("https://maven.impactdev.net/repository/development/")
    maven("https://gitlab.com/api/v4/projects/51034319/packages/maven") { name = "Cobblemon" }
    maven("https://repo.luckperms.net/")
    maven("https://maven.nucleoid.xyz/") { name = "Nucleoid" }
}

dependencies {
    minecraft("com.mojang:minecraft:1.21.1")
    mappings("net.fabricmc:yarn:1.21.1+build.3:v2")

    modImplementation("net.fabricmc:fabric-loader:0.17.2")
    modImplementation("net.fabricmc.fabric-api:fabric-api:0.116.6+1.21.1")
    modImplementation("net.fabricmc:fabric-language-kotlin:1.13.6+kotlin.2.2.20")

    implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")

    // Config libraries - provided by GashiLibs at runtime
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
    compileOnly("com.charleskorn.kaml:kaml:0.67.0")
    compileOnly("com.squareup.okio:okio-jvm:3.9.1")
    compileOnly("it.krzeminski:snakeyaml-engine-kmp-jvm:3.0.3")

    // CobbleRanked-specific (not shared)
    implementation("net.thauvin.erik.urlencoder:urlencoder-lib-jvm:1.6.0")
    include("net.thauvin.erik.urlencoder:urlencoder-lib-jvm:1.6.0")

    // Database & Redis - provided by GashiLibs at runtime
    compileOnly("redis.clients:jedis:5.2.0")
    compileOnly("org.xerial:sqlite-jdbc:3.47.2.0")
    compileOnly("com.mysql:mysql-connector-j:9.1.0")
    compileOnly("com.zaxxer:HikariCP:6.2.1")
    compileOnly("org.mongodb:mongodb-driver-sync:5.2.1")
    compileOnly("org.apache.commons:commons-pool2:2.12.0")
    compileOnly("blue.endless:jankson:1.2.3")

    modCompileOnly("com.cobblemon:fabric:1.8.1+1.21.1")
    compileOnly("net.luckperms:api:5.4")
    modCompileOnly("eu.pb4:placeholder-api:2.4.2+1.21")

    // GashiStudios dependencies - provided at runtime
    modCompileOnly(files("gashilibs-1.0.7.jar"))
    modCompileOnly(files("maillib-1.0.5.jar"))

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation("org.xerial:sqlite-jdbc:3.47.2.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

loom {
    mods {
        create("cobbleranked") {
            sourceSet(sourceSets.main.get())
        }
    }
}

java {
    withSourcesJar()
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<JavaCompile> {
    options.release.set(21)
}

kotlin {
    jvmToolchain(21)
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("fabric.mod.json") {
        expand("version" to project.version)
    }
}

tasks.test {
    useJUnitPlatform()
}
