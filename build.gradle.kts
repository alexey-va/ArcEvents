import java.security.MessageDigest

plugins {
    kotlin("jvm") version "2.3.0"
    id("com.gradleup.shadow") version "9.3.0"
    id("io.github.drownek.plugwright") version "2.0.4"
    jacoco
}

group = "ru.ruscrafting"
version = "0.14.45"
description = "Cross-server custom events for RusCrafting"

val packetEventsVersion = "2.15.1"
val integrationTestSourceSet = sourceSets.create("integrationTest") {
    kotlin.srcDir("src/integrationTest/kotlin")
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output
    runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output
}

repositories {
    mavenCentral()
    maven("https://repo.rus-crafting.ru/grocermc/") { content { includeGroup("ru.ruscrafting.arc") } }
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://maven.enginehub.org/repo/")
    maven("https://repo.codemc.io/repository/maven-public/")
    maven("https://jitpack.io") { content {
        includeModule("com.github.LoneDev6", "api-itemsadder")
        includeModule("com.github.angeschossen", "LandsAPI")
    } }
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }
kotlin { jvmToolchain(25) }

val worldEditVersion = "7.3.18"
val arcCoreVersion = "2.7.114"
val dungeonsApi = "ru.ruscrafting.arc:arc-dungeons-api:0.1.2"
val staffHudApi = "ru.ruscrafting.arc:arc-staff-spells-api:0.1.3"

dependencies {
    implementation(kotlin("stdlib"))
    implementation("ru.ruscrafting.arc:arc-core:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-menu:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-paper:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-paper-menu:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-redis:$arcCoreVersion")
    compileOnly("ru.ruscrafting.arc:arc-core-paper-api:$arcCoreVersion")
    compileOnly(dungeonsApi)
    compileOnly(staffHudApi)
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")

    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    compileOnly("com.sk89q.worldedit:worldedit-bukkit:$worldEditVersion")
    compileOnly("com.sk89q.worldguard:worldguard-bukkit:7.0.16")
    compileOnly("com.github.angeschossen:LandsAPI:7.25.4")
    compileOnly("io.github.pylonmc:rebar:0.48.0-26.3") { isTransitive = false }
    compileOnly("com.github.retrooper:packetevents-spigot:$packetEventsVersion") { exclude(group = "io.netty") }
    compileOnly("net.luckperms:api:5.5")
    compileOnly("com.github.LoneDev6:api-itemsadder:3.6.1") { isTransitive = false }

    testImplementation("io.kotest:kotest-runner-junit5:6.0.7")
    testImplementation("io.kotest:kotest-assertions-core:6.0.7")
    testImplementation("io.mockk:mockk:1.14.7")
    testImplementation("com.sk89q.worldedit:worldedit-core:7.4.6")
    testImplementation("com.github.angeschossen:LandsAPI:7.25.4")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-testing:$arcCoreVersion")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-api:$arcCoreVersion")
    testImplementation(dungeonsApi)
    testImplementation(staffHudApi)
    testImplementation("net.luckperms:api:5.5")
    testImplementation("com.github.retrooper:packetevents-spigot:$packetEventsVersion") { exclude(group = "io.netty") }
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("io.netty:netty-buffer:4.2.7.Final")
    "integrationTestImplementation"(sourceSets.test.get().output)
    "integrationTestImplementation"("ru.ruscrafting.arc:arc-core-integration-testing:$arcCoreVersion")
    configurations["integrationTestImplementation"].extendsFrom(configurations["testImplementation"])
    configurations["integrationTestRuntimeOnly"].extendsFrom(configurations["testRuntimeOnly"])
}

