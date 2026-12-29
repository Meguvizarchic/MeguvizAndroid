# MeguvizAndroid API 与模块速查

本文件列出 `MeguvizAndroid` 已发布 Maven Central `1.2.0` 与当前源码 `main`（下一发布版预备）的制品坐标、工具链门槛、核心公开 API 签名，以及与 Meguviz 家族其他库的协作边界。

> **双轨发布标记约定**：下文未加后缀的符号均已包含在 **Maven Central `1.2.0`**；标注 **`[main]`** 的符号为当前源码 `main` 新增（尚未包含在已发布的 Central `1.2.0` 中，将随下一不可变版本发布）。

## 1. 制品坐标与环境要求

所有模块均已发布至 Maven Central（`groupId`：`io.github.jichuo1.meguviz`，已发布版本 `1.2.0`），受 `io.github.jichuo1.meguviz:meguviz-bom:1.2.0` 管理；全系列零 JitPack。

| Artifact ID | minSdk | compileSdk | Java 字节码 | 传递依赖（当前 `main` 候选 POM） | 核心职责 |
| --- | --- | --- | --- | --- | --- |
| `meguviz-android-runtime` | `27` | `37` | `17` | 无 AndroidX 依赖（AGP 9 候选 POM 含 `kotlin-stdlib:2.5.0`） | 作用域、生命周期代次、有界邮箱、帧调度、无锁退役注册表、资源状态、`MemoryBudgetObserver` |
| `meguviz-android-window` | `27` | `37` | `17` | `meguviz-android-runtime`、`androidx.core:core:1.19.1`、`kotlin-stdlib:2.5.0`（Central `1.2.0` 为 `2.4.21`） | `WindowSession`、`ViewScope`、`InsetsSlot`、`WindowCallbackLease`、`ObserverRegistration`、Kotlin 扩展 |
| `meguviz-android-lifecycle` | `27` | `37` | `17` | `meguviz-android-window`、`androidx.lifecycle:lifecycle-runtime:2.8.7`（lockfile 解析 `2.10.0`）、`androidx.appcompat:appcompat:1.8.0`、`kotlin-stdlib:2.5.0` | `LifecycleAdapters`、`ManualWindowOwner` |
| `meguviz-android-resources-loader` | `27` | `37` | `17` | `meguviz-android-runtime`、`kotlin-stdlib:2.5.0` | `ScopedResourceLoader`（API 30+ 动态加载 APK 资源） |

> **工具链与元数据提示**：
> - **当前源码 `main` 工具链**：Gradle `9.9.4`、AGP `9.5.3`、Kotlin `2.5.0`、`androidx.fragment:1.9.1`（`libs.versions.toml` 与 `samples`）、Java 字节码目标维持 `17`（CI 运行于 Temurin JDK 25）。
> - **Kotlin 元数据双轨**：仅 `android-window` 包含 Kotlin 源码。已发布 Central `1.2.0` 携带 Kotlin `2.4.0` 元数据（Kotlin 消费方需 `2.3+`）；当前 `main` 编译产物携带 Kotlin `2.5.0` 元数据（源码消费方需 Kotlin `2.4+`，推荐 `2.5.0`）。纯 Java 消费方不受 Kotlin 编译器版本门槛限制。
> - **API 37.2 隔离**：`android-runtime` 内部以 `compileSdkMinor = 2` 编译 `MemoryBudgetApi37` 并以运行时完整版本检查保护，其 AAR `minCompileSdk` 仍声明为 `37`，消费方无需升级到 `37.2`。
> - 仓库内部 `testkit`（`ControlledExecutor`、`TestClock`）为测试专用模块，不随 Maven 制品发布。

## 2. 核心公开 API 签名速查

### 2.1 `android-lifecycle`（`io.github.jichuo1.meguviz.android.lifecycle`）

- `LifecycleAdapters`（公开参数与返回值在 `[main]` 均已标注 `@NonNull`）
  - `static <A extends Activity & LifecycleOwner> WindowSession openWindow(A activity, WindowSession.Permission permission)`
  - `static <A extends Activity & LifecycleOwner> WindowSession openWindow(A activity, String namespace, WindowSession.Permission permission)`
  - `static Registration bindWindow(LifecycleOwner owner, WindowSession session)`（`ON_DESTROY` 始终同步关闭，即使后台刚调过 `requestClose()`）
  - `static Registration bindViewOwner(LifecycleOwner viewOwner, ViewScope scope)`
  - `static Registration bindFragmentView(Fragment fragment, ViewScope scope)`（必须在 `onCreateView..onDestroyView` 间调用，绑定 `fragment.getViewLifecycleOwner()`）
