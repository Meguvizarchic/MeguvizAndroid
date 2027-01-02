---
name: meguviz-android
description: 在 Android 工程中接入 MeguvizAndroid（1.2.3 / Central 1.2.0 基线：WindowSession、LifecycleAdapters、ViewScope、BoundedMailbox 含无句柄快路径、ResourceScope、InsetsSlot、MemoryBudgetObserver、ScopedResourceLoader），或将手工 Activity/Fragment/Dialog 监听管理、无界 Handler.post 更新 View、WeakHashMap<View, Binding> 泄漏环与冲突的 WindowInsets/Callback 写法迁移至作用域化绑定。涉及原生界面树与声明式属性系统时转交 MeguvizUI，涉及可复用绘制配方与 FlightCache 时转交 MeguvizDrawable，涉及玻璃 blur/折射材质与动效时转交 LumenCoacervationEngine。
---

# MeguvizAndroid 接入与迁移

面向需要接入作用域化窗口会话与有界任务调度、或改造存量生命周期与异步回调泄漏的 Android 工程，按以下四个阶段完成盘点、选型、迁移与验证。

## 第 1 阶段：盘点工程现状

1. **检查构建配置与编译基线**
   - 读取 `settings.gradle(.kts)`、`build.gradle(.kts)`、`gradle/libs.versions.toml` 与模块 `AndroidManifest.xml`。
   - 确认工程满足基线：`compileSdk` 为 `37` 或更新版本，`minSdk` 为 `27` 或更高，Java 编译目标为 `17`（`JavaVersion.VERSION_17` 不变）。
   - **Kotlin 元数据与版本差异检查（先确认消费方使用 `1.2.3` 还是历史 Central `1.2.0`）**：
     - **当前版本 `1.2.3`（`main`）**：Gradle `9.9.4`、AGP `9.5.3`、Kotlin `2.5.0`，`meguviz-android-window` 携带 Kotlin `2.5.0` 元数据（Kotlin 消费方须使用 Kotlin `2.4+`，推荐 `2.5.0`）并显式声明 `kotlin-stdlib:2.5.0`；根配置启用 `kotlin.stdlib.default.dependency=false`，使 `android-runtime`、`android-resources-loader`、`android-lifecycle` 三个纯 Java 模块自身保持 0 `kotlin-stdlib` 直接依赖（其中 `runtime` 与 `resources-loader` 传递闭包亦零 `kotlin-stdlib`）。纯 Java 消费方无 Kotlin 编译器版本限制。四模块均随 AAR 提供 `consumer-rules.pro` 保护 R8 混淆构建。
     - **历史 Maven Central 已发布 `1.2.0`**：以 Kotlin `2.4.21` 编译，`meguviz-android-window` 携带 Kotlin `2.4.0` 元数据，Kotlin 消费方须使用 Kotlin `2.3+`。
     - **避免在 `1.2.0` 工程误用新增 API**：消费 Central `1.2.0` 时，应核对参考文档中的可用版本说明，避免误调仅包含于 `1.2.3` 的新增入口。
2. **检索存量调用点与高频风险**
   - **`WeakHashMap<View, Binding>` 反向强引用泄漏**：若以 `View` 为键存入 `WeakHashMap`，而值对象（或其持有的 `ViewScope`/回调闭包）强引用该 `View`/`Context`，`WeakHashMap` 键将无法回收，导致 Activity/View 泄漏。应改由 `WindowSession.own(...)` / `ViewScope.own(...)` / `ownBinding(...)` 托管释放。
   - 手工生命周期监听：在 `onStart`、`onStop`、`onDestroy` 中分散注册和移除回调，或 Fragment 误绑定自身生命周期而非 `viewLifecycleOwner`。
   - 跨线程更新 UI 与热路径分配：后台线程直调 `Handler.post` / `View.post`、每处 `new MainThreadDispatcher()`、循环逐条 `offer*` 产生冗余锁竞争与分配、或在列表复用后写回旧数据。
   - 覆盖式系统槽位：直接调用 `ViewCompat.setOnApplyWindowInsetsListener`、`Window.setCallback` 或 `ViewTreeObserver.addOnPreDrawListener`，导致多宿主覆盖或分离后漏释。
   - 内存预算与资源域误用：把 `MemoryBudgetObserver` 回调的 `budgetBytes` 参数错当当前用量、绑主线程 Looper 导致回收期 ANR，或直接改 `Context.getTheme().applyStyle(...)` 而未通知 `ResourceScope`。
3. **输出短评估后再改代码**
   - 列出待改造页面/宿主类型、目标版本（Central `1.2.0` 或源码 `1.2.3`）、所需窗口权限级别（`OWN_WINDOW` / `APPLY_LOCAL` / `OBSERVE`），以及 Kotlin / `compileSdk` 基线是否达标。

