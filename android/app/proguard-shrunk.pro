# Only for the `shrunk` build type (README.md, "The features under R8"): the test harness, which finds the tests by name and
# by annotation. Every rule here is one release does not have, so each names nothing but the harness and the tests' own entry
# points. Never a class of the app: R8 has the tests in view and keeps, renames and rewrites the app's code with their calls. If
# the run fails without a rule for app code, release needs it too: it belongs in proguard-rules.pro.

# A test class, by the name the runner is given, with what JUnit calls or reads in it.
-keep @org.junit.runner.RunWith class app.pubky.** { <init>(); }
-keepclassmembers @org.junit.runner.RunWith class app.pubky.** {
    @org.junit.Test <methods>;
    @org.junit.Before <methods>;
    @org.junit.After <methods>;
    @org.junit.Rule <methods>;
    @org.junit.Rule <fields>;
}
# The harness itself.
-keep class androidx.test.** { *; }
-keep class org.junit.** { *; }
-keep class junit.** { *; }
-keep class org.hamcrest.** { *; }
# ReleaseApplicationRunner has Android make this one from its class, a constructor call R8 does not see: without the rule it is
# left abstract and without a constructor.
-keep,allowobfuscation class app.pubky.testnet.CountingApplication { <init>(); }
# The crate's test library: the native symbols spell this class and its methods.
-keepclasseswithmembers class app.pubky.testhooks.TestHooksNetwork {
    native <methods>;
}
