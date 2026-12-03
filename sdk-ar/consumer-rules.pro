# UseSense door scan (ai.usesense:sdk-ar) consumer rules.
# The core SDK finds the provider by its class name or a META-INF/services entry,
# so the class and its no-argument constructor must survive shrinking.
-keep class com.usesense.sdk.ar.ArDoorScanProvider { public <init>(); *; }
-keep class com.usesense.sdk.ar.DoorScanActivity
# ARCore ships its own consumer rules; nothing here renames it.
-dontwarn com.google.ar.core.**
