# Only for the `minified` build type (the release build signed with the debug key), so the minified smoke test
# (src/androidTest/kotlin/app/pubky/RustCrateSmokeTest.kt) finds what it calls. R8 removes code the app itself does not
# use yet; the release build keeps no more than the app needs.
-keep class app.pubky.PubkyApplication { public *; }
-keep class app.pubky.AppContainer { public *; }
-keep class app.pubky.rustadapter.PubkyCore { public *; }
-keep class app.pubky.rustadapter.PublicReads { public *; }
-keep class app.pubky.rustadapter.PublicReadException { *; }
-keep class app.pubky.rustadapter.PublicReadException$* { *; }
