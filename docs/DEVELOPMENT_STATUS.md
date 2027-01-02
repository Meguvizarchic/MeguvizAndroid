# 开发状态

当前仓库已实现生命周期作用域、资源/视图作用域、窗口 Insets 与监听器所有权、`BoundedMailbox` 有界任务调度（含无句柄零分配快路径）、无锁分条 `RetiringRegistry`、可选帧预算、API 37.2 进程/包级内存预算观察与动态 APK 资源加载。

## 发布与版本基线

- **Maven Central 已发布基线（`1.0.0` / `1.1.0` / `1.2.0`）**：
  - 四个模块均已发布至 Maven Central（含 `.asc` 签名），由家族 BOM `io.github.jichuo1.meguviz:meguviz-bom:1.2.0` 统一管理版本号，全系列零 JitPack。
  - 已发布 `1.2.0` 以 Kotlin `2.4.21` 编译，`android-window` 携带 Kotlin `2.4.0` 元数据并依赖 `kotlin-stdlib:2.4.21`（Kotlin 消费方需 `2.3+`）。
- **当前仓库 / `main` 版本（`1.2.3`）**：
  - **版本号提升**：模块发布版本已由 `1.2.0` 提升至 `1.2.3`（`build.gradle.kts`、`scripts/verification.py` 与 `samples/` 消费者校验同步更新）。
  - **工具链与依赖版本**：Gradle `9.9.4`、AGP `9.5.3`、Kotlin `2.5.0`、`androidx.core:1.19.1`、`androidx.appcompat:1.8.0`、`androidx.lifecycle:lifecycle-runtime:2.8.7`（lockfile 传递解析 `2.10.0`）、`androidx.fragment:1.9.1`（`libs.versions.toml` 与 `samples`），Java 字节码目标维持 Java 17 不变。
  - **Kotlin 元数据、零 `kotlin-stdlib` 依赖与 R8 规则**：`android-window` 携带 Kotlin `2.5.0` 元数据（`1.2.3` 的 Kotlin 消费方需 Kotlin `2.4+`，推荐 `2.5.0`）并显式声明 `api("org.jetbrains.kotlin:kotlin-stdlib:2.5.0")`；根 `gradle.properties` 已配置 `kotlin.stdlib.default.dependency=false`，使 `android-runtime`、`android-resources-loader` 与 `android-lifecycle` 三个纯 Java 模块自身保持 0 `kotlin-stdlib` 直接依赖（其中 `android-runtime` 与 `android-resources-loader` 传递依赖亦为零 `kotlin-stdlib`）。纯 Java 消费方无 Kotlin 编译器版本门槛。全部四个模块均内置 `consumer-rules.pro`，启用 R8 混淆和压缩时自动保护反射字段更新器与高版本 API 隔离类。
  - **`compileSdk` / `minSdk` 边界**：`android-runtime` 内部以 `compileSdkMinor = 2` 编译 API 37.2 `MemoryBudgetApi37` 并以运行时完整版本检查隔离，其 `aarMetadata.minCompileSdk` 仍保持 `37`、`minSdk 27`，消费方无需升级至 `37.2`。
- **家族同版本状态**：MeguvizAndroid / MeguvizDrawable / MeguvizUI 的源码发布版本已统一提升至 `1.2.3`，`LumenCoacervationEngine` 源码发布版本已提升至 `1.6.7`；在 `1.2.3` / `1.6.7` 上线 Maven Central 前，Central 上已发布的最新稳定基线仍为 Meguviz 家族 `1.2.0`（含 `meguviz-bom:1.2.0`）与 `lumen-engine:1.6.6`（`lumen-bridge-meguviz-android:1.6.2`），全系列零 JitPack。

## `1.2.3` 相对 Central `1.2.0` 的增量公开 API 与自适应后端

