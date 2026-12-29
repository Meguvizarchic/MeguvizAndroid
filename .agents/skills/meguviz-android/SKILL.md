---
name: meguviz-android
description: 在 Android 工程中接入 MeguvizAndroid（Central 1.2.0 与 main 下一版本预备：WindowSession、LifecycleAdapters、ViewScope、BoundedMailbox 含无句柄快路径、ResourceScope、InsetsSlot、MemoryBudgetObserver、ScopedResourceLoader），或将手工 Activity/Fragment/Dialog 监听管理、无界 Handler.post 更新 View、WeakHashMap<View, Binding> 泄漏环与冲突的 WindowInsets/Callback 写法迁移至作用域化绑定。涉及原生界面树与声明式属性系统时转交 MeguvizUI，涉及可复用绘制配方与 FlightCache 时转交 MeguvizDrawable，涉及玻璃 blur/折射材质与动效时转交 LumenCoacervationEngine。
---

# MeguvizAndroid 接入与迁移

面向需要接入作用域化窗口会话与有界任务调度、或改造存量生命周期与异步回调泄漏的 Android 工程，按以下四个阶段完成盘点、选型、迁移与验证。

## 第 1 阶段：盘点工程现状

1. **检查构建配置与编译基线（双轨区分）**
   - 读取 `settings.gradle(.kts)`、`build.gradle(.kts)`、`gradle/libs.versions.toml` 与模块 `AndroidManifest.xml`。
   - 确认工程满足基线：`compileSdk` 为 `37` 或更新版本，`minSdk` 为 `27` 或更高，Java 编译目标为 `17`（`JavaVersion.VERSION_17` 不变）。
   - **Kotlin 元数据与发布边界检查（务必先确认消费方用 Central `1.2.0` 还是源码 `main`）**：
     - **Maven Central 已发布 `1.2.0`**：以 Kotlin `2.4.21` 编译，`meguviz-android-window` 携带 Kotlin `2.4.0` 元数据，Kotlin 消费方须使用 Kotlin `2.3+`。
     - **当前源码 `main`（下一发布版预备）**：Gradle `9.9.4`、AGP `9.5.3`、Kotlin `2.5.0`，`meguviz-android-window` 携带 Kotlin `2.5.0` 元数据（Kotlin 消费方须使用 Kotlin `2.4+`，推荐 `2.5.0`）；因 AGP 9 内置 Kotlin，四模块本地候选 POM 均传递引入 `kotlin-stdlib:2.5.0`。纯 Java 消费方无 Kotlin 编译器版本门槛。
     - **严禁照搬未发布符号**：本技能及参考文档中标注 **`[main / 下一版本]`** 的 API 尚未包含在已发布 Central `1.2.0` 中；消费 Central `1.2.0` 时请仅使用 `1.2.0` 已有接口。
2. **检索存量调用点与高频风险**
   - **头号红线 — `WeakHashMap<View, Binding>` 反向强引用泄漏环**：若以 `View` 为键存入 `WeakHashMap`，而值对象（或其持有的 `ViewScope`/回调闭包）强引用该 `View`/`Context`，`WeakHashMap` 键永不回收，直接导致 Activity/View 泄漏。必须改由 `WindowSession.own(...)` / `ViewScope.own(...)` / `ownBinding(...)` 托管释放。
   - 手工生命周期监听：在 `onStart`、`onStop`、`onDestroy` 中分散注册和移除回调，或 Fragment 误绑定自身生命周期而非 `viewLifecycleOwner`。
   - 跨线程更新 UI 与热路径分配：后台线程直调 `Handler.post` / `View.post`、每处 `new MainThreadDispatcher()`、循环逐条 `offer*` 产生冗余锁竞争与分配、或在列表复用后写回旧数据。
   - 覆盖式系统槽位：直接调用 `ViewCompat.setOnApplyWindowInsetsListener`、`Window.setCallback` 或 `ViewTreeObserver.addOnPreDrawListener`，导致多宿主覆盖或分离后漏释。
   - 内存预算与资源域误用：把 `MemoryBudgetObserver` 回调的 `budgetBytes` 参数错当当前用量、绑主线程 Looper 导致回收期 ANR，或直接改 `Context.getTheme().applyStyle(...)` 而未通知 `ResourceScope`。
