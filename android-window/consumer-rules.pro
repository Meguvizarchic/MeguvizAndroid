# Prevent R8 from inlining API 33+ PackageManager.ComponentInfoFlags isolation into API 27-32 paths.
-keep,allowshrinking,allowobfuscation class io.github.jichuo1.meguviz.android.extensions.PackageManagerApi33 {
    android.content.pm.ActivityInfo getActivityInfo(android.content.pm.PackageManager, android.content.ComponentName);
}
