# UseSense Human at Address (ai.usesense:sdk-address) consumer rules.
# The manifest names the module's activities, receivers and FileProvider, and
# WorkManager creates its workers by class name: all must survive shrinking.
# The core SDK's own rules keep com.usesense.sdk.** as well; these say it here
# too, so the module does not depend on them.
-keep class com.usesense.sdk.address.** { *; }
-keep class com.usesense.sdk.door.** { *; }
-keep class com.usesense.sdk.flows.UseSenseFileProvider { *; }
-keep class * extends androidx.work.ListenableWorker { public <init>(android.content.Context, androidx.work.WorkerParameters); }
