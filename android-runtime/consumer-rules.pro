# Keep Atomic*FieldUpdater target field names intact while permitting dead-code shrinking (no allowobfuscation).
-keepclassmembers,allowshrinking class io.github.jichuo1.meguviz.android.runtime.core.RetiringRegistry$Lease {
    volatile io.github.jichuo1.meguviz.android.runtime.core.AdapterRegistry snapshot;
}
-keepclassmembers,allowshrinking class io.github.jichuo1.meguviz.android.runtime.core.RetiringRegistry$PermitStripe {
    volatile int active;
}
-keepclassmembers,allowshrinking class io.github.jichuo1.meguviz.android.runtime.core.RetiringRegistry$SlotStripe {
    volatile int leases;
}

# Prevent R8 from vertically merging or inlining API 37.2 MemoryBudgetManager isolation into MemoryBudgetObserver.
-keep,allowshrinking,allowobfuscation class io.github.jichuo1.meguviz.android.runtime.platform.MemoryBudgetApi37 {
    static io.github.jichuo1.meguviz.android.runtime.platform.MemoryBudgetApi37 observe(...);
    static io.github.jichuo1.meguviz.android.runtime.platform.MemoryBudgetObserver observeShared(...);
}
-keep,allowshrinking,allowobfuscation class io.github.jichuo1.meguviz.android.runtime.platform.MemoryBudgetApi37$Relay
-keepclassmembers class io.github.jichuo1.meguviz.android.runtime.platform.MemoryBudgetApi37$Relay {
    public void onOverBudget(long);
}
-keep,allowshrinking,allowobfuscation class io.github.jichuo1.meguviz.android.runtime.platform.MemoryBudgetApi37$UnregisterTask
-keepclassmembers,allowobfuscation class io.github.jichuo1.meguviz.android.runtime.platform.MemoryBudgetApi37$UnregisterTask {
    public void run();
}
# Consumers may compile against SDK 37.0 (per aarMetadata), which omits API 37.2 MemoryBudgetManager stubs.
-dontwarn android.app.MemoryBudgetManager
-dontwarn android.app.MemoryBudgetManager$OnOverBudgetListener
