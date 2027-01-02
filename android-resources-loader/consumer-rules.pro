# Prevent R8 from vertically merging Backend/ProviderFactory into Api30/Api30Providers or
# narrowing ScopedResourceLoader.backend onto API 30+ ResourcesLoader/ResourcesProvider classes
# when running on API 27-29.
-keep,allowshrinking,allowobfuscation interface io.github.jichuo1.meguviz.android.resourcesloader.ScopedResourceLoader$Backend
-keep,allowshrinking,allowobfuscation interface io.github.jichuo1.meguviz.android.resourcesloader.ScopedResourceLoader$ProviderFactory
-keep,allowshrinking,allowobfuscation class io.github.jichuo1.meguviz.android.resourcesloader.ScopedResourceLoader$Api30 {
    <init>(android.content.res.Resources);
    <methods>;
}
-keep,allowshrinking,allowobfuscation class io.github.jichuo1.meguviz.android.resourcesloader.ScopedResourceLoader$Api30Providers {
    <methods>;
}
