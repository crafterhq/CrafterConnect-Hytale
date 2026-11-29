plugins {
    java
}

val hytaleServerVersion = providers.gradleProperty("hytaleServerVersion").get()

repositories {
    exclusiveContent {
        forRepository {
            maven {
                name = "hytale"
                url = uri("https://maven.hytale.com/release")
            }
        }
        filter {
            includeGroup("com.hypixel.hytale")
        }
    }
}

dependencies {
    // Provided by the server at runtime; never bundled
    compileOnly("com.hypixel.hytale:Server:$hytaleServerVersion")
    implementation(project(":core"))
}

tasks.processResources {
    val properties = mapOf("version" to project.version.toString(), "hytaleServerVersion" to hytaleServerVersion)
    inputs.properties(properties)
    filesMatching("manifest.json") {
        expand(properties)
    }
}

// One jar for the server's mods/ folder: the plugin plus the core classes. core/ has no third-party dependencies and
// lives in its own package (tr.net.crafter.connector.core), so nothing needs relocating.
tasks.jar {
    archiveBaseName.set("CrafterConnector-Hytale")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    dependsOn(configurations.runtimeClasspath)
    from(configurations.runtimeClasspath.map { classpath -> classpath.map { if (it.isDirectory) it else zipTree(it).matching { exclude("META-INF/MANIFEST.MF") } } })
    manifest {
        attributes(
            "Implementation-Title" to "Crafter Connector for Hytale",
            "Implementation-Version" to project.version.toString(),
        )
    }
}
