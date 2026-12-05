# The UniFFI-generated classes are reached through JNI by name.
-keep class uniffi.** { *; }

# The Rust core is loaded by name.
-keepclasseswithmembernames class * {
    native <methods>;
}