- **`android-runtime`**：
  - `LifecycleScope.onClose(Runnable)`、`LifecycleScope.observeActive(Consumer<Boolean>)`，以及关闭竞态安全状态同步 `trySetAttached(boolean)` / `trySetStarted(boolean)` / `trySetVisible(boolean)`
  - `BindingLease.setOwnerCloseListener(Runnable)` 与 `BoundedMailbox.setOwnerCloseListener(Runnable)`（供 `ViewScope` 内部挂接回收，将公开 `onClose(Runnable)` 留给外部调用方自由注册）
  - `MainThreadDispatcher.shared()`、`dispatch(Runnable)`（主线程内联、跨线程投递）以及独立实例构造器的惰性 Looper/Handler 解析
  - `FrameTick.hasDeadline()`、`deadlineNanosOr(long)`、`expectedPresentationNanosOr(long)`、`workBudgetNanosOr(long, long, long)`（内部 `hasPresentation` 标记同时要求 `hasDeadline && expectedPresentationNanos > 0`，否则 `expectedPresentationNanos()` / `expectedPresentationNanosOr(long)` 返回 `null` / `fallback`）
  - **自适应帧调度与共享 VSync Hub**：`BudgetFrameDriver`（API 33+）与 `ChoreographerDriver` 均按 `Looper` 建立引用计数共享扇出 Hub（`VsyncHub` / `FrameHub`），对主 `Looper` 保留可复用的单一专用槽（空闲时清空全部客户端引用），非主 `Looper` 空闲后立即从表移除回收，并在多客户端间按轮转顺序派发；`FrameScheduler` 在 API 33+ 按 `1 ms` 尾留切片（每帧至少推进 1 个通道），配额或截止时间截断后锁存耗尽态并在下一帧从首个延后通道优先续跑，支持 `<=64` 单字 `long` 位图与 `>64` 按需扩展多字 `long[] extraPendingBits` 位图，以及 `batchEntries` 连续 8 帧低水位迟滞缩容
  - **`BoundedMailbox` 增强**：`tryOfferState(...)`（3/4 参）、`tryOfferCommand(...)`（2/3 参）、`Offers.submitWithoutHandles()`、锁前 `closed`/父域无锁快拒、7 参 `parentScope` 门控构造器、`drain()` API 33+ `1 ms` 尾留切片（`[1, 4]` 自适应时钟采样步长）与每帧首条待决命令饥饿防护、owner 线程已排期时直接内联标脏，以及 `Offers` 与 `drainBatch` 超过 `256` 后的高水位缩容（回缩至 `64`）
  - `ResourceState.trimCache(int maxEntries)`、`clearCache()`（按 LRU 裁剪或清空派生值缓存，不推进 `RESOURCES`/`THEME` 代次，也不作废既有令牌）
  - `MemoryBudgetObserver`：新增共享后台守护 `HandlerThread` 默认重载 `observeProcess(Context, LongConsumer)`、`observePackage(Context, LongConsumer)`、`observeAuto(Context, LongConsumer)`（自动探测可用进程/包级预算），以及显式 Looper 的 `observePackage(Context, Looper, LongConsumer)`；同域同 `Looper` 订阅者按进程/包域单点注册平台监听并扇出，共享后台线程按订阅者引用计数在最后一位关闭时安全退出；回调收平台阈值 `budgetBytes`（用量在归属 Looper 上读 `snapshot()`），`close()` 支持任意线程且在退出中或已死线程场景安全注销
  - `RetiringRegistry` 采用黄金比例线程哈希与互质探查步长；`consumer-rules.pro` 保护 `Atomic*FieldUpdater` 字段名、API 33 `BudgetFrameDriver`/`ChoreographerDriver` 隔离类与 API 37.2 `MemoryBudgetObserver`/`MemoryBudgetApi37` 防垂直合并（含 `-dontwarn android.app.MemoryBudgetManager*`）
- **`android-window`**：
  - `WindowSession.open(Window, Context, Permission)`（3 参默认取 `context.getPackageName()` 命名空间）、`trySetStarted(boolean)`、`trySetVisible(boolean)`、`WindowFrameChannel.isClosed()`、`onClose(Runnable)`；构造期优先注册内部 `observeActive`，确保先同步全部子 `ViewScope` 与 `WindowFrameChannel` 再向外部派发激活态变化，且在 window attach 时同步刷新子 `ViewScope` 配置
  - `ViewScope.binding()`（无参等价 `binding(0)`）、`trySetOwnerStarted(boolean)`；先同步邮箱状态再派发外部 `observeActive`；`openMailbox(...)` 自动传入 `session.lifecycle()` 作为父域门控，并通过 `setOwnerCloseListener` 让公开 `onClose()` 留给外部调用方使用
  - `InsetsSlot`：缓存并向迟到注册的 `observe`/`apply*` 立即回放末次 `InsetsSnapshot`；新增子容器重载 `applyPaddingToOwnedContainer(View, int)`、`applyMarginsToOwnedContainer(View, int)`；运行期动态切换 LTR/RTL 时翻转物理基线并重基，关闭时按当前方向准确还原；`InsetsSnapshot.SUPPORTED_TYPES` 纳入 `WindowInsetsCompat.Type.systemOverlays()`（9 类打包 `long[]`）
  - `ObserverRegistration.onPreDraw` 关闭时兼顾浮动 `ViewTreeObserver` 合并后的实时清理
  - `Int.toPx(Context|Resources)`、`Float.toPx(Context|Resources)`（零装箱并校验有限值、正密度与溢出，`spToPx` 同理）；`AndroidVersion.S_V2`、`V`、`CINNAMON_BUN`、`API_37`、`isAtLeastApi37()`（`@JvmStatic`）、`isAtLeastFull(int, int)`（`@JvmStatic`）
  - `android-window` 与 `android-lifecycle` 公开参数与返回值均已补充 `@NonNull`；`consumer-rules.pro` 保护 `PackageManagerApi33` 隔离类
