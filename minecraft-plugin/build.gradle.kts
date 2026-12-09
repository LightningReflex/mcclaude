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
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("net.java.dev.jna:jna:5.15.0")
    testImplementation("com.google.code.gson:gson:2.11.0")
    // The GUI preflight test uses an ItemStack double, with no running Bukkit server.
    testImplementation(paperApi) { isTransitive = false }
    testImplementation("com.google.guava:guava:33.3.1-jre")
    testImplementation("net.kyori:adventure-text-serializer-legacy:4.20.0")
    testImplementation("net.kyori:adventure-text-serializer-plain:4.20.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val smoke by sourceSets.creating
configurations[smoke.compileOnlyConfigurationName].extendsFrom(configurations.compileOnly.get())
tasks.register<Jar>("skriptSmokeJar") {
    archiveFileName.set("SkriptSmokeHooks.jar")
    from(smoke.output)
}

tasks {
    test {
        useJUnitPlatform()
    }
    shadowJar {
        archiveFileName.set("McClaude.jar")
        relocate("okhttp3", "com.mcclaude.libs.okhttp3")
        relocate("okio", "com.mcclaude.libs.okio")
    }
    build {
        dependsOn(shadowJar)
    }
}
