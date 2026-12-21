// The Android side of the shared Rust crate (../../rust/pubky-app-specs-ffi). Empty in this first slice: the next
// change adds the UniFFI Kotlin bindings (generated, git-ignored, internal to this module), the native libraries for
// arm64-v8a and x86_64, JNA, and the R8 rules they need. The app reaches Rust only through this module.
plugins {
    alias(libs.plugins.android.library)
}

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
