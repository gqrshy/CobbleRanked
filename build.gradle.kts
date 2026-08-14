plugins {
    java
    kotlin("jvm") version "2.2.20"
    kotlin("plugin.serialization") version "2.2.20"
    id("dev.architectury.loom") version "1.11-SNAPSHOT"
}

group = "com.gashi"
version = "2.1.10"

repositories {
    mavenCentral()
    maven("https://maven.fabricmc.net/")
    maven("https://maven.architectury.dev/")
    maven("https://maven.impactdev.net/repository/development/")
    maven("https://gitlab.com/api/v4/projects/51034319/packages/maven") { name = "Cobblemon" }
    maven("https://repo.luckperms.net/")
    maven("https://maven.nucleoid.xyz/") { name = "Nucleoid" }
    maven("https://repo.extendedclip.com/content/repositories/placeholderapi/") { name = "PlaceholderAPI" }
    maven("https://repo.papermc.io/repository/maven-public/") { name = "PaperMC" }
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

    // CobbleRanked-specific (not shared)
    implementation("net.thauvin.erik.urlencoder:urlencoder-lib-jvm:1.6.0")
    include("net.thauvin.erik.urlencoder:urlencoder-lib-jvm:1.6.0")

    // Adventure / MiniMessage — for rich text (HEX colors, gradients) in GUI tooltips/lore/chat.
    // Cobblemon does not bundle Adventure, so we JiJ-include the full set to stay self-contained.
    // Component → net.minecraft.text.Text conversion is done by MiniMessageConverter (direct tree
    // walk, no adventure-platform-fabric / no Gson round-trip). 4.17.0 is the cached 4.x line.
    val adventureVersion = "4.17.0"
    implementation("net.kyori:adventure-api:$adventureVersion")
    implementation("net.kyori:adventure-text-minimessage:$adventureVersion")
    include("net.kyori:adventure-api:$adventureVersion")
    include("net.kyori:adventure-key:$adventureVersion")
    include("net.kyori:adventure-text-minimessage:$adventureVersion")
    include("net.kyori:examination-api:1.3.0")
    include("net.kyori:examination-string:1.3.0")
    include("net.kyori:option:1.0.0")

    // Database - sqlite-jdbc ships inside GashiLibs (META-INF/jars) at runtime.
    // Everything else (Hikari/Jedis/Mongo) is accessed via GashiLibs' relocated packages,
    // so raw driver coordinates must NOT be added here: code compiled against them would
    // NoClassDefFoundError at runtime because only com.gashi.shaded.* exists on the server.
    compileOnly("org.xerial:sqlite-jdbc:3.47.2.0")
    compileOnly("blue.endless:jankson:1.2.3")

    modCompileOnly("com.cobblemon:fabric:1.7.3+1.21.1")
    compileOnly("net.luckperms:api:5.4")
    modCompileOnly("eu.pb4:placeholder-api:2.4.2+1.21")
    // PlaceholderAPI (Bukkit) - for Arclight hybrid servers. compileOnly: Arclight provides the
    // implementation at runtime. CobbleRankedExpansion is loaded via reflection only when Arclight
    // is detected, so pure-Fabric servers never touch these classes (no NoClassDefFoundError).
    compileOnly("me.clip:placeholderapi:2.11.6")
    // Bukkit API (org.bukkit:bukkit) - interface-only, no NMS. Required to compile
    // CobbleRankedExpansion (PlaceholderExpansion.onRequest takes OfflinePlayer).
    compileOnly("io.papermc.paper:paper-api:1.21.1-R0.1-SNAPSHOT")
    // Impactor itself registers its `eco` command into the vanilla command dispatcher via the
    // standard Fabric command API, so no compile-time dependency is needed: operators put
    // `eco deposit <amount> {player}` into battle.yaml → rewards.victoryCommands and the existing
    // executeRewardCommands → server.commandManager.executeWithPrefix path resolves it at runtime
    // when Impactor is installed. No CobbleRanked code touches Impactor classes directly.

    // GashiStudios dependencies - provided at runtime. namedElements is loom's named-mapping
    // (dev) variant of the sibling projects, compiled from source in the same invocation, so
    // CobbleRanked always links against the current API shape. This is what prevents the
    // static/non-static binary mismatches that plagued the old prebuilt-jar setup.
    // Plain compileOnly (not modCompileOnly) on purpose: both sides compile against named
    // mappings so no remap is needed, and loom's mod configurations resolve dependency jars
    // at configuration time, which breaks after a clean (jar not built yet).
    // API-only dependency: CobbleRanked never links against gashilibs internals (impl,
    // LazyLoader), so the implementation can refactor freely without recompiling consumers.
    // The api jar ships nested inside the gashilibs jar at runtime.
    compileOnly(project(":gashilibs-api", configuration = "namedElements"))
    // The relocated Mongo/bson types (com.gashi.shaded.*) are part of the gashilibs v1 API
    // surface (GashiMongo returns them); the Mongo repositories compile against them here.
    compileOnly(files("gashilibs/libs/shaded-classes.jar"))
    // API-only dependency: CobbleRanked never links against maillib internals, so the
    // implementation can refactor freely without recompiling consumers. The api jar ships
    // nested inside the maillib jar at runtime. maillib:api is a Java project (like
    // gashilibs:api), so loom's namedElements exposes its classes correctly to consumers.
    compileOnly(project(":maillib-api", configuration = "namedElements"))

    // Proprietary rating engine and signed per-customer release identity. The project is a
    // private Git submodule and is nested into the distributed CobbleRanked JAR.
    implementation(project(":cobbleranked-private"))
    include(project(":cobbleranked-private"))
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