- `ManualWindowOwner implements AutoCloseable`
  - `ManualWindowOwner(WindowSession session)`
  - `onStart()` / `onStop()` / `onVisibilityChanged(boolean visible)` / `onDismiss()` / `close()`

### 2.2 `android-window`（`io.github.jichuo1.meguviz.android.window` 与 `.extensions`）

- `WindowSession implements AutoCloseable`（公开参数与返回值在 `[main]` 均已标注 `@NonNull`）
  - `enum Permission { OBSERVE, APPLY_LOCAL, OWN_WINDOW }`
  - `static WindowSession open(Window window, Context context, String namespace, Permission permission)`（内部复用 `MainThreadDispatcher.shared()`，懒建 `BudgetFrameDriver(owner, true)` 驱动的 `FrameScheduler`）
  - `static WindowSession open(OwnerDispatcher owner, FrameScheduler scheduler, Window window, Context context, String namespace, Permission permission, ErrorSink errors)`
  - `ViewScope scope(View view)` / `ViewScope scope(View view, String resourceNamespace)`
  - `ResourceScope resources()` / `ResourceScope resourcesFor(View view)`
  - `void setStarted(boolean)` / `void setVisible(boolean)` / `void refreshConfiguration()`
  - `Registration own(Registration registration)` / `WindowFrameChannel openFrameChannel(Object identity, FrameScheduler.FrameWork callback, int quota)`
  - `LifecycleScope.CloseRequest requestClose()` / `void close()`
- `WindowSession.WindowFrameChannel implements AutoCloseable`
  - `void requestFrame()` / `void cancelPending()` / `void close()`
  - `boolean isClosed()` **`[main]`** / `void onClose(Runnable listener)` **`[main]`**（上游调度器或会话关闭时同步触发）
- `ViewScope implements AutoCloseable`
  - `BindingLease binding(int resourceDependencies)`（传 `0`、`ResourceState.RESOURCES`、`ResourceState.THEME` 或 `ResourceState.ALL`）
  - `<T extends AutoCloseable> T ownBinding(T registration)` / `Registration own(Registration registration)`
  - `BoundedMailbox openMailbox(int stateCapacity, int commandCapacity, int quota)`
  - `void rebind()` / `LifecycleScope.CommitResult commit(BindingLease binding, Runnable callback)`
  - `void setOwnerStarted(boolean)` / `void setVisible(boolean)` / `void close()`
- `InsetsSlot implements AutoCloseable`
  - `static InsetsSlot claimExclusive(ViewScope scope)`
  - `Registration enableAnimationUpdatesInOwnedSlot()`
  - `Registration observe(Consumer<InsetsSnapshot> callback)`
  - `LocalLayout applyPaddingToOwnedContainer(int typeMask)` / `LocalLayout applyMarginsToOwnedContainer(int typeMask)`（需 `APPLY_LOCAL` 或以上权限；`LocalLayout.rebaseBaseline()`、`close()` 自动恢复基线）
  - `LocalLayout applyPaddingToOwnedContainer(View target, int typeMask)` **`[main]`** / `LocalLayout applyMarginsToOwnedContainer(View target, int typeMask)` **`[main]`**（接收当前 View 的 insets 并直接作用于子/目标容器，按 `(target, property)` 互斥，`close()` 自动还原并置空 `target` 防泄漏）
  - `void handOffToExternalOwner()` / `void close()`
- `InsetsSnapshot`、`InsetsValue`、`InsetsBaseline`
  - `InsetsSnapshot.SUPPORTED_TYPES`、`List<TypeInsets> types()`、`InsetsValue combined(int typeMask)`（推荐热路径：`[main]` 直接解包打包的 `long[]`，零中间分配，全零返回 `InsetsValue.ZERO`）
  - `InsetsValue(int left, int top, int right, int bottom)`、`ZERO`、`plus(...)`（`Math.addExact` 溢出抛 `ArithmeticException`，零值短路复用）、`max(...)`
- `ObserverRegistration` 与 `WindowCallbackLease`
  - `static Registration onPreDraw(ViewScope scope, Runnable callback)`
  - `static WindowCallbackLease install(WindowSession session, UnaryOperator<Window.Callback> wrapper)`（需 `OWN_WINDOW` 权限；内部链使用 `WeakReference` 打破 Activity/Window 泄漏）
