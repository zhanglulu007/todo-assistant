# kotlinx.serialization, Hilt, Room and OkHttp ship their own consumer rules.
# Keep app-specific Glance ActionCallback and reflection rules here.

# Glance ActionCallbacks are instantiated by class name via reflection at runtime.
-keep class * implements androidx.glance.appwidget.action.ActionCallback {
    public <init>();
}

# Glance AppWidget classes & receivers referenced by AppWidgetManager / preview generation.
-keep class com.todoassistant.widget.** extends androidx.glance.appwidget.GlanceAppWidget {
    public <init>();
}
-keep class com.todoassistant.widget.** extends androidx.glance.appwidget.GlanceAppWidgetReceiver {
    public <init>();
}

# Shizuku binder IPC and Provider (Phase 2 optional HyperOS Super Island enhancement).
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# Shizuku UserService & AIDL binder classes instantiated by reflection in UID 2000 daemon process.
-keep class com.todoassistant.platform.hyperos.aikey.** { *; }