## 第 2 阶段：选择模块与接入依赖

确认构建脚本启用 `google()` 与 `mavenCentral()`（全系列仅使用 Maven Central，无 JitPack）。四个模块均已在 Maven Central 发布 `1.2.0`（`groupId`：`io.github.jichuo1.meguviz`，`minSdk 27`），可直接写版本或导入 `io.github.jichuo1.meguviz:meguviz-bom:1.2.0`：

| 场景 | 选用模块 | 传递依赖与说明 |
| --- | --- | --- |
| AndroidX Activity / 原生裸 `Activity` / Fragment / Dialog 生命周期桥 | `meguviz-android-lifecycle` | 主入口；纯 Java 模块（自身 0 `kotlin-stdlib` 直接依赖），传递引入 `meguviz-android-window`、`androidx.lifecycle:lifecycle-runtime`、`androidx.appcompat` |
| 窗口会话、`ViewScope`、`InsetsSlot`、Kotlin 扩展 | `meguviz-android-window` | 不引入 AppCompat/Lifecycle；传递引入 `meguviz-android-runtime`、`androidx.core:core:1.19.1` 与 `kotlin-stdlib:2.5.0` |
| 纯作用域、有界邮箱、共享 VSync 帧调度、无锁 `RetiringRegistry`、资源域、内存预算观察 | `meguviz-android-runtime` | 纯 Java（零 AndroidX、零 `kotlin-stdlib`）；含 `MemoryBudgetObserver`（API 37.2 运行时探测，消费方仍仅需 `compileSdk 37`） |
| API 30+ 动态从 APK 加载与替换资源 | `meguviz-android-resources-loader` | 可选；纯 Java（零 AndroidX、零 `kotlin-stdlib`）；API 27–29 调用 `open` 返回 `Status.UNSUPPORTED` |

```kotlin
dependencies {
    implementation(platform("io.github.jichuo1.meguviz:meguviz-bom:1.2.0"))
    implementation("io.github.jichuo1.meguviz:meguviz-android-lifecycle")
    // 仅在需要动态加载外部 APK 资源时按需加入：
    // implementation("io.github.jichuo1.meguviz:meguviz-android-resources-loader")
}
```

**边界与协作原则**：MeguvizAndroid 可独立运行，不接入未使用的桥接库。同页并用多库时，由 MeguvizAndroid 托管窗口会话、生命周期、Insets 与 API 37.2 内存预算观察；需要声明式原生 View 树与属性调度时转交 `$meguviz-ui`（桥接 `meguviz-ui-android-bridge:1.2.0`）；需要可复用绘制配方与 `FlightCache`（含 `DrawableMemoryPolicies` 内存裁剪）时转交 `$meguviz-drawable`（`meguviz-drawable-meguviz-android:1.2.0`）；需要玻璃 blur/折射材质与手势动效时转交 `$lumen-coacervation-engine`（核心 `io.github.jichuo1:lumen-engine:1.6.6`，`lumen-bridge-meguviz-android` 在 Central 最新已发布 `1.6.2`、源码 `main` 随 `1.6.7` 对齐，独立发布版本，不在 `1.2.0` BOM 内）。各库只清理自己持有的槽位与注册项，关闭顺序互不依赖。

## 第 3 阶段：执行最小迁移与快路径对齐

### 1. 核心骨架（Central `1.2.0` 与 `1.2.3` 通用）

```java
// 1. 在 ComponentActivity / AppCompatActivity 的 onCreate 中打开并自动绑定窗口会话
// 宿主实现 OnConfigurationChangedProvider 时，会自动把配置变化转发到 session.refreshConfiguration()
WindowSession session = LifecycleAdapters.openWindow(
        this, WindowSession.Permission.OWN_WINDOW);
// 若为非 AndroidX 裸 Activity（1.2.3），直接改用：
// WindowSession session = LifecycleAdapters.openActivityWindow(this, WindowSession.Permission.OWN_WINDOW);

// 2. 为目标 View 建立作用域、绑定租约与有界邮箱
ViewScope rowScope = session.scope(targetView);
final BindingLease lease = rowScope.binding(ResourceState.ALL); // 不依赖资源域时（1.2.3）可写 rowScope.binding()
BoundedMailbox mailbox = rowScope.openMailbox(16, 32, 8);       // 自动接入父窗口门控，且公开 onClose() 可直接注册
BoundedMailbox.Slot slot = mailbox.newSlot(); // newSlot 必须在主线程调用

// 3. 后台线程安全提交最新状态；rebind() 会立即作废旧 WorkToken
BoundedMailbox.Submission sub = mailbox.offerState(slot, lease.token(), () ->
        rowScope.commit(lease, () -> renderOnMainThread(rowScope.view())));
if (!sub.accepted()) {
    // 邮箱拒收（容量满或已关闭）时不会触发 release，如有自持资源须在此立即释放
}
```

