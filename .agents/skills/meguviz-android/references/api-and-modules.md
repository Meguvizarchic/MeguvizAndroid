# MeguvizAndroid API 与模块速查

本文件列出 `MeguvizAndroid` 当前版本 **`1.2.3`**（`main`）与历史 Maven Central `1.2.0` 的制品坐标、工具链门槛、核心公开 API 签名，以及与 Meguviz 家族其他库的协作边界。

> **版本说明**：下文未加后缀的符号均已包含在 **Maven Central `1.2.0`**；括号内注明 `1.2.3` 的符号为当前仓库新增，尚未包含在已发布的 Central `1.2.0` 中。

## 1. 制品坐标与环境要求

所有模块使用统一 `groupId`：`io.github.jichuo1.meguviz`；当前仓库版本为 **`1.2.3`**（Maven Central 已发布稳定基线为 `1.2.0`，受 `io.github.jichuo1.meguviz:meguviz-bom:1.2.0` 管理；全系列零 JitPack）。

| Artifact ID | minSdk | compileSdk | Java 字节码 | 传递依赖（`1.2.3` 候选 POM） | 核心职责 |
| --- | --- | --- | --- | --- | --- |
| `meguviz-android-runtime` | `27` | `37` | `17` | 零 AndroidX、零 `kotlin-stdlib`（内含 `consumer-rules.pro`） | 作用域、生命周期代次、有界邮箱、共享 VSync 帧调度、无锁退役注册表、资源状态、`MemoryBudgetObserver` |
| `meguviz-android-window` | `27` | `37` | `17` | `meguviz-android-runtime`、`androidx.core:core:1.19.1`、`kotlin-stdlib:2.5.0`（Central `1.2.0` 为 `2.4.21`；内含 `consumer-rules.pro`） | `WindowSession`、`ViewScope`、`InsetsSlot`、`WindowCallbackLease`、`ObserverRegistration`、Kotlin 扩展 |
| `meguviz-android-lifecycle` | `27` | `37` | `17` | `meguviz-android-window`、`androidx.lifecycle:lifecycle-runtime:2.8.7`（lockfile 解析 `2.10.0`）、`androidx.appcompat:appcompat:1.8.0`（自身 0 `kotlin-stdlib` 直接依赖，内含 `consumer-rules.pro`） | `LifecycleAdapters`（含裸 `Activity` 适配器）、`ManualWindowOwner` |
| `meguviz-android-resources-loader` | `27` | `37` | `17` | `meguviz-android-runtime`（零 AndroidX、零 `kotlin-stdlib`，内含 `consumer-rules.pro`） | `ScopedResourceLoader`（API 30+ 动态加载 APK 资源） |

> **工具链、依赖与 R8 提示**：
> - **`1.2.3` 工具链**：Gradle `9.9.4`、AGP `9.5.3`、Kotlin `2.5.0`、`androidx.fragment:1.9.1`（`libs.versions.toml` 与 `samples`）、Java 字节码目标维持 `17`（CI 运行于 Temurin JDK 25）。
> - **零 `kotlin-stdlib` 策略与元数据差异**：根 `gradle.properties` 设置 `kotlin.stdlib.default.dependency=false`，三个纯 Java 模块（`android-runtime`、`android-resources-loader`、`android-lifecycle`）自身 POM 不再注入 `kotlin-stdlib`（`runtime` 与 `resources-loader` 传递闭包亦零 `kotlin-stdlib`）；仅含 Kotlin 扩展的 `android-window` 显式声明 `kotlin-stdlib:2.5.0` 并携带 Kotlin `2.5.0` 元数据（消费方需 Kotlin `2.4+`，推荐 `2.5.0`；已发布 Central `1.2.0` 为 `2.4.0` 元数据，消费方需 `2.3+`）。纯 Java 消费方不受 Kotlin 编译器版本限制。
> - **内置 R8 规则**：四模块均在 AAR 内置 `consumer-rules.pro`：`android-runtime` 保护 `RetiringRegistry` 的 `Atomic*FieldUpdater` 字段名、API 33 `BudgetFrameDriver`/`ChoreographerDriver` 隔离类，以及 API 37.2 `MemoryBudgetObserver`/`MemoryBudgetApi37` 防垂直合并（含 `-dontwarn android.app.MemoryBudgetManager*`）；`android-window` 保护 `PackageManagerApi33`；`android-lifecycle` 保护 `ActivityCallbacksApi29`；`android-resources-loader` 保护 `Backend`/`ProviderFactory`/`Api30`/`Api30Providers`。
> - **API 37.2 隔离**：`android-runtime` 内部以 `compileSdkMinor = 2` 编译 `MemoryBudgetApi37` 并以运行时完整版本检查保护，其 AAR `minCompileSdk` 仍声明为 `37`，消费方无需升级到 `37.2`。
> - 仓库内部 `testkit`（`ControlledExecutor`、`TestClock`）为测试专用模块，不随 Maven 制品发布。

