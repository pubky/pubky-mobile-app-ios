plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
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
        }
        release {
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
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    // The empty activity the Compose test rule hosts its content in; debug-only, never in a release build.
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
