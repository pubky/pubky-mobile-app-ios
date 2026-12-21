# R8 rules for the minified build type's instrumentation test APK only (-Ppubky.testBuildType=minified).
# Error Prone's annotations, which the AndroidX test libraries carry, name a javac-only class; nothing reads it at run time.
-dontwarn javax.lang.model.element.Modifier
