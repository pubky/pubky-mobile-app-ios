# Only for the `minified` build type (the release build signed with the debug key), so the minified smoke test
# (src/androidTest/kotlin/app/pubky/RustCrateSmokeTest.kt) finds what it calls. R8 removes code the app itself does not
# use yet; the release build keeps no more than the app needs.
-keep class app.pubky.PubkyApplication { public *; }
-keep class app.pubky.AppContainer { public *; }
-keep class app.pubky.rustadapter.PubkyCore { public *; }
-keep class app.pubky.rustadapter.PublicReads { public *; }
-keep class app.pubky.rustadapter.PublicReadException { *; }
-keep class app.pubky.rustadapter.PublicReadException$* { *; }

# The instrumentation APK does not carry the app's libraries: it calls the copies in the app, so whatever
# RustCrateSmokeTest calls in the Kotlin standard library and kotlinx.coroutines must survive R8 here. These are the
# members its compiled code references (runBlocking and the coroutine state machine's helpers); a static check found
# each one removed without these rules. The `**` patterns cover the facade classes' multifile parts.
-keep class kotlinx.coroutines.BuildersKt** { public static *** runBlocking*(...); }
-keep class kotlin.ResultKt** { public static void throwOnFailure(java.lang.Object); }
-keep class kotlin.coroutines.intrinsics.IntrinsicsKt** { public static java.lang.Object getCOROUTINE_SUSPENDED(); }
-keep class kotlin.coroutines.jvm.internal.SpillingKt** { public static *; }
-keep class kotlin.jvm.internal.Intrinsics { public static boolean areEqual(...); }
