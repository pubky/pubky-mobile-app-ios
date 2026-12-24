# Only for the `minified` build type (the release build signed with the debug key), so the minified smoke test
# (src/androidTest/kotlin/app/pubky/RustCrateSmokeTest.kt) finds what it calls. R8 removes code the app itself does not
# use yet; the release build keeps no more than the app needs.
-keep class app.pubky.PubkyApplication { public *; }
-keep class app.pubky.AppContainer { public *; }
-keep class app.pubky.rustadapter.PubkyCore { public *; }
-keep class app.pubky.rustadapter.PublicReads { public *; }
-keep class app.pubky.rustadapter.PublicReadException { *; }
-keep class app.pubky.rustadapter.PublicReadException$* { *; }
# The Nexus client, for NexusDecodingTest and CrateV1MediaNamesTest, which call the app's copy: its public API, which R8
# may otherwise remove or rename where the app itself does not need it by name, and nothing else.
# kotlinx.serialization's generated serializers ($$serializer), its runtime and rust-adapter's V1MediaRules are left to R8
# and the libraries' own rules, as the app's own use will leave them.
-keep class !app.pubky.nexus.**$$serializer, app.pubky.nexus.** { public *; }

# The instrumentation APK leaves out every library the app already has and calls the app's copies, so what the test
# runner, JUnit and the minified tests (RustCrateSmokeTest, the app.pubky.nexus ones) use from them must survive R8
# here, or the run fails on the device (the runner itself crashed on androidx.tracing.Trace, then on Lambda's
# constructor, whose unused parameter R8 had dropped). CI's `android_rust.py check-test-apk` lists anything missing:
# keep it below. Whole classes, so the next use of one costs no new rule; `**` covers a Kotlin facade's multifile parts.
-keep class androidx.concurrent.futures.CallbackToFutureAdapter** { *; }
-keep class androidx.tracing.Trace { *; }
-keep class com.google.common.util.concurrent.ListenableFuture { *; }
-keep class kotlin.LazyKt** { *; }
-keep class kotlin.Result { *; }
-keep class kotlin.Result$* { *; }
-keep class kotlin.ResultKt** { *; }
-keep class kotlin.TuplesKt { *; }
-keep class kotlin.collections.AbstractIterator { *; }
-keep class kotlin.collections.CollectionsKt** { *; }
-keep class kotlin.collections.MapsKt** { *; }
-keep class kotlin.collections.SetsKt** { *; }
-keep class kotlin.coroutines.intrinsics.IntrinsicsKt** { *; }
-keep class kotlin.io.CloseableKt { *; }
-keep class kotlin.io.FilesKt** { *; }
-keep class kotlin.io.TextStreamsKt** { *; }
-keep class kotlin.ranges.RangesKt** { *; }
-keep class kotlin.text.StringsKt** { *; }
# The base classes and helpers every compiled Kotlin lambda and coroutine uses (Lambda, SuspendLambda, Ref, Intrinsics):
# R8 rewrites their constructors to what the app alone calls, so these two packages are kept whole.
-keep class kotlin.coroutines.jvm.internal.** { *; }
-keep class kotlin.jvm.internal.** { *; }
-keep class kotlin.reflect.KClass { *; }
-keep class kotlin.time.Duration** { *; }
-keep class kotlinx.coroutines.BuildersKt** { *; }
-keep class kotlinx.coroutines.CancellableContinuation { *; }
-keep class kotlinx.coroutines.CancellableContinuationImpl { *; }
-keep class kotlinx.coroutines.Dispatchers { *; }
-keep class kotlinx.coroutines.ExecutorsKt** { *; }
-keep class kotlinx.coroutines.TimeoutKt** { *; }