- **`android-lifecycle`**：
  - `LifecycleAdapters.openWindow` / `bindWindow` 自动探测宿主 `OnConfigurationChangedProvider` 并转发配置变化至 `session.refreshConfiguration()`；`BOUND_SCOPES` 改用弱引用值避免反向强引用；新增裸 `Activity` 适配器 `LifecycleAdapters.openActivityWindow(Activity, [String,] Permission)` 与 `bindActivityWindow(Activity, WindowSession)`（API 29+ 走局部 `Activity.registerActivityLifecycleCallbacks`，API 27–28 回退 `Application` 按实例过滤，覆盖 `onStart()`/`onResume()` 附着竞态并兼容 SDK 37 非空 `Bundle` 签名）；`consumer-rules.pro` 保护 `ActivityCallbacksApi29` 隔离类
- **`android-resources-loader`**：
  - `prepareApk` 在关闭或故障状态下前置失败返回；`consumer-rules.pro` 保护 `Backend` / `ProviderFactory` / `Api30` / `Api30Providers` 免于 R8 垂直合并

## CI 与宿主验证基线

- **自动 CI（`.github/workflows/verify.yml`）**：对 `main` 的 `push`、`pull_request` 与手动触发自动并行运行 `host-linux`（`ubuntu-latest`）与 `host-windows`（`windows-latest`），统一使用 Temurin JDK `25`、`platforms;android-37.0`、`platforms;android-37.2` 与 `build-tools;37.0.0`，覆盖：
  1. `scripts/test_verification.py` 门禁负例单测；
  2. `dumpApi`、`scripts/verification.py consumer-pin` 与完整 `verifyHost`（四模块单测、Lint、本地候选发布、独立 `samples` R8 混淆构建与消费校验、`api/*.txt` 与已发布 `1.1.0`/`1.2.0` 公开 API 超集校验）；
  3. `benchmarks/host-core/*.java` 纯 JDK 编译校验（确认 `android-runtime/.../core/*.java` 无 AndroidX 泄漏）。
- **宿主门禁测试清单规模**（见 `verification/required-host-tests.json` 与 `scripts/test_verification.py`）：共 **404 项**（`android-runtime` 148、`android-window` 144、`android-lifecycle` 44、`android-resources-loader` 11、`gate-negatives` 57），四模块 `lintDebug` 要求 0 Error。
- **本地复现命令（要求 `JAVA_HOME` 指向 JDK 25 或 JDK 27）**：

```bash
# Linux / macOS
./gradlew dumpApi --console=plain --no-daemon
python3 scripts/verification.py consumer-pin
./gradlew verifyHost --console=plain --no-daemon
```

```powershell
# Windows PowerShell
pwsh -File scripts/run-gradle.ps1 dumpApi
python scripts/verification.py consumer-pin
pwsh -File scripts/run-gradle.ps1 verifyHost
```

## 适用范围与验证说明

- 宿主单测、隔离消费者（R8 / 依赖图）与纯 JVM 微基准数据均反映受测宿主环境结果，不替代目标真机上的实际兼容与物理性能验收。
- 新接入或修改源码后，应以当前工程与目标设备重新执行的 `verifyHost` / `verifyDevice` 与业务集成测试结果为准；本地 Central 制品元数据核验见 [CENTRAL_PREPARATION.md](release/CENTRAL_PREPARATION.md)，快路径与最新宿主基准见 [RUNTIME_FAST_PATHS.md](performance/RUNTIME_FAST_PATHS.md)。