### 2. Fragment View、原生 `Activity` 与非 AndroidX Dialog 对齐

```java
// Fragment：必须绑定到 viewLifecycleOwner，并于 onDestroyView 置空引用
ViewScope fragmentScope = hostSession.scope(view);
LifecycleAdapters.bindFragmentView(this, fragmentScope);

// Dialog：使用独立会话（1.2.3 的 3 参 open 默认使用 context.getPackageName() 命名空间）与 ManualWindowOwner
WindowSession dialogSession = WindowSession.open(
        dialog.getWindow(), dialog.getContext(),
        getPackageName() + ":dialog", WindowSession.Permission.OWN_WINDOW);
ManualWindowOwner manualOwner = new ManualWindowOwner(dialogSession);
manualOwner.onStart();
dialog.setOnDismissListener(d -> manualOwner.onDismiss());
```

### 3. 常见误区与推荐写法

| 场景 | 不推荐写法 | 推荐写法 | 可用版本 |
| --- | --- | --- | --- |
| 宿主绑定表（防内存泄漏） | `WeakHashMap<View, Binding>` 且 `Binding` 强引 `View` | `ViewScope.own(...)` / `ownBinding(...)` / `WindowSession.own(...)` | Central `1.2.0`+ |
| 原生裸 `Activity` 生命周期绑定 | 在 `onStart`/`onStop`/`onDestroy` 手工转发，或误以为必须继承 `ComponentActivity` | `LifecycleAdapters.openActivityWindow(this, Permission.OWN_WINDOW)` / `bindActivityWindow(this, session)`（API 29+ 局部注册，覆盖 `onStart`/`onResume` 附着竞态，兼容 SDK 37 非空 `Bundle`） | `1.2.3` |
| 主线程分发器 | 每处 `new MainThreadDispatcher()` | `MainThreadDispatcher.shared()` + `dispatch(Runnable)`（独立构造亦惰性解析 Looper） | `1.2.3` |
| 高频免句柄投递 | 循环逐条 `offerState` / `offerCommand` | `tryOfferState` / `tryOfferCommand`（无 `release` 稳态零分配）或 `Offers.submitWithoutHandles()`（峰值后自动回缩）；`1.2.0` 复用 `Offers.submit()` / Kotlin `offers.submitBatch { ... }` | `Offers`: `1.2.0`+；`tryOffer*` / `submitWithoutHandles`: `1.2.3` |
| 帧截止时间与公平调度 | `tick.deadlineNanos()` / `tick.workBudgetNanos(...)`（装箱 `Long`） | `tick.hasDeadline()` + `deadlineNanosOr(fb)` / `workBudgetNanosOr(now, reserve, fb)` / `expectedPresentationNanosOr(fb)`；`FrameScheduler` 截断后下一帧优先续跑首个延后通道，`BudgetFrameDriver`/`ChoreographerDriver` 主 `Looper` 复用单槽、非主 `Looper` 空闲即移除 | `1.2.3` |
| 查询 Insets、子容器与应用 RTL | 遍历 `snapshot.types()` 累加或手写 `WeakReference<View>` 维护基线 | `snapshot.combined(typeMask)` 与 `slot.applyMarginsToOwnedContainer(childView, mask)` / `applyPaddingToOwnedContainer`（自动回放末次快照，运行期 LTR/RTL 动态切换自动翻转重基并安全还原） | `1.2.0`+（回放、子容器重载与动态 RTL 重基为 `1.2.3`） |
| 同步子组件激活/关闭 | 自行串联 `onStart`/`onStop`/`onAttach` 标志位 | `lifecycle.observeActive(active -> ...)` + `lifecycle.onClose(...)` + `channel.isClosed()` / `onClose(...)`（`WindowSession`/`ViewScope` 先同步全部子状态与邮箱再派发外部 `observeActive`） | `1.2.3` |
| Kotlin dp 与版本判断 | `(16 as Number).toPx(ctx)`；直接读 `SDK_INT_FULL` | `16.toPx(ctx)` / `16f.toPx(res)`（含有限值与溢出校验）；`AndroidVersion.CINNAMON_BUN` / `API_37` / `isAtLeastApi37()` / `isAtLeastFull(37, 2)` | `1.2.3` |
| 主题变更与低内存缓存释放 | 直接 `context.getTheme().applyStyle(...)`；低内存时 `invalidateResources()` 导致既有令牌全部作废 | `resourceScope.applyStyle(styleId, force)`（自动失效主题）；低内存缩容用 `resourceState.trimCache(maxEntries)` / `clearCache()`（不推进代次、不作废令牌） | `applyStyle`: `1.2.0`+；`trimCache`/`clearCache`: `1.2.3` |
| API 37.2 内存预算 | 绑主线程 Looper 且把回调 `long` 当当前用量 | 优先用 2 参默认重载 `observeAuto` / `observeProcess` / `observePackage(context, cb)`（同域单点监听扇出，共享后台线程在最后一位订阅者关闭时安全退出，`close()` 任意线程与退出/死线程安全）；回调内读 `observer.snapshot()` | `observeProcess(3参)`: `1.2.0`+；`observePackage` 与 2 参默认重载: `1.2.3` |