- Kotlin 扩展（`io.github.jichuo1.meguviz.android.extensions`）
  - `MailboxExtensionsKt`: `inline fun BoundedMailbox.Offers.submitBatch(crossinline block: BoundedMailbox.Offers.() -> Unit): Int`（异常时先 `clear()` 再抛出；`return@submitBatch` 提交已暂存项）
  - `PlatformExtensionsKt`:
    - `AndroidVersion`: `P` / `Q` / `R` / `S` / `S_V2` **`[main]`** / `T` / `U` / `V` **`[main]`** / `BAKLAVA`、`code`、`isAtLeast(Int)` / `isLessThan(Int)` / `isAtMost(Int)`、`isAtLeastFull(major: Int, minor: Int)` **`[main]`**（API `< 36` 安全隔离）
    - `Int.toPx(Context|Resources): Int` **`[main]`**、`Float.toPx(Context|Resources): Float` **`[main]`**（零装箱原生重载），以及泛型 `<N : Number> N.toPx(Context|Resources): N`
    - `PackageInfo.versionCodeCompat`、`Configuration.isUiInNightMode`、`Float.spToPx(Resources)`、`toast`、`enableComponent`/`disableComponent`（自动并入 `DONT_KILL_APP`）、`isActivityComponentEnabled`（API 33+ 隔离类防护）、`View.rootStatusBarInsetTopOrNull()`
  - `ViewExtensionsKt`: `TextView.textColor`（非状态色无变化短路）、`textToString()`、`ViewGroup.child`/`childOrNull`/`firstChildOrNull`、`View.parentOrNull`/`removeSelf`/`updatePadding`/`updateMargins`/`setMargins`（自动重置 AOSP RTL `isMarginRelative` 并在无变化时跳过 `layoutParams` 重设）

### 2.3 `android-runtime`（`io.github.jichuo1.meguviz.android.runtime.*`）

- 核心作用域与令牌（`...runtime.core`）
  - `LifecycleScope`: `ATTACH`、`BINDING`、`ALL`；`State { CREATED, SUSPENDED, ACTIVE, CLOSED }`；`CommitResult { COMPLETED, STALE, INACTIVE, FAILED }`；`lease(int, EpochDomain...)`、`rebind()`、`commit(WorkToken, Runnable)`、`own(Registration)`、`release(Registration)`、`observeActive(Consumer<Boolean>)` **`[main]`**、`onClose(Runnable)` **`[main]`**、`requestClose()`、`close()`
  - `BindingLease`: `WorkToken token()`、`isClosed()`、`onClose(Runnable)`、`close()`
  - `WorkToken`: `boolean isCurrent()`、`boolean canCommit()`
  - `OwnerDispatcher` & `MainThreadDispatcher`: `static MainThreadDispatcher shared()` **`[main]`**、`isOwnerThread()`、`post(Runnable)`、`remove(Runnable)`、`checkOwner()`
  - `EpochDomain`、`Registration`、`ErrorSink`
- 有界邮箱与帧调度（`...runtime.core` & `...runtime.platform`）
  - `BoundedMailbox`:
    - `enum Admission { ACCEPTED, REPLACED, REJECTED_CAPACITY, REJECTED_CLOSED, UNSUPPORTED }`
    - `enum Outcome { PENDING, RUNNING, COMPLETED, CANCELLED, SUPERSEDED, STALE, INACTIVE, FAILED, CLOSED }`
    - `enum Cancellation { CANCELLED, ALREADY_RUNNING, ALREADY_TERMINAL }`
    - `Slot newSlot()`（仅 owner 线程）
    - 返回 `Submission`（带 `WorkHandle`）：`offerState(Slot, WorkToken, Runnable[, Runnable])`、`offerCommand(WorkToken, Runnable[, Runnable])`、`offerBatch(WorkToken, List<Runnable>[, Runnable])`
    - 无句柄零分配快路径 **`[main]`**：`Admission tryOfferState(Slot, WorkToken, Runnable[, Runnable])`、`Admission tryOfferCommand(WorkToken, Runnable[, Runnable])`（无 `release` 重载复用内部节点，在 JVM 与 ART 上均达 `0 B/offer`）
    - 生产者独占批量缓冲：`Offers offers()`（`state(...)`、`command(...)`、`submit()`、`submitWithoutHandles()` **`[main]`**、`admission(int)`、`handle(int)`、`clear()`）
    - 控制与查询：`setPaused(boolean)`、`onClose(Runnable)`、`close()`（仅 owner 线程）；`pendingStateCount()`、`pendingCommandCount()`、`isClosed()`（**线程安全，任意线程可调用**）
  - `FrameScheduler`: `openChannel(Object identity, FrameWork callback, int quota)`（`<= 64` 通道走 `long pendingBits` O(pending) 轮转）、`channelCount()`、`hasScheduledFrame()`、`close()`
  - `FrameTick`:
    - `long sequence()`、`long frameTimeNanos()`、`String budgetSource()`
    - 零装箱原语快路径 **`[main]`**：`boolean hasDeadline()`、`long deadlineNanosOr(long fallback)`、`long expectedPresentationNanosOr(long fallback)`、`long workBudgetNanosOr(long nowNanos, long reserveNanos, long fallback)`
    - 装箱兼容接口：`Long deadlineNanos()`、`Long expectedPresentationNanos()`、`Long workBudgetNanos(long nowNanos, long reserveNanos)`
  - `BudgetFrameDriver`（`WindowSession.open` 默认使用，API 33+ 读取 `FrameTimeline.deadlineNanos`，更低版本内部回退；与 `ChoreographerDriver` 均复用 2 槽位 `Pending` 对象）
  - `AdapterRegistry<T>` 与 `RetiringRegistry<T>`（`maxLeases <= 16` 走缓存行填充单许可无锁 CAS + Dekker + `lazySet`，`>16` 走 16 分条无锁计数；`tryAcquire()` 返回 `Lease<T>`，`replace(...)`/`close()` 返回 `Retirement<T>`）
