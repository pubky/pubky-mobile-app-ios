# R8 rules for this module's own instrumented test APK in the minified run only (-Ppubky.testBuildType=minified, which
# tests release with R8 over the whole test APK). consumer-rules.pro is applied too, as an app applies it. No default
# rules apply to a library's test APK, so the test harness is kept here: the runner, JUnit and the test classes are
# found by name and by annotation. Everything under test (this module, coroutines, the bindings' callers) is left to R8.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep @org.junit.runner.RunWith class * { *; }
-keep class androidx.test.** { *; }
-keep class org.junit.** { *; }
-keep class junit.** { *; }
-keep class org.hamcrest.** { *; }
# androidx.test carries Error Prone's annotations by name only (the app's test APK gets them from its other
# dependencies); nothing reads them at run time.
-dontwarn com.google.errorprone.annotations.**
# What the test APK's manifest names (the device admin, the crash-process service) and the test library's JNI entry
# point, whose symbol spells out the class and method. The callbacks the tests pass to Rust are left to R8, as M3's will
# be: only consumer-rules.pro keeps the bindings they plug into.
-keep class app.pubky.rustadapter.testhooks.TestDeviceAdmin { <init>(); }
-keep class app.pubky.rustadapter.testhooks.CallbackCrashService { <init>(); }
-keepclasseswithmembernames class app.pubky.rustadapter.testhooks.TestHooksPlatform {
    native <methods>;
}
