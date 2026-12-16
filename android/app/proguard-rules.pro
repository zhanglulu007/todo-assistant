# kotlinx.serialization, Hilt, Room and OkHttp ship their own consumer rules.

# Shizuku binder IPC and Provider (Phase 2 optional HyperOS Super Island enhancement).
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# Shizuku UserService & AIDL binder classes instantiated by reflection in UID 2000 daemon process.
-keep class com.todoassistant.platform.hyperos.aikey.** { *; }
