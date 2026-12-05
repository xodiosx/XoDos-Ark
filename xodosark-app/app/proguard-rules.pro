# Project ProGuard rules; see build.gradle.kts.

# Keep all classes, fields, and methods in app.xodos2 for Rust JNI FindClass lookups
-keep class app.xodos2.** { *; }

# Keep all native JNI methods
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep generated Termux X11 preference classes and fields
-keep class com.termux.x11.** { *; }
-keep class com.termux.view.** { *; }
-keep class com.miroir.** { *; }
l
-keep class com.mt.** { *; }

