# Tor's native library calls back into these classes by name.
-keep class org.torproject.jni.** { *; }
-keep class net.freehaven.tor.control.** { *; }
# Room, Compose and OkHttp ship their own consumer rules.

# ML Kit (QR scanner) creates its components by reflection from the manifest's registrar names. Without this, R8 drops their
# constructors and the scanner fails to start in release builds ("QR scanning isn't available on this device").
-keep class com.google.mlkit.** { *; }
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
-keep class com.google.firebase.components.** { *; }
