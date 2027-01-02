# Prevent R8 from inlining API 29+ Activity.registerActivityLifecycleCallbacks isolation into API 27-28 paths.
-keep,allowshrinking,allowobfuscation class io.github.jichuo1.meguviz.android.lifecycle.LifecycleAdapters$ActivityCallbacksApi29 {
    static void register(android.app.Activity, android.app.Application$ActivityLifecycleCallbacks);
    static void unregister(android.app.Activity, android.app.Application$ActivityLifecycleCallbacks);
}
