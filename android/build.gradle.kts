// Plugins are declared here once, with their versions from gradle/libs.versions.toml, and applied by the modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    // Never applied: AGP compiles Kotlin itself. Declaring it puts Kotlin's Gradle plugin at the catalog's version
    // on the build classpath, in place of the older one AGP depends on.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
