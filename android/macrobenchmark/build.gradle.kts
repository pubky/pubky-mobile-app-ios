import com.android.build.api.variant.TestAndroidComponentsExtension

// Measures the app's `benchmark` build on a device (../README.md, "Performance measurements"). A test APK of its own: nothing here
// is in any build of the app. CI runs none of its tasks.
plugins {
    alias(libs.plugins.android.test)
}

android {
    namespace = "app.pubky.macrobenchmark"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()
    targetProjectPath = ":app"
    // A process of its own, which can stop and start the app's.
    experimentalProperties["android.experimental.self-instrumenting"] = true

    defaultConfig {
        // Macrobenchmark can measure an app that is not debuggable from Android 10 on.
        minSdk = 29
        targetSdk = libs.versions.targetSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // It refuses an emulator otherwise. The numbers of one are not a phone's.
        testInstrumentationRunnerArguments["androidx.benchmark.suppressErrors"] = "EMULATOR"
    }

    buildTypes {
        create("benchmark") {
            isDebuggable = true
            signingConfig = signingConfigs.getByName("debug")
            // The app's libraries have no `benchmark` build; installing the app resolves them from here too.
            matchingFallbacks += "release"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
        targetCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
    }
}

// Only over the app's build of the same name: `assembleDebug` and the like do nothing here.
extensions.configure<TestAndroidComponentsExtension> {
    beforeVariants(selector().all()) { it.enable = it.buildType == "benchmark" }
}

dependencies {
    implementation(libs.androidx.benchmark.macro.junit4)
    implementation(libs.androidx.test.ext.junit)
    implementation(libs.androidx.test.runner)
    implementation(libs.androidx.test.uiautomator)
}
