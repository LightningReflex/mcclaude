plugins {
    java
    id("com.gradleup.shadow") version "9.0.0-beta12"
}

group = "com.mcclaude"
version = "1.0.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}


repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://maven.enginehub.org/repo/")
    maven("https://repo.bluecolored.de/releases") {
        content { includeGroup("de.bluecolored") }
    }
    exclusiveContent {
        forRepository { maven("https://repo.skriptlang.org/releases") }
        filter { includeModule("com.github.SkriptLang", "Skript") }
    }
}

dependencies {
    val paperApi = "io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT"
    compileOnly(paperApi)
    compileOnly("org.apache.logging.log4j:log4j-core:2.24.3")
    compileOnly("com.github.SkriptLang:Skript:2.17.2")
    // FAWE supplies the WorldEdit API at runtime. Never bundle either plugin's classes.
    compileOnly("com.fastasyncworldedit:FastAsyncWorldEdit-Core:2.16.3") { isTransitive = false }
    compileOnly("com.fastasyncworldedit:FastAsyncWorldEdit-Bukkit:2.16.3") { isTransitive = false }
    compileOnly("de.bluecolored:bluemap-api:2.7.8") { isTransitive = false }
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("net.java.dev.jna:jna:5.15.0")
    testImplementation("com.google.code.gson:gson:2.11.0")
    // The GUI preflight test uses an ItemStack double, with no running Bukkit server.
    testImplementation(paperApi) { isTransitive = false }
    testImplementation("com.google.guava:guava:33.3.1-jre")
    testRuntimeOnly("org.yaml:snakeyaml:2.3")
    testImplementation("net.kyori:adventure-text-serializer-legacy:4.20.0")
    testImplementation("net.kyori:adventure-text-serializer-plain:4.20.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Resolution-only compatibility matrix: standalone WorldEdit is not packaged with McClaude.
val worldEditCompatibility = configurations.create("worldEditCompatibility")
dependencies {
    worldEditCompatibility("com.sk89q.worldedit:worldedit-core:7.4.6") { isTransitive = false }
    worldEditCompatibility("com.sk89q.worldedit:worldedit-bukkit:7.4.6") { isTransitive = false }
}

val smoke by sourceSets.creating
configurations[smoke.compileOnlyConfigurationName].extendsFrom(configurations.compileOnly.get())
tasks.register<Jar>("skriptSmokeJar") {
    archiveFileName.set("SkriptSmokeHooks.jar")
    from(smoke.output)
}

val worldEditSmoke by sourceSets.creating
configurations[worldEditSmoke.compileOnlyConfigurationName].extendsFrom(configurations.compileOnly.get())
tasks.register<Jar>("worldEditSmokeJar") {
    archiveFileName.set("WorldEditSmokeHooks.jar")
    from(worldEditSmoke.output)
}

tasks {
    test {
        useJUnitPlatform()
    }
    shadowJar {
        archiveFileName.set("McClaude.jar")
        from(rootProject.file("../LICENSE")) {
            into("META-INF/licenses/mcclaude")
        }
        from(rootProject.file("../notices/java")) {
            into("META-INF/licenses")
        }
        relocate("okhttp3", "com.mcclaude.libs.okhttp3")
        relocate("okio", "com.mcclaude.libs.okio")
    }
    build {
        dependsOn(shadowJar)
    }
}
