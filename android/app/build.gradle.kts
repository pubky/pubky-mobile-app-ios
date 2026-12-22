import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApplicationBuildType
import com.android.build.api.variant.BuiltArtifactsLoader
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
        // src/sharedTest/: the JVM tests' stand-in for the crate's media rules and its inputs, which the instrumented
        // CrateV1MediaNamesTest compares with the crate. The instrumented Nexus tests read the JVM tests' fixtures.
        getByName("test") {
            kotlin.directories.add("src/sharedTest/kotlin")
        }
        getByName("androidTest") {
            kotlin.directories.add("src/sharedTest/kotlin")
            resources.directories.add("src/test/resources")
        }
        // The crate's test library (../scripts/build-android-rust.sh), for the account's testnet run (app.pubky.testnet):
        // in the debug instrumentation APK only, never in an app APK (scripts/android_rust.py check-apk).
        if (testBuildType == "debug") {
            getByName("androidTestDebug") {
                jniLibs.directories.add(rootDir.resolve("rust-adapter/generated/test-hooks/jniLibs").path)
            }
        }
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
    implementation(libs.coil.core)
    implementation(libs.coil.network.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    // The empty activity the Compose test rule hosts its content in; debug-only, never in a release build.
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

/**
 * A marker-based check that the debug build's synthetic feed (src/debug/) is in no other APK: every dex file and the
 * manifest of each minified and release APK is searched for strings only that code holds, and the build fails if any is
 * there. The markers are its `.invalid` Nexus host, its cache directory name, a fixture author's name (content, which
 * R8 does not rename), its package, its application class, the scripted account's directory and secret, and, as no other
 * build runs the account engine yet, the relay it signs in through and the directory of the real feed's pictures. The debug APK is searched too and must hold all of them,
 * so the search is shown to find what it looks for; a variant with no APK to search fails. Runs with every `assemble`
 * of the variant, so CI's `assembleMinified` runs it. It is a search for known strings, not a proof that no other
 * debug code is present.
 */
abstract class SyntheticFeedCheck : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty

    @get:Internal
    abstract val loader: Property<BuiltArtifactsLoader>

    /** True for the debug build, which must contain the synthetic feed; false for the builds that must not. */
    @get:Input
    abstract val expectSynthetic: Property<Boolean>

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
                        MARKERS.filter { marker -> contains(bytes, marker) }.map { "${entry.name}: $it" }
                    }
                    .toList()
            }
            val missing = MARKERS.filter { marker -> found.none { it.endsWith(": $marker") } }
            if (expectSynthetic.get() && missing.isNotEmpty()) {
                throw GradleException("${apk.name} should hold the synthetic feed but lacks: $missing. Update MARKERS in app/build.gradle.kts.")
            }
            if (!expectSynthetic.get() && found.isNotEmpty()) {
                throw GradleException("${apk.name} contains the debug build's synthetic feed: $found")
            }
            lines += "${apk.name}: ${if (expectSynthetic.get()) "holds all ${MARKERS.size} markers" else "holds none of ${MARKERS.size} markers"}"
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
        /** What only the debug build holds: kept in step with SyntheticNexus, DebugPubkyApplication, ScriptedAccount and RealNexus. */
        val MARKERS = listOf(
            "synthetic-nexus.invalid",
            "nexus-cache-synthetic",
            "Fixture Ada",
            "app/pubky/debug/",
            "account-synthetic",
            "synthetic-account-secret",
            // Not the debug code's own: the sign-in engine's relay (SignInPolicy), as only the debug build has an engine yet.
            "httprelay.pubky.app/inbox",
            "DebugPubkyApplication",
            // The real feed's pictures (RealNexus): only the debug build has a real feed yet.
            "real-account-pictures",
        )
    }
}

androidComponents {
    onVariants { variant ->
        val name = variant.name.replaceFirstChar { it.uppercase() }
        val check = tasks.register<SyntheticFeedCheck>("check${name}SyntheticFeed") {
            apkDirectory.set(variant.artifacts.get(SingleArtifact.APK))
            loader.set(variant.artifacts.getBuiltArtifactsLoader())
            expectSynthetic.set(variant.buildType == "debug")
            report.set(layout.buildDirectory.file("reports/synthetic-feed/${variant.name}.txt"))
        }
        tasks.matching { it.name == "assemble$name" }.configureEach { dependsOn(check) }
    }
}