## 2. 核心公开 API 签名速查

### 2.1 `android-lifecycle`（`io.github.jichuo1.meguviz.android.lifecycle`）

- `LifecycleAdapters`（公开参数与返回值在 `1.2.3` 均已标注 `@NonNull`）
  - `static <A extends Activity & LifecycleOwner> WindowSession openWindow(A activity, WindowSession.Permission permission)`
  - `static <A extends Activity & LifecycleOwner> WindowSession openWindow(A activity, String namespace, WindowSession.Permission permission)`
  - `static WindowSession openActivityWindow(Activity activity, WindowSession.Permission permission)`（`1.2.3`，原生裸 `Activity`，默认取 `activity.getPackageName()` 命名空间）
  - `static WindowSession openActivityWindow(Activity activity, String namespace, WindowSession.Permission permission)`（`1.2.3`）
  - `static Registration bindWindow(LifecycleOwner owner, WindowSession session)`（`ON_DESTROY` 始终同步关闭，即使后台刚调过 `requestClose()`；内部改用 `trySetStarted` 避免关闭竞态抛错；宿主实现 `OnConfigurationChangedProvider` 时自动转发配置变化至 `session.refreshConfiguration()`）
  - `static Registration bindActivityWindow(Activity activity, WindowSession session)`（`1.2.3`；API 29+ 经 `ActivityCallbacksApi29` 走 `Activity.registerActivityLifecycleCallbacks` 局部注册，API 27–28 回退 `Application` 按实例 `==` 过滤；覆盖 `onStart()`/`onResume()` 附着竞态，兼容 SDK 37 `onActivitySaveInstanceState(Activity, @NonNull Bundle)` 签名；同一会话至多单条活跃绑定）
  - `static Registration bindViewOwner(LifecycleOwner viewOwner, ViewScope scope)`
  - `static Registration bindFragmentView(Fragment fragment, ViewScope scope)`（必须在 `onCreateView..onDestroyView` 间调用，绑定 `fragment.getViewLifecycleOwner()`）
- `ManualWindowOwner implements AutoCloseable`
  - `ManualWindowOwner(WindowSession session)`
  - `onStart()` / `onStop()` / `onVisibilityChanged(boolean visible)` / `onDismiss()` / `close()`

### 2.2 `android-window`（`io.github.jichuo1.meguviz.android.window` 与 `.extensions`）

- `WindowSession implements AutoCloseable`（公开参数与返回值在 `1.2.3` 均已标注 `@NonNull`）
  - `enum Permission { OBSERVE, APPLY_LOCAL, OWN_WINDOW }`
  - `static WindowSession open(Window window, Context context, Permission permission)`（`1.2.3`，3 参简写，默认采用 `context.getPackageName()` 作为命名空间）
  - `static WindowSession open(Window window, Context context, String namespace, Permission permission)`（内部复用 `MainThreadDispatcher.shared()`，懒建 `BudgetFrameDriver(owner, true)` 驱动的 `FrameScheduler`）
  - `static WindowSession open(OwnerDispatcher owner, FrameScheduler scheduler, Window window, Context context, String namespace, Permission permission, ErrorSink errors)`
  - `ViewScope scope(View view)` / `ViewScope scope(View view, String resourceNamespace)`
  - `ResourceScope resources()` / `ResourceScope resourcesFor(View view)`
  - `void setStarted(boolean)` / `boolean trySetStarted(boolean)`（`1.2.3`） / `void setVisible(boolean)` / `boolean trySetVisible(boolean)`（`1.2.3`） / `void refreshConfiguration()`（window attach 时也会同步刷新子 `ViewScope` 配置；激活态切换时先同步全部子 `ViewScope` 与 `WindowFrameChannel` 再向外部派发 `observeActive`）
  - `Registration own(Registration registration)` / `WindowFrameChannel openFrameChannel(Object identity, FrameScheduler.FrameWork callback, int quota)`
  - `LifecycleScope.CloseRequest requestClose()` / `void close()`
