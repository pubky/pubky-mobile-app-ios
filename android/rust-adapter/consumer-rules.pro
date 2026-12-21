# R8 rules for any app that depends on this module.

# JNA finds classes, fields and methods by name and calls back into Java from native code.
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
# JNA's desktop-only paths (AWT); never reached on Android.
-dontwarn java.awt.**

# UniFFI's generated bindings (internal to this module): JNA reads the Library interface's methods, Structure fields and
# Callback methods by name.
-keep class app.pubky.rustadapter.ffi.** { *; }

# The crate's JNI entry point: the native symbol spells out this class and method name.
-keep class app.pubky.rustadapter.RustPlatform {
    native <methods>;
}

# rustls-platform-verifier's Kotlin component: the Rust verifier loads it and calls it by name through JNI.
-keep, includedescriptorclasses class org.rustls.platformverifier.** { *; }
