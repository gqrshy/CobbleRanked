pluginManagement {
    repositories {
        maven("https://maven.architectury.dev/") { name = "Architectury" }
        maven("https://maven.fabricmc.net/") { name = "Fabric" }
        maven("https://maven.minecraftforge.net/") { name = "Forge" }
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.9.0"
}

// Official builds require private Gashi Studios components that are intentionally
// excluded from the public repository. Keep this check before project inclusion so
// an incomplete or substituted checkout fails with one clear error.
val privateBuildInputs = listOf(
    "cobbleranked-private/build.gradle.kts",
    "cobbleranked-private/src/main/kotlin",
    "gashilibs/build.gradle.kts",
    "gashilibs/api/build.gradle.kts",
    "gashilibs/src",
    "gashilibs/libs/shaded-classes.jar",
    "maillib/build.gradle.kts",
    "maillib/api/build.gradle.kts",
    "maillib/src",
)

if (privateBuildInputs.any { !file(it).exists() }) {
    throw GradleException(
        "This public source checkout does not include the licensed private " +
            "build inputs required for CobbleRanked. See BUILDING.md.",
    )
}

val expectedShadedClassesSha256 =
    "03f4e410199d66e9df29c2f0687a37504b1000d8ff503e996648fc15c3b23214"
val actualShadedClassesSha256 = java.security.MessageDigest
    .getInstance("SHA-256")
    .digest(file("gashilibs/libs/shaded-classes.jar").readBytes())
    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

if (actualShadedClassesSha256 != expectedShadedClassesSha256) {
    throw GradleException(
        "The private CobbleRanked build inputs do not match the approved release " +
            "toolchain. See BUILDING.md.",
    )
}

rootProject.name = "cobbleranked"

// Multi-project build: gashilibs/maillib are compiled from source in the same invocation,
// so CobbleRanked always links against the current API shape. This removes the manual
// "rebuild the lib jar, then rebuild cobbleranked" step that caused binary mismatches
// (e.g. IncompatibleClassChangeError when the deployed jar diverged from the compile jar).
// Build order (gashilibs -> maillib -> cobbleranked) is derived from project dependencies.
include(":gashilibs")
include(":maillib")
include(":cobbleranked-private")
// The API subprojects are registered under unique names (not ":gashilibs:api" / ":maillib:api")
// so Gradle's implicit capability (group:name) differs. With both paths ending in ":api" they
// would share com.gashi:api and Gradle would drop one by version on the consumer's classpath
// (gashilibs:api 1.1.0 wins, maillib:api 1.0.7 is dropped -> "Unresolved reference 'maillib'").
// projectDir keeps the source in the lib's api/ folder; only the project name changes.
include(":gashilibs-api")
include(":maillib-api")
project(":gashilibs-api").projectDir = file("gashilibs/api")
project(":maillib-api").projectDir = file("maillib/api")
