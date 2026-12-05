# Project ProGuard rules; see build.gradle.kts.

# Keep all native JNI methods
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep generated Termux X11 preference classes and fields
-keep class com.termux.x11.** { *; }
-keep class com.termux.view.** { *; }

