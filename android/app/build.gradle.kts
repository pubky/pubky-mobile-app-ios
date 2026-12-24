import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApplicationBuildType
import com.android.build.api.variant.BuiltArtifactsLoader
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * The scheme of the links Pubky Ring opens to return to the app, for one build type. The only place it is set: the
 * manifest's filter (the `authCallbackScheme` placeholder) and the links Kotlin builds and accepts
 * (`BuildConfig.AUTH_CALLBACK_SCHEME`) both come from here. Every build type has its own, because they install side by
 * side and two apps with one scheme would make Android ask which to open.
 */
fun ApplicationBuildType.authCallbackScheme(scheme: String) {
    manifestPlaceholders["authCallbackScheme"] = scheme
    buildConfigField("String", "AUTH_CALLBACK_SCHEME", "\"$scheme\"")
}

/** The build type :macrobenchmark measures. */
val BENCHMARK = "benchmark"

/** The build type that is the debug build and its instrumented tests in one APK, with release's R8 over all of it. */
val SHRUNK = "shrunk"

android {
    // The Kotlin package and R class. Independent of the application ID below: changing the ID never moves code.
    namespace = "app.pubky"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()

    defaultConfig {
        // The iOS bundle ID, chosen by the maintainer on 21 December 2026 (android/README.md,
        // "Identity"). The only place the application ID is set; build types add suffixes to it.
        applicationId = "app.pubky.mobile"
        // Decided the same day (same section of the README); the value lives in gradle/libs.versions.toml.
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // The ABIs the Rust crate is built for (../scripts/build-android-rust.sh). Also drops the other ABIs JNA's AAR
        // carries (armeabi-v7a, x86).
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    // Instrumented tests run against debug by default. CI's minified smoke run passes -Ppubky.testBuildType=minified,
    // which runs them against the R8 build (connectedMinifiedAndroidTest).
    testBuildType = providers.gradleProperty("pubky.testBuildType").getOrElse("debug")

    buildTypes {
        debug {
            // Installs beside a release build of the same app.
            applicationIdSuffix = ".debug"
            authCallbackScheme("pubkyapp-debug")
        }
        release {
            authCallbackScheme("pubkyapp")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Unsigned: no signing key exists yet, and none is ever committed.
        }
        // The release build (R8 on, not debuggable) signed with the local debug key, so it installs on an emulator.
        // The minified smoke tests of the Rust integration run against it.
        create("minified") {
            initWith(getByName("release"))
            applicationIdSuffix = ".minified"
            // Not release's, which initWith copied: this build has its own application ID and installs beside it.
            authCallbackScheme("pubkyapp-minified")
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            // What the minified smoke test calls that the app does not use yet, and the test APK's own R8 rules.
            proguardFiles("proguard-minified.pro")
            testProguardFiles("proguard-minified-test.pro")
        }
        // What :macrobenchmark measures: the release build over the synthetic feed (README.md, "Performance measurements").
        // Never distributed.
        create(BENCHMARK) {
            initWith(getByName("release"))
            applicationIdSuffix = ".benchmark"
            authCallbackScheme("pubkyapp-benchmark")
            signingConfig = signingConfigs.getByName("debug")
            isProfileable = true
            matchingFallbacks += listOf("release")
        }
        // The debug build's code and the instrumented tests, compiled as one app that instruments itself, so that the features
        // run after release's R8 (README.md, "The features under R8"). R8 sees the tests as callers like any other and renames
        // both sides together: no rule keeps the app's code for them. Never distributed.
        create(SHRUNK) {
            initWith(getByName("release"))
            applicationIdSuffix = ".shrunk"
            authCallbackScheme("pubkyapp-shrunk")
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            proguardFiles("proguard-shrunk.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
        targetCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
    }

    buildFeatures {
        compose = true
        // For AUTH_CALLBACK_SCHEME (authCallbackScheme above).
        buildConfig = true
    }

    sourceSets {
        // The synthetic feed: in these three builds and, as check<Variant>SyntheticFeed makes sure, in no other.
        for (name in listOf("debug", BENCHMARK, SHRUNK)) getByName(name) { kotlin.directories.add("src/synthetic/kotlin") }
        // src/sharedTest/: the JVM tests' stand-in for the crate's media rules and its inputs, which the instrumented
        // CrateV1MediaNamesTest compares with the crate. The instrumented Nexus tests read the JVM tests' fixtures.
        getByName("test") {
            kotlin.directories.add("src/sharedTest/kotlin")
        }
        getByName("androidTest") {
            kotlin.directories.add("src/sharedTest/kotlin")
            resources.directories.add("src/test/resources")
        }
        // The debug build's code, and what androidTest and androidTestDebug are made of (above and below), as the app's own.
        getByName(SHRUNK) {
            for (name in listOf("debug", "androidTest", "androidTestDebug", "sharedTest")) kotlin.directories.add("src/$name/kotlin")
            resources.directories.add("src/test/resources")
            jniLibs.directories.add(rootDir.resolve("rust-adapter/generated/test-hooks/jniLibs").path)
        }
        // The crate's test library (../scripts/build-android-rust.sh), for the account's testnet run (app.pubky.testnet):
        // in the debug instrumentation APK and the shrunk build, never in the app's (scripts/android_rust.py check-apk).
        if (testBuildType == "debug") {
            getByName("androidTestDebug") {
                jniLibs.directories.add(rootDir.resolve("rust-adapter/generated/test-hooks/jniLibs").path)
            }
        }
    }

    packaging {
        // libphonenumber's rules for short numbers and for finding numbers in text, which the app does not use.
        resources.excludes += listOf(
            "com/google/i18n/phonenumbers/data/ShortNumberMetadataProto_*",
            "com/google/i18n/phonenumbers/data/PhoneNumberAlternateFormatsProto_*",
        )
    }

    lint {
        // Lint covers the library modules the app depends on, and any warning fails the build.
        checkDependencies = true
        warningsAsErrors = true
        abortOnError = true
        // Checks whose result changes with the calendar or with new releases, not with this code: they would turn a
        // green build red without a commit. Versions move only by editing gradle/libs.versions.toml.
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion", "NewerVersionAvailable", "OldTargetApi")
    }
}

dependencies {
    implementation(project(":rust-adapter"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.coil.core)
    implementation(libs.coil.network.okhttp)
    implementation(libs.libphonenumber)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    // The empty activity the Compose test rule hosts its content in; debug-only, never in a release build.
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // The shrunk build is the app and its instrumented tests: what androidTest and debug have, as its own.
    for (library in listOf(
        libs.androidx.compose.ui.test.junit4, libs.androidx.test.ext.junit, libs.androidx.test.runner, libs.androidx.compose.ui.test.manifest,
    )) "${SHRUNK}Implementation"(library)
}

/**
 * A marker-based check of which app an APK holds: every dex file and the manifest are searched for strings that only one
 * part of the code has, and that R8 does not rename. The minified and release builds must hold the real account's (the
 * relay it signs in through, the service a sign-up asks for its code, the directory of its feed's pictures) and none of the debug build's code
 * (src/debug/) or the synthetic feed (src/synthetic/). The benchmark build, by its name, is the other way round: it must hold
 * the feed's own markers, and none of the real account's, which would make requests, or of the debug build's others. The
 * feed's are its `.invalid` Nexus host, its cache directory name, a fixture author's name and its clips'; the debug
 * build's its package and application class, the scripted account's directory and secret, the scripted writes' drafts and the
 * file that remembers the real account. The debug APK must hold all of them, so the search is shown to find what it looks for, and so must
 * the shrunk APK, with the instrumented tests' own (their runner and the crate's test library), which no other build may hold; a
 * variant with no APK to search fails. Runs with every `assemble` of the variant, so CI's `assembleMinified` runs it. It
 * is a search for known strings: neither a proof that no other debug code is present nor that the real account works.
 */
abstract class SyntheticFeedCheck : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty

    @get:Internal
    abstract val loader: Property<BuiltArtifactsLoader>

    /** The markers the APK must hold, and those it must not. */
    @get:Input
    abstract val required: ListProperty<String>

    @get:Input
    abstract val forbidden: ListProperty<String>

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val artifacts = loader.get().load(apkDirectory.get())
            ?: throw GradleException("No APK found in ${apkDirectory.get().asFile}")
        if (artifacts.elements.isEmpty()) throw GradleException("No APK listed in ${apkDirectory.get().asFile}: nothing was searched")
        val lines = mutableListOf<String>()
        for (element in artifacts.elements) {
            val apk = File(element.outputFile)
            val found = ZipFile(apk).use { zip ->
                zip.entries().asSequence()
                    .filter { it.name == "AndroidManifest.xml" || (it.name.startsWith("classes") && it.name.endsWith(".dex")) }
                    .flatMap { entry ->
                        val bytes = zip.getInputStream(entry).use { it.readBytes() }
                        (MARKERS + TEST_MARKERS).filter { marker -> contains(bytes, marker) }.map { "${entry.name}: $it" }
                    }
                    .toList()
            }
            val missing = required.get().filter { marker -> found.none { it.endsWith(": $marker") } }
            if (missing.isNotEmpty()) {
                throw GradleException("${apk.name} lacks code this build must hold (the markers of app/build.gradle.kts): $missing")
            }
            val unwanted = found.filter { entry -> forbidden.get().any { entry.endsWith(": $it") } }
            if (unwanted.isNotEmpty()) throw GradleException("${apk.name} contains code this build must not hold (the markers of app/build.gradle.kts): $unwanted")
            lines += "${apk.name}: holds the ${required.get().size} markers it must and none of the ${forbidden.get().size} it must not"
        }
        report.get().asFile.writeText(lines.joinToString("\n", postfix = "\n"))
    }

    private fun contains(haystack: ByteArray, marker: String): Boolean =
        listOf(marker.toByteArray(Charsets.UTF_8), marker.toByteArray(Charsets.UTF_16LE)).any { needle -> indexOf(haystack, needle) >= 0 }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (start in 0..haystack.size - needle.size) {
            for (offset in needle.indices) if (haystack[start + offset] != needle[offset]) continue@outer
            return start
        }
        return -1
    }

    companion object {
        /** The synthetic feed's own, which the benchmark build holds too: kept in step with SyntheticNexus. */
        val FEED_MARKERS = listOf("synthetic-nexus.invalid", "nexus-cache-synthetic", "Fixture Ada", "synthetic-media")

        /** The real account's: kept in step with SignInPolicy, HomegateService and RealAccount. */
        val REAL_MARKERS = listOf("httprelay.pubky.app/inbox", "homegate.pubky.app", "real-account-pictures")

        /** The package of the feed and of the debug build's code. */
        const val PACKAGE_MARKER = "app/pubky/debug/"

        /** All of them, which only the debug build holds: kept in step with DebugPubkyApplication, ScriptedAccount, ScriptedWrites and AccountLaunches too. */
        val MARKERS = FEED_MARKERS + REAL_MARKERS + PACKAGE_MARKER + listOf(
            "account-synthetic",
            "synthetic-account-secret",
            "DebugPubkyApplication",
            "composer-drafts-synthetic",
            // The launches with an extra (AccountLaunches): the other builds have one account and remember none.
            "debug-real-account",
        )

        /** The instrumented tests', which are in the shrunk build's APK and otherwise in one of their own: their runner, and the library TestnetRunner loads. */
        val TEST_MARKERS = listOf("androidx/test/runner/", "pubky_app_specs_ffi_testing")
    }
}

/**
 * The modules whose files the release APK is made of, one `group:name:version` a line: what licences/generate.py writes notices for, and what
 * LicenceNoticesTest checks they are complete against (README.md, "Licence notices"). A module without a file of its own ships nothing: a
 * BOM, or a multiplatform library's root, which stands for its Android module.
 */
abstract class ShippedModules : DefaultTask() {
    @get:Input
    abstract val modules: SetProperty<String>

    @get:OutputFile
    abstract val list: RegularFileProperty

    @TaskAction
    fun write() = list.get().asFile.writeText(modules.get().sorted().joinToString("\n", postfix = "\n"))
}

val writeShippedModules = tasks.register<ShippedModules>("writeShippedModules") {
    val classpath = configurations.named("releaseRuntimeClasspath").flatMap { configuration ->
        configuration.incoming.artifactView { componentFilter { it is ModuleComponentIdentifier } }.artifacts.resolvedArtifacts
    }
    modules.set(classpath.map { artifacts -> artifacts.map { it.id.componentIdentifier.displayName }.toSet() })
    list.set(layout.buildDirectory.file("shipped-modules.txt"))
}

// LicenceNoticesTest reads them. The toolchain and the lock file are the crate's.
tasks.withType<Test>().configureEach {
    val crate = rootDir.resolve("../rust/pubky-app-specs-ffi")
    for ((name, file) in mapOf(
        "pubky.shippedModules" to writeShippedModules.flatMap { it.list }.map { it.asFile },
        "pubky.cargoLock" to provider { crate.resolve("Cargo.lock") },
        "pubky.rustToolchain" to provider { crate.resolve("rust-toolchain.toml") },
        "pubky.licences" to provider { projectDir.resolve("src/main/assets/licenses") },
    )) {
        inputs.files(file).withPropertyName(name).withPathSensitivity(PathSensitivity.RELATIVE)
        jvmArgumentProviders.add { listOf("-D$name=${file.get()}") }
    }
}

/** R8 rules that have it take its names from a list of its own, none of which it would give by itself: no name of R8's has a "_". */
abstract class OtherNames : DefaultTask() {
    @get:OutputFile
    abstract val rules: RegularFileProperty

    /** Beside [rules], which name it without a path. */
    @get:OutputFile
    abstract val names: RegularFileProperty

    @TaskAction
    fun write() {
        // More than there are classes, which need the most: once a list is used up, R8 goes on with its own names.
        names.get().asFile.writeText((0 until 30_000).joinToString("\n", postfix = "\n") { "n_${it.toString(36)}" })
        rules.get().asFile.writeText(
            listOf("obfuscationdictionary", "classobfuscationdictionary", "packageobfuscationdictionary")
                .joinToString("\n", postfix = "\n") { "-$it ${names.get().asFile.name}" },
        )
    }
}

val otherNames = tasks.register<OtherNames>("writeOtherNames") {
    rules.set(layout.buildDirectory.file("other-names/rules.pro"))
    names.set(layout.buildDirectory.file("other-names/names.txt"))
}

androidComponents {
    // Only for the shrunk build, which the upgrade run installs over itself (README.md, "An update and a recovery build"): another version
    // number, and other names from R8. No other build reads either.
    onVariants(selector().withBuildType(SHRUNK)) { variant ->
        providers.gradleProperty("pubky.shrunkVersionCode").orNull?.let { code -> variant.outputs.forEach { it.versionCode.set(code.toInt()) } }
        when (val names = providers.gradleProperty("pubky.shrunkNames").orNull) {
            null -> Unit
            "other" -> variant.proguardFiles.add(otherNames.flatMap { it.rules })
            else -> throw GradleException("pubky.shrunkNames is \"other\" or not given, not \"$names\"")
        }
    }
    onVariants { variant ->
        val name = variant.name.replaceFirstChar { it.uppercase() }
        val check = tasks.register<SyntheticFeedCheck>("check${name}SyntheticFeed") {
            apkDirectory.set(variant.artifacts.get(SingleArtifact.APK))
            loader.set(variant.artifacts.getBuiltArtifactsLoader())
            val expected = when (variant.buildType) {
                "debug" -> SyntheticFeedCheck.MARKERS
                SHRUNK -> SyntheticFeedCheck.MARKERS + SyntheticFeedCheck.TEST_MARKERS
                BENCHMARK -> SyntheticFeedCheck.FEED_MARKERS
                "release", "minified" -> SyntheticFeedCheck.REAL_MARKERS
                else -> throw GradleException("Say here what an APK of the build type ${variant.buildType} must hold")
            }
            required.set(expected)
            val tolerated = if (variant.buildType == BENCHMARK) listOf(SyntheticFeedCheck.PACKAGE_MARKER) else emptyList()
            forbidden.set(SyntheticFeedCheck.MARKERS + SyntheticFeedCheck.TEST_MARKERS - expected.toSet() - tolerated.toSet())
            report.set(layout.buildDirectory.file("reports/synthetic-feed/${variant.name}.txt"))
        }
        tasks.matching { it.name == "assemble$name" }.configureEach { dependsOn(check) }
    }
}