3. **输出短评估后再改代码**
   - 列出待改造页面/宿主类型、目标依赖轨（Central `1.2.0` vs 源码 `main`）、所需窗口权限级别（`OWN_WINDOW` / `APPLY_LOCAL` / `OBSERVE`），以及 Kotlin / `compileSdk` 基线是否达标。

## 第 2 阶段：选择模块与接入依赖

确认构建脚本启用 `google()` 与 `mavenCentral()`（全系列仅使用 Maven Central，无 JitPack）。四个模块均已在 Maven Central 发布 `1.2.0`（`groupId`：`io.github.jichuo1.meguviz`，`minSdk 27`），可直接写版本或导入 `io.github.jichuo1.meguviz:meguviz-bom:1.2.0`：

| 场景 | 选用模块 | 传递依赖与说明 |
| --- | --- | --- |
| Activity / Fragment / Dialog 自动或手动生命周期桥 | `meguviz-android-lifecycle` | 主入口；传递引入 `meguviz-android-window`、`androidx.lifecycle:lifecycle-runtime`、`androidx.appcompat` |
| 非 AndroidX `Activity`、窗口会话、`InsetsSlot`、Kotlin 扩展 | `meguviz-android-window` | 不引入 AppCompat/Lifecycle；传递引入 `meguviz-android-runtime` 与 `androidx.core:core:1.19.1` |
| 纯作用域、有界邮箱、帧调度、无锁 `RetiringRegistry`、资源域、内存预算观察 | `meguviz-android-runtime` | 不引入 AndroidX；含 `MemoryBudgetObserver`（API 37.2 运行时探测，消费方仍仅需 `compileSdk 37`） |
| API 30+ 动态从 APK 加载与替换资源 | `meguviz-android-resources-loader` | 可选；API 27–29 调用 `open` 返回 `Status.UNSUPPORTED` |

```kotlin
dependencies {
    implementation(platform("io.github.jichuo1.meguviz:meguviz-bom:1.2.0"))
    implementation("io.github.jichuo1.meguviz:meguviz-android-lifecycle")
    // 仅在需要动态加载外部 APK 资源时按需加入：
    // implementation("io.github.jichuo1.meguviz:meguviz-android-resources-loader")
}
```

**边界与转交原则**：不接入未使用的桥接库。需要完整原生 View 树与声明式属性调度时，转交 `$meguviz-ui`（桥接 `meguviz-ui-android-bridge:1.2.0`）；需要跨 View/Compose 复用的绘制配方或 `FlightCache` 时，转交 `$meguviz-drawable`（`meguviz-drawable-meguviz-android:1.2.0`）；需要玻璃 blur/折射材质与手势动效时，转交 `$lumen-coacervation-engine`（核心 `io.github.jichuo1:lumen-engine:1.6.6`，`lumen-bridge-meguviz-android` 在 Central 最新已发布 `1.6.2`、源码 `main` 随 `1.6.6` 对齐，独立发布版本，不在 `1.2.0` BOM 内）。

## 第 3 阶段：执行最小迁移与快路径对齐

### 1. 核心骨架（Central `1.2.0` 与 `main` 通用）

```java
// 1. 在 ComponentActivity / AppCompatActivity 的 onCreate 中打开并自动绑定窗口会话
WindowSession session = LifecycleAdapters.openWindow(
        this, WindowSession.Permission.OWN_WINDOW);

// 2. 为目标 View 建立作用域、绑定租约与有界邮箱
ViewScope rowScope = session.scope(targetView);
final BindingLease lease = rowScope.binding(ResourceState.ALL); // 捕获局部 final 变量，勿捕获可变字段
BoundedMailbox mailbox = rowScope.openMailbox(16, 32, 8);
BoundedMailbox.Slot slot = mailbox.newSlot(); // newSlot 必须在主线程调用

// 3. 后台线程安全提交最新状态；rebind() 会立即作废旧 WorkToken
BoundedMailbox.Submission sub = mailbox.offerState(slot, lease.token(), () ->
        rowScope.commit(lease, () -> renderOnMainThread(rowScope.view())));
if (!sub.accepted()) {
    // 邮箱拒收（容量满或已关闭）时不会触发 release，如有自持资源须在此立即释放
}
```

