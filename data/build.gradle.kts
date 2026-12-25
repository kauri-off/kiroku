plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
    id("com.google.devtools.ksp")
    alias(libs.plugins.room)
}

android {
    namespace = "io.github.kauri_off.kiroku.data"
    compileSdk {
        version =
            release(
                libs.versions.sdk.compile
                    .get()
                    .toInt(),
            ) {
                minorApiLevel =
                    libs.versions.sdk.compileMinor
                        .get()
                        .toInt()
            }
    }

    defaultConfig {
        minSdk =
            libs.versions.sdk.min
                .get()
                .toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    sourceSets.named("test") {
        assets.directories += "schemas"
    }

    // The databases the app's earlier versions wrote, for the migration on a device's own SQLite.
    sourceSets.named("androidTest") {
        assets.directories += "src/test/resources/databases"
    }

    // The app's preview build takes this module with the tools of its debug menu, as its debug build does.
    buildTypes {
        create("preview") {
            initWith(getByName("release"))
        }
    }

    sourceSets.named("preview") {
        kotlin.directories += "src/debug/kotlin"
    }

    lint {
        error += setOf("MissingTranslation", "ExtraTranslation", "MissingQuantity")
        warningsAsErrors = false
        abortOnError = true
    }
}

room {
    schemaDirectory("$projectDir/schemas")
}

// A device may hold any exported version, so its file never changes; a new version's file fails the build once, to be committed.
tasks.named("copyRoomSchemas") {
    val schemas = layout.projectDirectory.dir("schemas").asFile
    val before =
        layout.buildDirectory
            .dir("room/schemas-before")
            .get()
            .asFile
    val files = { directory: File ->
        directory
            .walkTopDown()
            .filter { it.isFile }
            .associateBy { it.relativeTo(directory).path }
    }
    val identity = { file: File -> Regex("\"identityHash\": \"(\\w+)\"").find(file.readText())?.groupValues?.get(1) }
    doFirst {
        before.deleteRecursively()
        if (schemas.exists()) schemas.copyRecursively(before)
    }
    doLast {
        val exported = files(before)
        val now = files(schemas)
        val changed = exported.filter { (path, file) -> now[path]?.let(identity) != identity(file) }
        for ((path, file) in changed) file.copyTo(schemas.resolve(path), overwrite = true)
        if (changed.isNotEmpty()) {
            throw GradleException(
                "The database's entities no longer match the exported schema " +
                    changed.keys.joinToString { "data/schemas/$it" } +
                    ", which a database on a device may hold. Raise KirokuDatabase.VERSION and add a migration from that " +
                    "version to the new one; the exported file is kept as it was. A version that is not on main yet: " +
                    "delete its file and build again.",
            )
        }
        val added = now.keys - exported.keys
        if (added.isNotEmpty()) {
            throw GradleException("A new version's schema is exported now: commit ${added.joinToString { "data/schemas/$it" }}.")
        }
    }
}

// Section 11.1: the signed-in recorder's answers stay outside every checkout; the tests that need them read them there.
val selectedOwnerRecordings =
    providers
        .gradleProperty("kiroku.ownerRecordings")
        .orElse(providers.environmentVariable("KIROKU_OWNER_RECORDINGS"))

val ownerRecordings: String =
    selectedOwnerRecordings
        .orElse(providers.systemProperty("user.home").map { "$it/.local/share/kiroku/owner-recordings" })
        .get()

val mangaMutationCapture = providers.gradleProperty("kiroku.mangaMutationCapture")
val publicMangaReplay = providers.environmentVariable("KIROKU_PUBLIC_MANGA_REPLAY")
val trackedPaths =
    providers
        .exec {
            workingDir(rootDir)
            commandLine("git", "ls-files", "-z")
        }.standardOutput.asBytes

tasks.withType<Test>().configureEach {
    inputs.property("trackedPaths", trackedPaths)
    mangaMutationCapture.orNull?.let { path ->
        systemProperty("kiroku.mangaMutationCapture", path)
        inputs.files(file(path)).withPropertyName("kiroku.mangaMutationCapture")
    }
    publicMangaReplay.orNull?.let { paths ->
        systemProperty("kiroku.publicMangaReplay", paths)
        inputs.files(paths.split(File.pathSeparator).map { fileTree(it) }).withPropertyName("kiroku.publicMangaReplay")
    }
    systemProperty("kiroku.ownerRecordings", ownerRecordings)
    systemProperty("kiroku.ownerRecordings.explicit", selectedOwnerRecordings.isPresent)
    inputs.files(fileTree(ownerRecordings)).withPropertyName("ownerRecordings")
}

// The public answers whose titles the sandbox reads (SandboxTitles.Answers) and Tenrai's answers it gives
// (SandboxTenrai.Files), copied into the debug and preview builds' assets and nothing else of the recorded ones.
abstract class SandboxAssets : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val answers: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val tenrai: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copy() {
        val recorded = output.get().asFile.resolve("recorded")
        recorded.deleteRecursively()
        recorded.mkdirs()
        answers.files.forEach { it.copyTo(File(recorded, it.name)) }
        val scores = output.get().asFile.resolve("tenrai")
        scores.deleteRecursively()
        scores.mkdirs()
        tenrai.files.forEach { it.copyTo(File(scores, it.name)) }
    }
}

val sandboxAnswers =
    listOf(
        "title_airing",
        "title_film",
        "title_finished",
        "title_no_related",
        "title_not_yet_aired",
        "title_unknown_episode_count",
        "ranking_airing",
        "ranking_upcoming",
    )

val sandboxTenrai =
    listOf(
        "airing.200.json",
        "few_votes.200.json",
        "not_yet_aired.200.json",
        "popular.200.json",
        "unknown.404.json",
    )