- `WindowSession.WindowFrameChannel implements AutoCloseable`
  - `void requestFrame()` / `void cancelPending()` / `void close()`
  - `boolean isClosed()` / `void onClose(Runnable listener)`（`1.2.3`，上游调度器或会话关闭时同步触发）
- `ViewScope implements AutoCloseable`
  - `BindingLease binding()`（`1.2.3`，等价 `binding(0)`，无资源依赖）/ `BindingLease binding(int resourceDependencies)`（传 `0`、`ResourceState.RESOURCES`、`ResourceState.THEME` 或 `ResourceState.ALL`；内部改用 `setOwnerCloseListener`，公开 `BindingLease.onClose(Runnable)` 归还调用方）
  - `<T extends AutoCloseable> T ownBinding(T registration)` / `Registration own(Registration registration)`
  - `BoundedMailbox openMailbox(int stateCapacity, int commandCapacity, int quota)`（`1.2.3` 自动传入 `session.lifecycle()` 作为 `parentScope`，内部改用 `setOwnerCloseListener`，公开 `BoundedMailbox.onClose(Runnable)` 归还调用方）
  - `void rebind()` / `LifecycleScope.CommitResult commit(BindingLease binding, Runnable callback)`
  - `void setOwnerStarted(boolean)` / `boolean trySetOwnerStarted(boolean)`（`1.2.3`） / `void setVisible(boolean)` / `void close()`（激活态切换时先同步邮箱状态再派发外部 `observeActive`）
- `InsetsSlot implements AutoCloseable`
  - `static InsetsSlot claimExclusive(ViewScope scope)`
  - `Registration enableAnimationUpdatesInOwnedSlot()`
  - `Registration observe(Consumer<InsetsSnapshot> callback)`（`1.2.3` 缓存最近一次 `InsetsSnapshot`，若已收到过 insets 则向迟到订阅立即回放）
  - `LocalLayout applyPaddingToOwnedContainer(int typeMask)` / `LocalLayout applyMarginsToOwnedContainer(int typeMask)`（需 `APPLY_LOCAL` 或以上权限；`LocalLayout.rebaseBaseline()`、`close()` 自动恢复基线；支持末次快照回放与运行期动态 LTR/RTL 重基和还原）
  - `LocalLayout applyPaddingToOwnedContainer(View target, int typeMask)` / `LocalLayout applyMarginsToOwnedContainer(View target, int typeMask)`（`1.2.3`；接收当前 View 的 insets 并直接作用于子/目标容器，按 `(target, property)` 互斥，`close()` 自动还原并置空 `target` 防泄漏）
  - `void handOffToExternalOwner()` / `void close()`
- `InsetsSnapshot`、`InsetsValue`、`InsetsBaseline`
  - `InsetsSnapshot.SUPPORTED_TYPES`（`1.2.3` 纳入 `WindowInsetsCompat.Type.systemOverlays()`，共 9 类）、`List<TypeInsets> types()`、`InsetsValue combined(int typeMask)`（直接按位解包，零中间分配，全零返回 `InsetsValue.ZERO`）
  - `InsetsValue(int left, int top, int right, int bottom)`、`ZERO`、`plus(...)`（`Math.addExact` 溢出抛 `ArithmeticException`，零值短路复用）、`max(...)`
- `ObserverRegistration` 与 `WindowCallbackLease`
  - `static Registration onPreDraw(ViewScope scope, Runnable callback)`（关闭时额外从当前存活 VTO 移除，兼顾浮动 VTO 合并）
  - `static WindowCallbackLease install(WindowSession session, UnaryOperator<Window.Callback> wrapper)`（需 `OWN_WINDOW` 权限；内部链使用 `WeakReference` 打破 Activity/Window 泄漏）