### 4. 线程、权限与回退约束

1. **主线程约束**：`openWindow`、`openActivityWindow`、`WindowSession.open`、`scope`、`rebind`、`commit`、`close`、`newSlot`、`setPaused`、`onClose` 等均只能在 owner（主）线程调用；仅 `BoundedMailbox.offer*`、`tryOffer*`、`Offers`、`pendingStateCount`/`pendingCommandCount`/`isClosed`、`LifecycleScope.requestClose()`、`MemoryBudgetObserver.close()`、`RetiringRegistry.tryAcquire/Lease` 与 `ScopedResourceLoader.prepareApk` 允许跨线程调用。
2. **窗口权限边界**：同一 `Window` 同时只允许一个 `Permission.OWN_WINDOW` 会话；插件宿主或只读观察方必须使用 `OBSERVE` 或 `APPLY_LOCAL`。
3. **槽位接管与释放**：`InsetsSlot.claimExclusive` 独占监听器，交还外部接管前先调用 `handOffToExternalOwner()`；`WindowCallbackLease` 与 `Registration` 均遵循幂等 `close()`。
4. **低版本回退**：`ScopedResourceLoader.open` 在 API 27–29 返回 `Status.UNSUPPORTED` 且 `loader == null`；`MemoryBudgetObserver.observe*` 在低于 API 37.2 时返回 `null`（其 `snapshot()` 必须在注册时绑定的同一 `Looper` 线程调用，`close()` 支持任意线程并安全处理退出中或已死线程）。

> **按需深入阅读**：完整模块坐标、公开 API 签名与家族桥接说明见 [API 与模块速查](references/api-and-modules.md)；存量写法迁移对照、常见误区、异常排障与回退方案见 [迁移对照与排障](references/migration-patterns.md)。

## 第 4 阶段：验证与交付清单

1. **消费方工程验证**
   - 依赖对齐校验：`./gradlew :app:dependencies --configuration debugRuntimeClasspath`，确认全部 `meguviz-android-*` 制品版本一致且无 `kotlin-stdlib` 冲突（仅引 `runtime` / `resources-loader` 时 `1.2.3` 保持零 `kotlin-stdlib`）。
   - 编译、Lint 与混淆构建：`./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease`（四模块 AAR 均内置 `consumer-rules.pro` 保护 R8 混淆）。
   - 生命周期与并发行为核对：覆盖屏幕旋转重建、列表项 `rebind()` 后迟到结果丢弃、Fragment `onDestroyView` 释放、Dialog 关闭、窗口销毁后后台线程 `offer*`/`tryOffer*` 返回 `REJECTED_CLOSED`。
2. **MeguvizAndroid 仓库源码自检（维护本库时执行）**
   - 完整宿主门禁（要求 `JAVA_HOME` 指向 JDK 25 或 JDK 27；与 GitHub Actions `.github/workflows/verify.yml` 的 `host-linux` + `host-windows` 自动 CI 对齐）：
     - Linux / macOS：`./gradlew dumpApi --console=plain --no-daemon && python3 scripts/verification.py consumer-pin && ./gradlew verifyHost --console=plain --no-daemon`
     - Windows PowerShell：`pwsh -File scripts/run-gradle.ps1 dumpApi; python scripts/verification.py consumer-pin; pwsh -File scripts/run-gradle.ps1 verifyHost`
   - 仅源码未动本地候选校验值时，直接运行 `./gradlew verifyHost --console=plain --no-daemon`（覆盖 `verification/required-host-tests.json` 与 `scripts/test_verification.py` 全部 404 项门禁测试、Lint、`dumpApi`、独立 `samples` R8 构建）。
   - 单模块调试运行（Robolectric SDK 37 需 JDK 21+）：`./gradlew :android-runtime:testDebugUnitTest :android-window:testDebugUnitTest :android-lifecycle:testDebugUnitTest :android-resources-loader:testDebugUnitTest --no-daemon`。
3. **回退检查与交付摘要**
   - 核对所有自注册 `Registration`、`WindowSession` 与 `ScopedResourceLoader` 在异常或退出路径均可到达 `close()`，且不存在 `WeakHashMap<View, Binding>` 反向强引用环。
   - 交付摘要须明确：接入模块与目标版本（Central `1.2.0` 或源码 `1.2.3`）、改动文件与权限级别、实测通过的验证命令及范围，以及按页面独立回退步骤。
