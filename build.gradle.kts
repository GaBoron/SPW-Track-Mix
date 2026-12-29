import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    java
    kotlin("jvm") version "2.4.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20"
    id("org.jetbrains.compose") version "1.13.0-rc01"
    id("com.xuncorp.spw.workshop") version "0.1.0-dev24"
}

version = "0.2.4"

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }

kotlin { compilerOptions.jvmTarget.set(JvmTarget.JVM_25) }

dependencies {
    // The mixer and its menu share the host's composition, theme and UI classes.
    compileOnly("org.jetbrains.compose.desktop:desktop:1.13.0-rc01")
    compileOnly("io.github.moriafly:salt-ui:3.1.0-alpha02")
    compileOnly("com.github.Moriafly.spw-workshop-api:spw-workshop-api:0.1.0-dev24") { isTransitive = false }
    compileOnly("org.pf4j:pf4j:3.12.0")
    compileOnly("net.java.dev.jna:jna:5.18.1")
    testRuntimeOnly("net.java.dev.jna:jna:5.18.1")
    compileOnly("org.jetbrains.kotlin:kotlin-stdlib:2.4.20")
}

configurations.runtimeClasspath {
    exclude(group = "org.jetbrains.kotlin")
}

sourceSets.test { java.setSrcDirs(listOf("test/java")) }

val jemaVersion = "1.0.0"
val jemaArchive = layout.buildDirectory.file("jema/upstream/JEMA-v$jemaVersion-cli.zip")
val downloadJema = tasks.register("downloadJema") {
    val url = "https://github.com/GaBoron/JEMA/releases/download/v$jemaVersion/JEMA-v$jemaVersion-cli.zip"
    val digest = "b91a182c591ebac42e22b30c22843a6fd58dd46e7ff71fa5a61f927c7f2ace11"
    inputs.property("url", url)
    inputs.property("sha256", digest)
    outputs.file(jemaArchive)
    doLast {
        val connection = URI(url).toURL().openConnection().apply {
            connectTimeout = 30_000
            readTimeout = 30_000
        }
        val bytes = connection.getInputStream().use { it.readAllBytes() }
        val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        check(actual == digest) { "Unexpected JEMA $jemaVersion archive checksum" }
        val archive = jemaArchive.get().asFile
        archive.parentFile.mkdirs()
        archive.writeBytes(bytes)
    }
}

val unpackJema = tasks.register<Copy>("unpackJema") {
    dependsOn(downloadJema)
    from({ zipTree(jemaArchive.get().asFile) })
    into(layout.buildDirectory.dir("jema/reference"))
}

val jemaSource = layout.projectDirectory.dir("src/jema")
val jemaBuild = layout.buildDirectory.dir("jema/dotnet")
val jemaPublish = layout.buildDirectory.dir("jema/publish")
val publishJemaCodec = tasks.register<Exec>("publishJemaCodec") {
    dependsOn(unpackJema)
    inputs.dir(jemaSource)
    inputs.files(unpackJema)
    outputs.dir(jemaPublish)
    commandLine(
        "dotnet", "publish", jemaSource.file("TrackMix.Jema.csproj").asFile, "-c", "Release",
        "--artifacts-path", jemaBuild.get().asFile, "-o", jemaPublish.get().asFile,
        "-p:JemaReferenceDir=${unpackJema.get().destinationDir.absolutePath}"
    )
}

tasks.processResources {
    from(publishJemaCodec) {
        include("TrackMix.Jema.exe")
        into("trackmix")
    }
}

spmod {
    PluginId = "dev.gaboron.spwtrackmix"
    PluginClass = "dev.gaboron.spwtrackmix.TrackMixPlugin"
    PluginName = "SPW Track Mix"
    PluginProvider = "GaBoron"
    PluginVersion = project.version.toString()
    PluginDescription = "本地 AI 六轨音源分离与 SPW 实时混音"
    PluginHasConfig = true
    PluginOpenSourceUrl = "https://github.com/GaBoron/SPW-Track-Mix"
    PluginPermissions = listOf(
        com.xuncorp.spw.workshop.gradle.PluginPermission.CLASS_TRANSFORM,
        com.xuncorp.spw.workshop.gradle.PluginPermission.LIBRARY_READ
    )
}

