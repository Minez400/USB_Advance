# ProGuard / R8 consumer rules for :core module

# Preserve native JNI methods
-keepclasseswithmembernames class * {
    native <methods>;
}

# Preserve JNI bridge classes and callback interfaces (including external implementors)
-keep class org.usbadvance.core.fs.nativebridge.** { *; }
-keep class * implements org.usbadvance.core.fs.nativebridge.NativeIoCallback { *; }
-keep class * implements org.usbadvance.core.fs.nativebridge.NativeVfsBlockReader { *; }
-keep class * implements org.usbadvance.core.fs.nativebridge.ExFatDirectoryVisitor { *; }
-keep class * implements org.usbadvance.core.fs.nativebridge.ExFatContiguityVisitor { *; }

# Preserve core storage models and contracts
-keep class org.usbadvance.core.storage.model.** { *; }
-keep class org.usbadvance.core.storage.api.** { *; }

# Preserve libsu root execution components
-keep class com.topjohnwu.superuser.** { *; }
-dontwarn com.topjohnwu.superuser.**
