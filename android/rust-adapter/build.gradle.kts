// The Android side of the shared Rust crate (../../rust/pubky-app-specs-ffi). The app reaches Rust only through this
// module's public API (PubkyCore, PublicReads); the UniFFI bindings are generated `internal` to it.
// ../../scripts/build-android-rust.sh stages its inputs in generated/ (git-ignored): the bindings, the stripped
// libraries for arm64-v8a and x86_64, and rustls-platform-verifier's Maven directory; and in generated/test-hooks/ the
// test library (the crate with its `android-test-hooks` feature) and its bindings, which only the instrumented test APK
// packages (src/androidTest/).
plugins {
    alias(libs.plugins.android.library)
}

val rustOutputs: Directory = layout.projectDirectory.dir("generated")

android {
    namespace = "app.pubky.rustadapter"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
        // This module's own instrumented tests (src/androidTest), which reach its internal API and the generated
        // bindings: object lifetime and cancellation against the real library. Their test APK holds the module itself.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // As in :app, the instrumented tests run against debug. CI's minified run passes -Ppubky.testBuildType=minified,
    // which here means release with R8 over the whole test APK (this module, the bindings, JNA and coroutines
    // included), under the rules an app gets from consumer-rules.pro, plus proguard-test.pro for the test harness.
    testBuildType =
        if (providers.gradleProperty("pubky.testBuildType").orNull == "minified") "release" else "debug"

    buildTypes {
        release {
            androidTest {
                enableMinification = true
            }
            testProguardFiles("consumer-rules.pro", "proguard-test.pro")
        }
    }

    sourceSets {
        getByName("main") {
            kotlin.directories.add(rustOutputs.dir("kotlin").asFile.path)
            jniLibs.directories.add(rustOutputs.dir("jniLibs").asFile.path)
        }
        // Never in main: the library the app gets holds no test entry point (scripts/android_rust.py checks the APKs).
        getByName("androidTest") {
            kotlin.directories.add(rustOutputs.dir("test-hooks/kotlin").asFile.path)
            jniLibs.directories.add(rustOutputs.dir("test-hooks/jniLibs").asFile.path)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
        targetCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
    }

    lint {
        warningsAsErrors = true
        abortOnError = true
        // As in :app: checks that change with new releases, not with this code.
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion", "NewerVersionAvailable")
    }
}

// Fails early, with the fix, when the Rust outputs were never built in this checkout.
val checkRustOutputs = tasks.register("checkRustOutputs") {
    val required = listOf(
        "kotlin/app/pubky/rustadapter/ffi/pubky_app_specs_ffi.kt",
        "jniLibs/arm64-v8a/libpubky_app_specs_ffi.so",
        "jniLibs/x86_64/libpubky_app_specs_ffi.so",
        "test-hooks/kotlin/app/pubky/rustadapter/ffi/testhooks/pubky_app_specs_ffi.kt",
        "test-hooks/jniLibs/arm64-v8a/libpubky_app_specs_ffi_testing.so",
        "test-hooks/jniLibs/x86_64/libpubky_app_specs_ffi_testing.so",
    ).map { rustOutputs.file(it).asFile }
    doLast {
        val missing = required.filterNot { it.isFile }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Rust outputs missing: ${missing.joinToString()}. From the repository root, run " +
                    "scripts/build-android-rust.sh (android/README.md, \"The Rust crate\").",
            )
        }
    }
}
tasks.named("preBuild") { dependsOn(checkRustOutputs) }

dependencies {
    // The bindings' public API is coroutines (suspend functions): callers need them too.
    api(libs.kotlinx.coroutines.android)
    implementation(variantOf(libs.jna) { artifactType("aar") })
    implementation(libs.rustls.platform.verifier)

    testImplementation(libs.junit)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