### 2. Fragment View 与非 AndroidX Dialog 对齐

```java
// Fragment：必须绑定到 viewLifecycleOwner，并于 onDestroyView 置空引用
ViewScope fragmentScope = hostSession.scope(view);
LifecycleAdapters.bindFragmentView(this, fragmentScope);

// Dialog 或原生 Activity：使用独立会话与 ManualWindowOwner
WindowSession dialogSession = WindowSession.open(
        dialog.getWindow(), dialog.getContext(),
        getPackageName() + ":dialog", WindowSession.Permission.OWN_WINDOW);
ManualWindowOwner manualOwner = new ManualWindowOwner(dialogSession);
manualOwner.onStart();
dialog.setOnDismissListener(d -> manualOwner.onDismiss());
```

### 3. 快路径显式指引（笨拙写法 vs 推荐快路径）

| 场景 | 笨拙写法（避免） | 推荐快路径 | 可用版本 |
| --- | --- | --- | --- |
| 宿主绑定表（**头号红线**） | `WeakHashMap<View, Binding>` 且 `Binding` 强引 `View` | `ViewScope.own(...)` / `ownBinding(...)` / `WindowSession.own(...)` | Central `1.2.0`+ |
| 主线程分发器 | 每处 `new MainThreadDispatcher()` | `MainThreadDispatcher.shared()` | `[main / 下一版本]` |
| 高频免句柄投递 | 循环逐条 `offerState` / `offerCommand` | `tryOfferState` / `tryOfferCommand`（无 `release` 稳态 `0 B/offer`）或 `Offers.submitWithoutHandles()`；`1.2.0` 复用 `Offers.submit()` / Kotlin `offers.submitBatch { ... }` | `Offers`: `1.2.0`+；`tryOffer*` / `submitWithoutHandles`: `[main / 下一版本]` |
| 帧截止时间/预算 | `tick.deadlineNanos()` / `tick.workBudgetNanos(...)`（装箱 `Long`） | `tick.hasDeadline()` + `deadlineNanosOr(fb)` / `workBudgetNanosOr(now, reserve, fb)` / `expectedPresentationNanosOr(fb)` | `[main / 下一版本]` |
| 查询 Insets 边值 | 遍历 `snapshot.types()` 累加 | `snapshot.combined(typeMask)`（直接解包 `long[]`，零中间分配） | `1.2.0`+（`main` 零中间分配加固） |
| 蒙层收 Insets 偏移子视图 | 在 `observe` 内手写 `WeakReference<View>` + 手动基线 | `slot.applyMarginsToOwnedContainer(childView, mask)` / `applyPaddingToOwnedContainer(childView, mask)` | `[main / 下一版本]` |
| 同步子组件激活/关闭 | 自行串联 `onStart`/`onStop`/`onAttach` 标志位 | `lifecycle.observeActive(active -> ...)` + `lifecycle.onClose(...)` + `channel.isClosed()` / `onClose(...)` | `[main / 下一版本]` |
| Kotlin dp 与次版本判断 | `(16 as Number).toPx(ctx)`；直接读 `SDK_INT_FULL` | `16.toPx(ctx)` / `16f.toPx(res)`；`AndroidVersion.isAtLeastFull(37, 2)` | `[main / 下一版本]` |
| 主题变更 | 直接 `context.getTheme().applyStyle(...)` | `resourceScope.applyStyle(styleId, force)`（自动调用 `invalidateTheme()`） | Central `1.2.0`+ |
| API 37.2 内存预算 | 绑主线程 Looper 且把回调 `long` 当当前用量 | 传后台 `HandlerThread` Looper，`observeProcess` / `observePackage` 回调中读 `observer.snapshot().processUsageBytes`（或 `packageUsageBytes`） | `observeProcess`: `1.2.0`+；`observePackage`: `[main / 下一版本]` |