- Kotlin 扩展（`io.github.jichuo1.meguviz.android.extensions`）
  - `MailboxExtensionsKt`: `inline fun BoundedMailbox.Offers.submitBatch(crossinline block: BoundedMailbox.Offers.() -> Unit): Int`（异常时先 `clear()` 再抛出；`return@submitBatch` 提交已暂存项）
  - `PlatformExtensionsKt`:
    - `AndroidVersion`: `P` / `Q` / `R` / `S` / `S_V2`（`1.2.3`） / `T` / `U` / `V`（`1.2.3`） / `BAKLAVA` / `CINNAMON_BUN`（`1.2.3`） / `API_37`（`1.2.3`）、`code`、`isAtLeast(Int)` / `isLessThan(Int)` / `isAtMost(Int)`、`@JvmStatic isAtLeastApi37()`（`1.2.3`）、`@JvmStatic isAtLeastFull(major: Int, minor: Int)`（`1.2.3`，API `< 36` 安全隔离）
    - `Int.toPx(Context|Resources): Int`（`1.2.3`）、`Float.toPx(Context|Resources): Float`（`1.2.3`，零装箱原生重载，校验有限值、正有限 `density` 与乘法溢出，并规范化 `-0.0f`），以及泛型 `<N : Number> N.toPx(Context|Resources): N`
    - `PackageInfo.versionCodeCompat`、`Configuration.isUiInNightMode`、`Float.spToPx(Resources)`（校验有限值与正有限 `density`）、`toast`、`enableComponent`/`disableComponent`（自动并入 `DONT_KILL_APP`）、`isActivityComponentEnabled`（API 33+ 隔离类防护）、`View.rootStatusBarInsetTopOrNull()`
  - `ViewExtensionsKt`: `TextView.textColor`（非状态色无变化短路）、`textToString()`、`ViewGroup.child`/`childOrNull`/`firstChildOrNull`、`View.parentOrNull`/`removeSelf`/`updatePadding`/`updateMargins`/`setMargins`（自动重置 AOSP RTL `isMarginRelative` 并在无变化时跳过 `layoutParams` 重设）

### 2.3 `android-runtime`（`io.github.jichuo1.meguviz.android.runtime.*`）

- 核心作用域与令牌（`...runtime.core`）
  - `LifecycleScope`: `ATTACH`、`BINDING`、`ALL`；`State { CREATED, SUSPENDED, ACTIVE, CLOSED }`；`CommitResult { COMPLETED, STALE, INACTIVE, FAILED }`；`lease(int, EpochDomain...)`、`rebind()`、`commit(WorkToken, Runnable)`、`own(Registration)`、`release(Registration)`、`trySetAttached(boolean)` / `trySetStarted(boolean)` / `trySetVisible(boolean)`（`1.2.3`）、`observeActive(Consumer<Boolean>)`（`1.2.3`）、`onClose(Runnable)`（`1.2.3`）、`requestClose()`、`close()`
  - `BindingLease`: `WorkToken token()`、`isClosed()`、`onClose(Runnable)`、`setOwnerCloseListener(Runnable)`（`1.2.3`，独立于公开 `onClose` 槽位）、`close()`
  - `WorkToken`: `boolean isCurrent()`、`boolean canCommit()`
  - `OwnerDispatcher` & `MainThreadDispatcher`: `new MainThreadDispatcher()`（惰性 DCL 解析 `Looper`/`Handler`）、`static MainThreadDispatcher shared()`（`1.2.3`）、`void dispatch(Runnable)`（`1.2.3`，主线程内联、跨线程投递）、`isOwnerThread()`、`post(Runnable)`、`remove(Runnable)`、`checkOwner()`
  - `EpochDomain`、`Registration`、`ErrorSink`
