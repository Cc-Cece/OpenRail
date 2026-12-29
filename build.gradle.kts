plugins {
    java
}

group = "dev.openrail"
version = "1.4.3-neol"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.bluecolored.de/releases")
    maven("https://api.modrinth.com/maven")
    maven("https://repo.mikeprimm.com/")
    maven("https://jitpack.io")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.1.2.build.+")
    // Optional at runtime: web map integrations (isolated per adapter, loaded only when present).
    compileOnly("de.bluecolored:bluemap-api:2.8.1")
    compileOnly("maven.modrinth:pl3xmap:26.1.2-550") {
        isTransitive = false
    }
    compileOnly("xyz.jpenilla:squaremap-api:1.4.4")
    compileOnly("us.dynmap:DynmapCoreAPI:3.8") {
        isTransitive = false
    }
    // Optional at runtime: only used when Vault is installed.
    compileOnly("com.github.MilkBowl:VaultAPI:1.7.1") {
        isTransitive = false
    }
    testImplementation("io.papermc.paper:paper-api:26.1.2.build.+")
}

java {
    // Paper 26.1+ requires Java 25.
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 25
}

// The jar is compiled against Paper API 26.1.2 above; plugin.yml's api-version '26.1' lets every 26.1.x and newer
// server load it. (Paper never released a plain 26.1; its first 26.1 builds are 26.1.1.) Each other supported API
// is checked by compiling the same sources against it, as part of `./gradlew build` (or run one alone, e.g.
// `./gradlew compileAgainstPaper26_3`).
val otherPaperApis = mapOf(
    "26.1.1" to "26.1.1.build.+",
    "26.2" to "26.2.build.+",
    "26.3" to "26.3.build.+",
)

otherPaperApis.forEach { (name, version) ->
    val id = name.replace('.', '_')
    val apiClasspath = configurations.create("paperApi$id") {
        isCanBeConsumed = false
        isCanBeResolved = true
        attributes {
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
            attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
            attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
            attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25)
        }
    }
    dependencies {
        add(apiClasspath.name, "io.papermc.paper:paper-api:$version")
        add(apiClasspath.name, "de.bluecolored:bluemap-api:2.8.1")
        add(apiClasspath.name, "maven.modrinth:pl3xmap:26.1.2-550") {
            isTransitive = false
        }
        add(apiClasspath.name, "xyz.jpenilla:squaremap-api:1.4.4")
        add(apiClasspath.name, "us.dynmap:DynmapCoreAPI:3.8") {
            isTransitive = false
        }
        add(apiClasspath.name, "com.github.MilkBowl:VaultAPI:1.7.1") {
            isTransitive = false
        }
    }
    val compileCheck = tasks.register<JavaCompile>("compileAgainstPaper$id") {
        description = "Compiles the plugin against the Paper $name API."
        group = "verification"
        source = sourceSets.main.get().java
        classpath = apiClasspath
        destinationDirectory = layout.buildDirectory.dir("paper-api-check/$name")
        javaCompiler = javaToolchains.compilerFor { languageVersion = JavaLanguageVersion.of(25) }
        options.compilerArgs.add("-Xlint:deprecation")
    }
    tasks.check { dependsOn(compileCheck) }
}

val runUnitTests = tasks.register<JavaExec>("runUnitTests") {
    description = "Runs unit tests for parallel track pairing and routing penalties."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.ParallelTrackPenaltyTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runBossBarTests = tasks.register<JavaExec>("runBossBarTests") {
    description = "Runs unit tests for BossBar ETA formatting, speed resolution, color and progress calculation."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.TripBossBarTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runDestCommandTests = tasks.register<JavaExec>("runDestCommandTests") {
    description = "Runs unit tests for /dest quantity parsing, pricing, confirmation, and inventory protection."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.DestCommandTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runBoundSpeedTests = tasks.register<JavaExec>("runBoundSpeedTests") {
    description = "Runs unit tests for minecart bound speed priority, pricing, and formatting."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.BoundSpeedTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runDestSignPermissionsTests = tasks.register<JavaExec>("runDestSignPermissionsTests") {
    description = "Runs unit tests for [dest] sign creation permissions and fault-tolerant config parsing."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.DestSignPermissionsTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runBoundCartCollisionTests = tasks.register<JavaExec>("runBoundCartCollisionTests") {
    description = "Runs unit tests for bound minecart entity collision suppression and config toggle parsing."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.BoundCartCollisionTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runUphillMomentumTests = tasks.register<JavaExec>("runUphillMomentumTests") {
    description = "Runs unit tests for uphill slope momentum-trimming exemption and braking preservation."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.UphillMomentumTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runConstantSpeedTests = tasks.register<JavaExec>("runConstantSpeedTests") {
    description = "Runs unit tests for plugin constant-speed mode: accel/decel, priority, braking distance, velocity calibration, and vanilla fallback."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.ConstantSpeedTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runNetherExpressTests = tasks.register<JavaExec>("runNetherExpressTests") {
    description = "Runs unit tests for cross-dimension Nether Express: route modes, [portal] pairing, permissions/settings, cross-dimension routing, anti-bounce, and BossBar continuity."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.NetherExpressTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runMapWallAndWebMapTests = tasks.register<JavaExec>("runMapWallAndWebMapTests") {
    description = "Runs unit tests for map wall topology layout, break threshold, size advice, embedded CJK font rendering, permissions, and web-map adapter switches."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.MapWallAndWebMapTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea", "-Djava.awt.headless=true")
}

val runPortalDualTrackTests = tasks.register<JavaExec>("runPortalDualTrackTests") {
    description = "Runs unit tests for dual-track [portal] left/right lane pairing, straight runout validation, pair turn-angle checks, and auto-mode portal gating."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.PortalDualTrackTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runPortalCurtainTests = tasks.register<JavaExec>("runPortalCurtainTests") {
    description = "Runs unit tests for fake particle light-curtain portals: obsidian frame scanning, default sizing, particle plane point generation, sign-to-rail ranking, persistence, and particle config."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.PortalCurtainTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runPairedPortalTests = tasks.register<JavaExec>("runPairedPortalTests") {
    description = "Runs unit tests for paired portals: type detection, same-ID type conflict, fill material parsing, walk frame & fill region computation, dimension-agnostic pairing, same-world routing, and /portal tp."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.PairedPortalTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runRouteTierTests = tasks.register<JavaExec>("runRouteTierTests") {
    description = "Runs unit tests for route five tiers, portal kind filtering, prefer/force/strict resolution, route pricing, and multi-track portal recognition/pairing."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.RouteTierTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

val runDestSignEditTests = tasks.register<JavaExec>("runDestSignEditTests") {
    description = "Runs unit tests for [dest] sign free+speed options parsing and sneak-edit line formatting."
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.openrail.DestSignEditTest")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
    jvmArgs("-ea")
}

tasks.named<Test>("test") {
    enabled = false
}

tasks.check {
    dependsOn(runUnitTests, runBossBarTests, runDestCommandTests, runBoundSpeedTests,
        runDestSignPermissionsTests, runBoundCartCollisionTests, runUphillMomentumTests,
        runConstantSpeedTests, runNetherExpressTests, runMapWallAndWebMapTests,
        runPortalDualTrackTests, runPortalCurtainTests, runPairedPortalTests, runRouteTierTests,
        runDestSignEditTests)
}

tasks.processResources {
    val props = mapOf("version" to project.version)
    inputs.properties(props)
    filesMatching("plugin.yml") {
        expand(props)
    }
}