- 资源域与内存观察（`...runtime.resources` & `...runtime.platform`）
  - `ResourceScope`: `state()`、`owns(Resources)`、`refreshConfiguration()`、`invalidateTheme()`、`invalidateResources()`、`applyStyle(int, boolean)`（自动调用 `invalidateTheme()`）、`spToPixels(float)`（拒收 `NaN`/`±Infinity`）、`static ResourceSnapshot capture(Context)`
  - `ResourceState`: `RESOURCES`、`THEME`、`ALL`、`dependencies(int)`、`token(int)`、`isCurrent(Token)`、`resolve(...)`
  - `MemoryBudgetObserver`:
    - `static MemoryBudgetObserver observeProcess(Context, Looper, LongConsumer)`（低于 API 37.2 返回 `null`）
    - `static MemoryBudgetObserver observePackage(Context, Looper, LongConsumer)` **`[main]`**（监听 `<application><memory-budget>` 包级超限，低于 API 37.2 返回 `null`）
    - `Snapshot snapshot()`（含 `processBudgetBytes` / `processUsageBytes` / `packageBudgetBytes` / `packageUsageBytes`）、`close()`
    - **重要契约**：回调 `LongConsumer` 收到的是触发阈值 **`budgetBytes`**（非当前用量），须在注册的同一 `Looper` 线程调用 `snapshot()` 获取当前用量；推荐传入专用后台 `HandlerThread` Looper 避免回收期阻塞主线程。

### 2.4 `android-resources-loader`（`io.github.jichuo1.meguviz.android.resourcesloader`）

- `ScopedResourceLoader implements AutoCloseable`
  - `static OpenResult open(ResourceScope scope, Resources resources)`（主线程，`scope.owns(resources)` 必须为真；API 27–29 返回 `Status.UNSUPPORTED` 且 `loader == null`；附着失败且清理需重试时抛含 `recovery` 字段的 `OpenFailure`）
  - `void putApk(String slot, ParcelFileDescriptor descriptor) throws IOException`（主线程加载并安装）
  - `PreparedApk prepareApk(ParcelFileDescriptor descriptor) throws IOException`（可在后台线程解析 APK；未通过 `putPrepared` 安装前由调用方负责 `close()`，且已关闭 loader 后仍可安全关闭不钉住 `Resources`）
  - `void putPrepared(String slot, PreparedApk prepared)`（主线程安装）
  - `boolean remove(String slot)` / `void invalidateExternalChange()` / `int ownedProviderCount()` / `void close()`

## 3. 与家族兄弟库的配合与桥接边界

| 需求方向 | 负责项目 | 桥接坐标与接入边界（全系列 Maven Central，零 JitPack） |
| --- | --- | --- |
| 统一管理家族 `1.2.0` 制品版本号 | `MeguvizBom` | `io.github.jichuo1.meguviz:meguviz-bom:1.2.0` |
| 强类型 Kotlin View 树、布局参数与属性绑定 | `MeguvizUI` | 若需将 `UiSession` 接到已有 `WindowSession` / `ViewScope`，接入 `io.github.jichuo1.meguviz:meguviz-ui-android-bridge:1.2.0` |
| 不可变绘制配方、圆角/渐变/状态色、`FlightCache` | `MeguvizDrawable` | 若需用 `LifecycleScope`/`ResourceState`/`BoundedMailbox` 驱动绘制槽位，接入 `io.github.jichuo1.meguviz:meguviz-drawable-meguviz-android:1.2.0` |
| 玻璃 blur/折射材质、弹性手势与页面过渡 | `LumenCoacervationEngine` | 核心模块已发布 `io.github.jichuo1:lumen-engine:1.6.6`；桥接模块 `io.github.jichuo1:lumen-bridge-meguviz-android` 在 Central 最新已发布 `1.6.2`（源码 `main` 随 `1.6.6` 对齐），需显式声明版本，不在 `1.2.0` BOM 内 |