- 有界邮箱与帧调度（`...runtime.core` & `...runtime.platform`）
  - `BoundedMailbox`:
    - 构造器：6 参 `(scope, scheduler, sink, stateCap, cmdCap, quota)` 与 7 参（`1.2.3`）`(scope, parentScope, scheduler, sink, stateCap, cmdCap, quota)`（父域关闭受理后立即拒收、停唤醒并将提取项终结为 `STALE`）
    - `enum Admission { ACCEPTED, REPLACED, REJECTED_CAPACITY, REJECTED_CLOSED, UNSUPPORTED }`
    - `enum Outcome { PENDING, RUNNING, COMPLETED, CANCELLED, SUPERSEDED, STALE, INACTIVE, FAILED, CLOSED }`
    - `enum Cancellation { CANCELLED, ALREADY_RUNNING, ALREADY_TERMINAL }`
    - `Slot newSlot()`（仅 owner 线程）
    - 返回 `Submission`（带 `WorkHandle`）：`offerState(Slot, WorkToken, Runnable[, Runnable])`、`offerCommand(WorkToken, Runnable[, Runnable])`、`offerBatch(WorkToken, List<Runnable>[, Runnable])`（关闭/父域关闭时锁前无锁快拒）
    - 无句柄零分配快路径（`1.2.3`）：`Admission tryOfferState(Slot, WorkToken, Runnable[, Runnable])`、`Admission tryOfferCommand(WorkToken, Runnable[, Runnable])`（无 `release` 重载复用内部节点，在 JVM 与 ART 上均达 `0 B/offer`）
    - 生产者独占批量缓冲：`Offers offers()`（`state(...)`、`command(...)`、`submit()`、`submitWithoutHandles()`（`1.2.3`）、`admission(int)`、`handle(int)`、`clear()`；数组超过 `256` 在 `reset()` 时缩容回 `64`）
    - 帧切片与缩容：`drain()` 在 API 33+ 按 `1 ms` 尾留切片（`[1, 4]` 自适应时钟采样步长）且保证每帧至少一条待决命令不被状态饿死；owner 线程已排期时直接内联标脏；`drainBatch` 超过 `256` 且队列排空后回缩至 `64`
    - 控制与查询：`setPaused(boolean)`、`onClose(Runnable)`、`setOwnerCloseListener(Runnable)`（`1.2.3`）、`close()`（仅 owner 线程）；`pendingStateCount()`、`pendingCommandCount()`、`isClosed()`（**线程安全，任意线程可调用**）
  - `FrameScheduler`: `openChannel(Object identity, FrameWork callback, int quota)`（`<= 64` 通道走单字 `long pendingBits` O(pending) 轮转，`> 64` 扩展至多字 `long[] extraPendingBits`；API 33+ 按 `1 ms` 尾留切片且每帧至少推进 1 个通道，配额或截止时间截断后锁存耗尽态并在下一帧从首个延后通道优先续跑；`batchEntries` 连续 8 帧低水位迟滞缩容）、`channelCount()`、`hasScheduledFrame()`、`close()`
  - `FrameTick`:
    - `long sequence()`、`long frameTimeNanos()`、`String budgetSource()`
    - 零装箱原语快路径（`1.2.3`）：`boolean hasDeadline()`、`long deadlineNanosOr(long fallback)`、`long expectedPresentationNanosOr(long fallback)`（无可用 deadline 或 `expectedPresentationNanos <= 0` 时返回 `fallback`）、`long workBudgetNanosOr(long nowNanos, long reserveNanos, long fallback)`
    - 装箱兼容接口：`Long deadlineNanos()`、`Long expectedPresentationNanos()`、`Long workBudgetNanos(long nowNanos, long reserveNanos)`
  - `BudgetFrameDriver` & `ChoreographerDriver`：`WindowSession.open` 默认接入 `BudgetFrameDriver(owner, true)`（API 33+ 读 `FrameTimeline.deadlineNanos`，低版本内部回退）；两驱动均按 `Looper` 共享引用计数扇出 Hub（`VsyncHub` / `FrameHub`），对主 `Looper` 保留可复用的单一专用槽（空闲清空全部客户端引用），非主 `Looper` 空闲后立即从静态表移除回收，并在多客户端间按轮转顺序派发
  - `AdapterRegistry<T>` 与 `RetiringRegistry<T>`（`maxLeases <= 16` 走缓存行填充单许可无锁 CAS + Dekker + `lazySet`，`>16` 走 16 分条无锁计数，采用黄金比例 `threadHash()` + 互质 `probeStep()`；`tryAcquire()` 返回 `Lease<T>`，`replace(...)`/`close()` 返回 `Retirement<T>`）