tasks {
    withType<Test>().configureEach {
        // MockK/ByteBuddy must attach inside the forked JVM on JDK 25. Without this,
        // the external helper can hang and leave an orphan Gradle Test Executor.
        jvmArgs("-Djdk.attach.allowAttachSelf=true")
    }
    withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
    processResources {
        inputs.property("version", project.version)
        filesMatching("plugin.yml") { expand("version" to project.version) }
    }
    test {
        // Release instrumented Paper classes between batches of MockBukkit specs.
        maxHeapSize = "1g"
        forkEvery = 32
        useJUnitPlatform()
        testLogging {
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
        providers.gradleProperty("ruscraftingOpsRoot")
            .orElse(providers.environmentVariable("RUSCRAFTING_OPS_ROOT"))
            .orNull
            ?.let { systemProperty("ruscrafting.opsRoot", it) }
    }
    register<Test>("integrationTest") {
        description = "Runs disposable cross-node Redis integration tests."
        group = "verification"
        testClassesDirs = integrationTestSourceSet.output.classesDirs
        classpath = integrationTestSourceSet.runtimeClasspath
        useJUnitPlatform()
        shouldRunAfter(test)
    }
    jar { archiveClassifier.set("plain") }
    shadowJar {
        archiveClassifier.set("")
        mergeServiceFiles()
        exclude("org/slf4j/**")
        exclude("org/bukkit/**")
        exclude("io/papermc/**")
        exclude("net/kyori/adventure/**")
        exclude("ru/arc/paper/sql/PaperSqlServiceProvider*.class")
        exclude("ru/arc/paper/sql/SharedPaperSqlService*.class")
        exclude("ru/arc/paper/redis/PaperRedisServiceProvider*.class")
        exclude("ru/arc/paper/redis/SharedPaperRedisService*.class")
        exclude("ru/arc/paper/metrics/PaperArcMetricsProvider*.class")
        exclude("ru/arc/paper/runtime/PaperNativeCleanupServiceProvider*.class")
        exclude("ru/arc/paper/packet/PaperVisualPacketRuntime*.class")
        exclude("ru/arc/paper/display/PaperDisplayPassengerServiceProvider*.class")
        exclude("ru/arc/paper/scene/PaperSceneObservationServiceProvider*.class")
        exclude("ru/arc/paper/scene/PaperSceneEntityInfoServiceProvider*.class")
        exclude("ru/arc/paper/api/**")
        exclude("ru/arc/dungeons/api/**")
        exclude("ru/arc/staffspells/api/**")
        // ARC is the sole native sidebar host; consumers share only its API class identity.
        exclude("ru/arc/paper/sidebar/**")
    }
    check { dependsOn(shadowJar, "integrationTest") }
}

dependencyLocking { lockAllConfigurations() }

// Real Paper tests need the shared ARC plugin, not only its compile-time API.
// CI supplies a matching ARC shadow jar; local unit/integration tasks remain
// independent of an ARC checkout.
val e2eArcJar = providers.gradleProperty("e2eArcJar").map { file(it) }
    .orElse(rootProject.file("build/paper-e2e/ARC.jar"))
val e2eArcCoreJar = providers.gradleProperty("e2eArcCoreJar").map { file(it) }
    .orElse(rootProject.file("build/paper-e2e/ArcCore.jar"))
val e2eCitizensJar = layout.buildDirectory.file("paper-e2e/Citizens-2.0.45-b4287.jar")
val e2eCitizensSha256 = "35cbb4c4e987c149f7db4b38ef56452cf3887081d0475f275ac217e79555c3ce"

fun File.sha256(): String =
    MessageDigest.getInstance("SHA-256").digest(readBytes()).joinToString("") { "%02x".format(it) }

// The pinned ARC full profile links its item lore listener to Citizens.
val prepareE2eCitizens = tasks.register<Exec>("prepareE2eCitizens") {
    val source = "https://ci.citizensnpcs.co/job/Citizens2/4287/artifact/dist/target/Citizens-2.0.45-b4287.jar"
    val jar = e2eCitizensJar.get().asFile
    inputs.property("source", source)
    outputs.file(e2eCitizensJar)
    onlyIf { !jar.isFile || jar.sha256() != e2eCitizensSha256 }
    commandLine(
        "curl", "-fsSL", "--retry", "3", "--connect-timeout", "15", "--max-time", "120",
        "--create-dirs", "--remove-on-error", "--output", jar.absolutePath, source,
    )
}
val e2eRedisEconomyJar = providers.gradleProperty("e2eRedisEconomyJar").map { file(it) }
val verifyE2eProvider = tasks.register("verifyE2eProvider") {
    description = "Verifies the pinned providers used by the isolated Paper fixture."
    dependsOn(prepareE2eCitizens)
    inputs.files(e2eArcCoreJar, e2eCitizensJar)
    doLast {
        val checksums = listOf(
            e2eArcCoreJar.get() to "d1498779d74425d7569772d890e737e5f1139813effca7ad1693aba7d3984657",
            e2eCitizensJar.get().asFile to e2eCitizensSha256,
        )
        for ((provider, expected) in checksums) {
            val digest = provider.sha256()
            require(digest == expected) { "${provider.name} fixture checksum mismatch: $digest" }
        }
    }
}
tasks.withType<me.drownek.plugwright.AbstractPlugwrightTask>().configureEach {
    dependsOn(verifyE2eProvider)
}

val hostE2e = providers.environmentVariable("ARC_EVENTS_E2E_HOST").orNull == "1"
val authoredArenas = providers.environmentVariable("ARC_EVENTS_E2E_AUTHORED_ARENAS").orNull
require(authoredArenas == null || (hostE2e && authoredArenas.isNotBlank())) {
    "Imported arenas need a non-empty settings object and an isolated HOST"
}

plugwright {
    minecraftVersion.set("26.3")
    runDir.set(layout.buildDirectory.dir(if (hostE2e) "plugwright-host" else "plugwright"))
    testsDir.set(layout.buildDirectory.dir(if (hostE2e) "paper-client/e2e-host" else "paper-client/e2e"))
    downloadNode.set(true)
    nodeVersion.set("22.14.0")
    acceptEula.set(true)
    jvmArgs.set(
        listOf("-Xms512M", "-Xmx2G", "-XX:ActiveProcessorCount=2") +
            if (hostE2e) listOf("-Dterminal.jline=false") else emptyList(),
    )
    downloadPlugins {
        url("https://cdn.modrinth.com/data/Vebnzrzj/versions/kDV5uNjT/LuckPerms-Bukkit-5.5.95.jar")
        url("https://github.com/MilkBowl/Vault/releases/download/1.7.3/Vault.jar")
        if (!e2eRedisEconomyJar.isPresent) {
            url("https://repo.rus-crafting.ru/grocermc/ru/ruscrafting/thirdparty/rediseconomy/4.5.12/rediseconomy-4.5.12.jar")
        }
    }
    writeFiles {
        file("plugins/PacketEvents.jar", rootProject.file("build/paper-e2e/PacketEvents.jar"))
        file("plugins/ARC.jar", e2eArcJar.get())
        file("plugins/ArcCore.jar", e2eArcCoreJar.get())
        file("plugins/Citizens.jar", e2eCitizensJar.get().asFile)
        e2eRedisEconomyJar.orNull?.let { file("plugins/rediseconomy-4.5.12.jar", it) }
        file("plugins/ARC/modules/runtime.yml", projectDir.resolve("src/test/e2e/fixtures/arc-runtime.yml"))
        file("plugins/ARC/modules/ops-http.yml", projectDir.resolve("src/test/e2e/fixtures/arc-ops-http.yml"))
        file("plugins/RedisEconomy/config.yml", projectDir.resolve("src/test/e2e/fixtures/rediseconomy.yml"))
        file("plugins/ARC/modules/misc.yml", projectDir.resolve("src/test/e2e/fixtures/arc-misc.yml"))
        file("plugins/ARC/modules/redis.yml", projectDir.resolve("src/test/e2e/fixtures/arc-redis.yml"))
        file("server.properties", projectDir.resolve("src/test/e2e/fixtures/server.properties"))
        file(
            "plugins/ArcEvents/modules/redis.yml",
            projectDir.resolve(if (hostE2e) "src/test/e2e/fixtures/host-redis.yml" else "src/test/e2e/fixtures/redis.yml"),
        )
        if (hostE2e) {
            val host = projectDir.resolve("src/test/e2e/fixtures/host-config.yml")
            if (authoredArenas == null) {
                file("plugins/ArcEvents/config.yml", host)
            } else {
                // A multi-arena configuration takes precedence over the Citadel fallback.
                file("plugins/ArcEvents/config.yml", host.readText() + "\narenas: $authoredArenas\n")
            }
        }
    }
}

tasks.named<me.drownek.plugwright.PlugwrightTestTask>("plugwrightTest") {
    serverJarPath.set(rootProject.file("build/paper-e2e/paper.jar").absolutePath)
    if (hostE2e) {
        // Each profile must run every selected spec with at least one test.
        val arenaSpecs = listOf("authored-maps", "authored-practice")
        val profiles = if (authoredArenas != null) {
            arenaSpecs
        } else {
            fileTree("src/test/e2e-host") { include("*.spec.js") }.files
                .map { it.name.removeSuffix(".spec.js") }
                .filterNot { it in arenaSpecs }.sorted()
        }
        require(profiles.isNotEmpty()) { "No ArcEvents HOST test files for this profile" }
        testFiles.set(profiles.joinToString(","))
    }
}