val sandboxAssets =
    tasks.register<SandboxAssets>("sandboxAssets") {
        val files = sandboxAnswers.map { layout.projectDirectory.file("src/test/resources/mal/recorded/$it.200.json") }
        val scores = sandboxTenrai.map { layout.projectDirectory.file("src/test/resources/tenrai/recorded/$it") }
        answers.from(files)
        tenrai.from(scores)
        doFirst { check((files + scores).all { it.asFile.isFile }) { "A public answer the sandbox reads is missing" } }
    }

androidComponents {
    onVariants(selector().withBuildType("debug")) { it.sources.assets?.addGeneratedSourceDirectory(sandboxAssets, SandboxAssets::output) }
    onVariants(selector().withBuildType("preview")) { it.sources.assets?.addGeneratedSourceDirectory(sandboxAssets, SandboxAssets::output) }
}

// A schema exported in the same run reaches the unit tests' assets.
tasks.named { it.endsWith("UnitTestAssets") }.configureEach { mustRunAfter("copyRoomSchemas") }

dependencies {
    api(project(":core"))
    implementation(libs.okhttp)
    implementation(libs.retrofit)
    implementation(libs.retrofit.converter.kotlinx.serialization)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    implementation(libs.datastore)
    implementation(libs.datastore.preferences)
    implementation(libs.browser)

    testImplementation(project(":core")) {
        capabilities { requireFeature("contract") }
    }
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.robolectric)
    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.room.testing)

    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
}

// Section 11.1: no task depends on it, and it runs only as the one task of a build.
tasks.register<JavaExec>("recordMalAnswers") {
    description =
        "Asks MAL the requests of ClientIdRequests and stores the answers. " +
        "The client id is the property kiroku.malClientId and nothing else."
    val named = gradle.startParameter.taskNames.map { it.substringAfterLast(':') } == listOf(name)
    val fromTheBuild =
        mapOf(
            "KIROKU_RECORD_CLIENT_ID" to providers.gradleProperty("kiroku.malClientId"),
            "KIROKU_RECORD_PUBLIC_USER" to providers.gradleProperty("kiroku.recordPublicUser"),
            "KIROKU_RECORD_PRIVATE_USER" to providers.gradleProperty("kiroku.recordPrivateUser"),
            "KIROKU_RECORD_ONLY" to providers.gradleProperty("kiroku.recordOnly"),
        )
    classpath(provider { tasks.named<Test>("testDebugUnitTest").get().classpath })
    mainClass = "io.github.kauri_off.kiroku.data.recorder.RecordMalKt"
    args(
        layout.projectDirectory
            .dir("src/test/resources/mal/recorded")
            .asFile.path,
        layout.buildDirectory
            .dir("recorded-run")
            .get()
            .asFile.path,
    )
    doFirst {
        check(named) { "recordMalAnswers calls MAL: it runs only as the one task of a build" }
        fromTheBuild.forEach { (name, value) -> (this as JavaExec).environment(name, value.getOrElse("")) }
    }
}

// Section 11.1: AniList's answers for M3; no task depends on it, and it runs only as the one task of a build.
tasks.register<JavaExec>("recordAniListAnswers") {
    description = "Asks AniList the requests of AniListRequests, one at a time, and stores the answers."
    val named = gradle.startParameter.taskNames.map { it.substringAfterLast(':') } == listOf(name)
    val only = providers.gradleProperty("kiroku.recordOnly")
    classpath(provider { tasks.named<Test>("testDebugUnitTest").get().classpath })
    mainClass = "io.github.kauri_off.kiroku.data.recorder.RecordAniListKt"
    args(
        layout.projectDirectory
            .dir("src/test/resources/anilist/recorded")
            .asFile.path,
        layout.buildDirectory
            .dir("anilist-run")
            .get()
            .asFile.path,
    )
    doFirst {
        check(named) { "recordAniListAnswers calls AniList: it runs only as the one task of a build" }
        (this as JavaExec).environment("KIROKU_RECORD_ONLY", only.getOrElse(""))
    }
}

// Section 11.1: Tenrai's answers of a title's votes per score; no task depends on it, and it runs only as the one task of a build.
tasks.register<JavaExec>("recordTenraiAnswers") {
    description = "Asks Tenrai the requests of TenraiRequests, one at a time, and stores the answers."
    val named = gradle.startParameter.taskNames.map { it.substringAfterLast(':') } == listOf(name)
    val only = providers.gradleProperty("kiroku.recordOnly")
    classpath(provider { tasks.named<Test>("testDebugUnitTest").get().classpath })
    mainClass = "io.github.kauri_off.kiroku.data.recorder.RecordTenraiKt"
    args(
        layout.projectDirectory
            .dir("src/test/resources/tenrai/recorded")
            .asFile.path,
        layout.buildDirectory
            .dir("tenrai-run")
            .get()
            .asFile.path,
    )
    doFirst {
        check(named) { "recordTenraiAnswers calls Tenrai: it runs only as the one task of a build" }
        (this as JavaExec).environment("KIROKU_RECORD_ONLY", only.getOrElse(""))
    }
}

// Applies the sanitiser again to answers that are stored, by default the recorded ones; it asks MAL nothing.
tasks.register<JavaExec>("sanitiseMalAnswers") {
    description = "Brings the stored answers of MAL up to the sanitiser's rules."
    classpath(provider { tasks.named<Test>("testDebugUnitTest").get().classpath })
    mainClass = "io.github.kauri_off.kiroku.data.recorder.SanitiseStoredKt"
    args(
        providers
            .gradleProperty("kiroku.recordedIn")
            .orElse("data/src/test/resources/mal/recorded")
            .map {
                rootProject.layout.projectDirectory
                    .dir(it)
                    .asFile.path
            }.get(),
    )
}