- 资源域与内存观察（`...runtime.resources` & `...runtime.platform`）
  - `ResourceScope`: `state()`、`owns(Resources)`、`refreshConfiguration()`、`invalidateTheme()`、`invalidateResources()`、`applyStyle(int, boolean)`（自动调用 `invalidateTheme()`）、`spToPixels(float)`（拒收 `NaN`/`±Infinity`）、`static ResourceSnapshot capture(Context)`
  - `ResourceState`: `RESOURCES`、`THEME`、`ALL`、`dependencies(int)`、`token(int)`、`isCurrent(Token)`、`trimCache(int maxEntries)`（`1.2.3`）、`clearCache()`（`1.2.3`，裁剪或清空派生值缓存，不推进代次、不作废既有令牌）、`resolve(...)`
  - `MemoryBudgetObserver`:
    - 共享后台守护 `HandlerThread` 默认重载（`1.2.3`；低于 API 37.2 或服务不可用返回 `null`；按进程/包域与 `Looper` 单点注册平台监听并向同域同 Looper 订阅者扇出，最后一位订阅者关闭时安全退出共享后台线程）：
      - `static MemoryBudgetObserver observeProcess(Context, LongConsumer)`
      - `static MemoryBudgetObserver observePackage(Context, LongConsumer)`
      - `static MemoryBudgetObserver observeAuto(Context, LongConsumer)`（自动探测可用进程/包级预算 `!= -1L`，全无则返回 `null`）
    - 显式 `Looper` 重载：`static MemoryBudgetObserver observeProcess(Context, Looper, LongConsumer)`、`static MemoryBudgetObserver observePackage(Context, Looper, LongConsumer)`（`1.2.3`）
    - `Snapshot snapshot()`（含 `processBudgetBytes` / `processUsageBytes` / `packageBudgetBytes` / `packageUsageBytes`，须在归属 `Looper` 线程调用）、`close()`（`1.2.3` 支持任意线程幂等安全关闭，立即断开 `Relay` 并在目标线程退出中或已死时安全注销）
    - **回调说明**：回调 `LongConsumer` 收到的是触发阈值 **`budgetBytes`**（非当前用量），须在注册的同一 `Looper` 线程调用 `snapshot()` 获取当前用量。

### 2.4 `android-resources-loader`（`io.github.jichuo1.meguviz.android.resourcesloader`）

- `ScopedResourceLoader implements AutoCloseable`
  - `static OpenResult open(ResourceScope scope, Resources resources)`（主线程，`scope.owns(resources)` 必须为真；API 27–29 返回 `Status.UNSUPPORTED` 且 `loader == null`；附着失败且清理需重试时抛含 `recovery` 字段的 `OpenFailure`）
  - `void putApk(String slot, ParcelFileDescriptor descriptor) throws IOException`（主线程加载并安装）
  - `PreparedApk prepareApk(ParcelFileDescriptor descriptor) throws IOException`（可在后台线程解析 APK；`1.2.3` 在 loader 已关闭或故障时前置抛 `IllegalStateException`；未通过 `putPrepared` 安装前由调用方负责 `close()`，且已关闭 loader 后仍可安全关闭不钉住 `Resources`）
  - `void putPrepared(String slot, PreparedApk prepared)`（主线程安装）
  - `boolean remove(String slot)` / `void invalidateExternalChange()` / `int ownedProviderCount()` / `void close()`

## 3. 与同家族其他库的配合与桥接边界

| 需求方向 | 负责项目 | 桥接坐标与接入边界（全系列 Maven Central，零 JitPack） |
| --- | --- | --- |
| 统一管理家族 `1.2.0` 制品版本号 | `MeguvizBom` | `io.github.jichuo1.meguviz:meguviz-bom:1.2.0` |
| 强类型 Kotlin View 树、布局参数与属性绑定 | `MeguvizUI` | 若需将 `UiSession` 接到已有 `WindowSession` / `ViewScope`，接入 `io.github.jichuo1.meguviz:meguviz-ui-android-bridge:1.2.0` |
| 不可变绘制配方、圆角/渐变/状态色、`FlightCache` | `MeguvizDrawable` | 若需用 `LifecycleScope`/`ResourceState`/`BoundedMailbox` 驱动绘制槽位，接入 `io.github.jichuo1.meguviz:meguviz-drawable-meguviz-android:1.2.0` |
| 玻璃 blur/折射材质、弹性手势与页面过渡 | `LumenCoacervationEngine` | 核心模块已发布 `io.github.jichuo1:lumen-engine:1.6.6`（源码 `1.6.7`）；桥接模块 `io.github.jichuo1:lumen-bridge-meguviz-android` 在 Central 最新已发布 `1.6.2`（源码 `main` 为 `1.6.7`），需显式声明版本，不在 `1.2.0` BOM 内 |
