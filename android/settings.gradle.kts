pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // rustls-platform-verifier's Kotlin component, only from the Maven directory inside the locked
        // rustls-platform-verifier-android crate, which ../scripts/build-android-rust.sh stages here. Never from a
        // remote repository; its checksum is in gradle/verification-metadata.xml like every other artifact.
        exclusiveContent {
            forRepository {
                maven {
                    name = "rustlsPlatformVerifier"
                    url = uri("rust-adapter/generated/maven")
                }
            }
            filter { includeGroup("rustls") }
        }
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "pubky-android"

include(":app")
include(":rust-adapter")
// Measures the app on a device; nothing depends on it.
include(":macrobenchmark")