tasks.named<Zip>("plugin") {
    archiveFileName.set("spw-track-mix-${project.version}.spmod")
    from("README.md")
    into("licenses") { from("licenses") }
    into("licenses/JEMA") {
        from(unpackJema.map { it.destinationDir.resolve("licenses") })
        from(publishJemaCodec) {
            include("LICENSE.TXT", "THIRD-PARTY-NOTICES.TXT")
            rename { name -> "dotnet-$name" }
        }
    }
}

val pcmCheck = tasks.register<JavaExec>("pcmCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "dev.gaboron.spwtrackmix.PcmChecks"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.register<JavaExec>("recycleCheck") {
    group = "verification"
    description = "Check the real Windows Recycle Bin in an interactive desktop environment."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "dev.gaboron.spwtrackmix.WindowsRecycleChecks"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

val bassCheck = tasks.register<JavaExec>("bassCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    val archive = providers.gradleProperty("spwArchive").orNull
    classpath = files(archive ?: emptyList<Any>()) + sourceSets.test.get().runtimeClasspath
    mainClass = "dev.gaboron.spwtrackmix.BassChecks"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    providers.gradleProperty("bassDirectory").orNull?.let {
        dependsOn("testTrack")
        args(it, layout.buildDirectory.file("fixtures/spw-track-mix-test.wav").get().asFile.absolutePath)
    }
    onlyIf { providers.gradleProperty("bassDirectory").isPresent }
}

tasks.register<JavaExec>("testTrack") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "dev.gaboron.spwtrackmix.ProbeWave"
    args(layout.buildDirectory.file("fixtures/spw-track-mix-test.wav").get().asFile.absolutePath)
}

val hostBindingCheck = tasks.register<JavaExec>("hostBindingCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    val archive = providers.gradleProperty("spwArchive").orNull
    classpath = files(archive ?: emptyList<Any>()) + sourceSets.test.get().runtimeClasspath
    mainClass = "dev.gaboron.spwtrackmix.HostBindingChecks"
    if (archive != null) args(archive)
    onlyIf { archive != null }
}

tasks.test { enabled = false }
tasks.check { dependsOn(pcmCheck, bassCheck, hostBindingCheck) }

val hookVersion = providers.gradleProperty("spwHookHelperVersion").orNull?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: error("Missing spwHookHelperVersion in gradle.properties")
val embeddedHooks = configurations.create("embeddedHooks") {
    isCanBeConsumed = false
    isTransitive = false
}
dependencies.add(embeddedHooks.name, "io.github.gaboron:spw-hook-helper:$hookVersion")
configurations.compileOnly { extendsFrom(embeddedHooks) }
configurations.testImplementation { extendsFrom(embeddedHooks) }

val verifyEmbeddedHooks = tasks.register("verifyEmbeddedHooks") {
    val expected = "spw-hook-helper-$hookVersion.jar"
    val jars = embeddedHooks.elements
    inputs.files(jars)
    doLast {
        val jar = jars.get().single().asFile
        check(jar.name == expected) {
            "SPW Hook Helper version mismatch: expected $expected from gradle.properties, got ${jar.name} ($jar)"
        }
    }
}
tasks.named("compileKotlin") { dependsOn(verifyEmbeddedHooks) }

tasks.named<Zip>("plugin") {
    into("classes") {
        from(embeddedHooks.elements.map { files ->
            val jar = files.single().asFile
            check(jar.name == "spw-hook-helper-$hookVersion.jar") { "Unexpected SPW Hook Helper: $jar" }
            zipTree(jar)
        })
        include("io/github/gaboron/spwhooks/**", "META-INF/spw-hook-helper.kotlin_module")
    }
}