### 4. 线程、权限与回退铁律

1. **主线程约束**：`openWindow`、`WindowSession.open`、`scope`、`rebind`、`commit`、`close`、`newSlot`、`setPaused`、`onClose` 等均只能在 owner（主）线程调用；仅 `BoundedMailbox.offer*`、`tryOffer*`、`Offers`、`pendingStateCount`/`pendingCommandCount`/`isClosed`、`LifecycleScope.requestClose()`、`RetiringRegistry.tryAcquire/Lease` 与 `ScopedResourceLoader.prepareApk` 允许跨线程调用。
2. **窗口权限边界**：同一 `Window` 同时只允许一个 `Permission.OWN_WINDOW` 会话；插件宿主或只读观察方必须使用 `OBSERVE` 或 `APPLY_LOCAL`。
3. **槽位接管与释放**：`InsetsSlot.claimExclusive` 独占监听器，交还外部接管前先调用 `handOffToExternalOwner()`；`WindowCallbackLease` 与 `Registration` 均遵循幂等 `close()`。
4. **低版本回退**：`ScopedResourceLoader.open` 在 API 27–29 返回 `Status.UNSUPPORTED` 且 `loader == null`；`MemoryBudgetObserver.observeProcess` / `observePackage` 在低于 API 37.2 时返回 `null`（其 `snapshot()` 与 `close()` 必须在注册时传入的同一 `Looper` 线程调用）。

> **按需深入阅读**：完整模块坐标、双轨公开 API 签名与家族桥接说明见 [API 与模块速查](references/api-and-modules.md)；存量写法迁移对照、高频反模式、异常排障与回退方案见 [迁移对照与排障](references/migration-patterns.md)。

## 第 4 阶段：验证与交付清单

1. **消费方工程验证**
   - 依赖对齐校验：`./gradlew :app:dependencies --configuration debugRuntimeClasspath`，确认全部 `meguviz-android-*` 制品版本一致且无 `kotlin-stdlib` 冲突。
   - 编译、Lint 与混淆构建：`./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease`。
   - 生命周期与并发行为核对：覆盖屏幕旋转重建、列表项 `rebind()` 后迟到结果丢弃、Fragment `onDestroyView` 释放、Dialog 关闭、窗口销毁后后台线程 `offer*`/`tryOffer*` 返回 `REJECTED_CLOSED`。
2. **MeguvizAndroid 仓库源码自检（维护本库时执行）**
   - 完整宿主门禁（要求 `JAVA_HOME` 指向 JDK 25 或 JDK 27；与 GitHub Actions `.github/workflows/verify.yml` 的 `host-linux` + `host-windows` 自动 CI 对齐）：
     - Linux / macOS：`./gradlew dumpApi --console=plain --no-daemon && python3 scripts/verification.py consumer-pin && ./gradlew verifyHost --console=plain --no-daemon`
     - Windows PowerShell：`pwsh -File scripts/run-gradle.ps1 dumpApi; python scripts/verification.py consumer-pin; pwsh -File scripts/run-gradle.ps1 verifyHost`
   - 仅源码未动本地候选校验值时，直接运行 `./gradlew verifyHost --console=plain --no-daemon`（覆盖四模块 329 项单测与负例门禁、Lint、`dumpApi`、独立 `samples` R8 构建）。
   - 单模块调试运行（Robolectric SDK 37 需 JDK 21+）：`./gradlew :android-runtime:testDebugUnitTest :android-window:testDebugUnitTest :android-lifecycle:testDebugUnitTest :android-resources-loader:testDebugUnitTest --no-daemon`。
3. **回退检查与交付摘要**
   - 核对所有自注册 `Registration`、`WindowSession` 与 `ScopedResourceLoader` 在异常或退出路径均可到达 `close()`，且不存在 `WeakHashMap<View, Binding>` 反向强引用环。
   - 交付摘要须明确：接入模块与版本轨（Central `1.2.0` 或源码 `main`）、改动文件与权限级别、实测通过的验证命令及范围，以及按页面独立回退步骤。
