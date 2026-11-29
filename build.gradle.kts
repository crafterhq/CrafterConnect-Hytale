// Crafter connector for Hytale (#658). core/: game-independent protocol client, delivery loop, templates, journal
// (no dependencies, unit tested). plugin/: the Hytale server plugin, compiled against the official server API and
// bundling core/ into one jar. Java 25 is what the Hytale server requires.

subprojects {
    group = "tr.net.crafter.connector"
    version = providers.gradleProperty("connectorVersion").get()

    repositories {
        mavenCentral()
    }

    tasks.withType<JavaCompile>().configureEach {
        options.release.set(25)
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial", "-Xlint:-processing"))
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = false
        }
    }
}
