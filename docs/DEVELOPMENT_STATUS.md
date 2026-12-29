# 开发状态

当前仓库已实现生命周期作用域、资源/视图作用域、窗口 Insets 与监听器所有权、`BoundedMailbox` 有界任务调度（含无句柄零分配快路径）、无锁分条 `RetiringRegistry`、可选帧预算、API 37.2 进程/包级内存预算观察与动态 APK 资源加载。

## 发布与版本基线

- **Maven Central 已发布基线（`1.0.0` / `1.1.0` / `1.2.0`）**：
  - 四个模块均已发布至 Maven Central（含 `.asc` 签名），由家族 BOM `io.github.jichuo1.meguviz:meguviz-bom:1.2.0` 统一对齐版本号，全系列零 JitPack。
  - 已发布 `1.2.0` 以 Kotlin `2.4.21` 编译，`android-window` 携带 Kotlin `2.4.0` 元数据并依赖 `kotlin-stdlib:2.4.21`（Kotlin 消费方需 `2.3+`）。
- **当前仓库 / `main` 版本（`1.2.3`）**：
  - **版本号提升**：模块发布版本已由 `1.2.0` 提升至 `1.2.3`（`build.gradle.kts`、`scripts/verification.py` 与 `samples/` 消费者校验同步更新）。
  - **工具链与依赖对齐**：Gradle `9.9.4`、AGP `9.5.3`、Kotlin `2.5.0`、`androidx.core:1.19.1`、`androidx.appcompat:1.8.0`、`androidx.lifecycle:lifecycle-runtime:2.8.7`（lockfile 传递解析 `2.10.0`）、`androidx.fragment:1.9.1`（`libs.versions.toml` 与 `samples`），Java 字节码目标维持 Java 17 不变。
  - **Kotlin 元数据与传递依赖**：`android-window` 现携带 Kotlin `2.5.0` 元数据（`1.2.3` 的 Kotlin 消费方需 Kotlin `2.4+`，推荐 `2.5.0`）；因 AGP 9 内置 Kotlin，四模块候选 POM 均传递引入 `kotlin-stdlib:2.5.0`。纯 Java 消费方无 Kotlin 编译器版本门槛。
  - **`compileSdk` / `minSdk` 边界**：`android-runtime` 内部以 `compileSdkMinor = 2` 编译 API 37.2 `MemoryBudgetApi37` 并以运行时完整版本检查隔离，其 `aarMetadata.minCompileSdk` 仍保持 `37`、`minSdk 27`，消费方无需升级至 `37.2`。
- **家族同版本状态**：MeguvizAndroid / MeguvizDrawable / MeguvizUI 的源码发布版本已统一提升至 `1.2.3`，`LumenCoacervationEngine` 源码发布版本已提升至 `1.6.7`；在 `1.2.3` / `1.6.7` 上线 Maven Central 前，Central 上已发布的最新稳定基线仍为 Meguviz 家族 `1.2.0`（含 `meguviz-bom:1.2.0`）与 `lumen-engine:1.6.6`（`lumen-bridge-meguviz-android:1.6.2`），全系列零 JitPack。

## `1.2.3` 相对 Central `1.2.0` 的增量公开 API

- **`android-runtime`**：
  - `LifecycleScope.onClose(Runnable)`、`LifecycleScope.observeActive(Consumer<Boolean>)`
  - `MainThreadDispatcher.shared()`
  - `FrameTick.hasDeadline()`、`deadlineNanosOr(long)`、`expectedPresentationNanosOr(long)`、`workBudgetNanosOr(long, long, long)`
  - `BoundedMailbox.tryOfferState(...)`（3/4 参）、`tryOfferCommand(...)`（2/3 参）、`BoundedMailbox.Offers.submitWithoutHandles()`
  - `MemoryBudgetObserver.observePackage(Context, Looper, LongConsumer)`（并修正回调形参与 Javadoc：回调收平台阈值 `budgetBytes`，用量读 `snapshot()`，推荐后台 `HandlerThread` Looper）
- **`android-window`**：
  - `WindowSession.WindowFrameChannel.isClosed()`、`onClose(Runnable)`
  - `InsetsSlot.applyPaddingToOwnedContainer(View, int)`、`applyMarginsToOwnedContainer(View, int)`
  - `Int.toPx(Context|Resources)`、`Float.toPx(Context|Resources)`（零装箱重载）
  - `AndroidVersion.S_V2`、`AndroidVersion.V`、`AndroidVersion.isAtLeastFull(int, int)`
  - `android-window` 与 `android-lifecycle` 公开参数与返回值全面补齐 `@NonNull`（`android-runtime` 与 `android-resources-loader` 严格保持零 AndroidX 依赖）。

## CI 与宿主验证基线

- **自动 CI（`.github/workflows/verify.yml`）**：对 `main` 的 `push`、`pull_request` 与手动触发自动并行运行 `host-linux`（`ubuntu-latest`）与 `host-windows`（`windows-latest`），统一使用 Temurin JDK `25`、`platforms;android-37.0`、`platforms;android-37.2` 与 `build-tools;37.0.0`，覆盖：
  1. `scripts/test_verification.py` 门禁负例单测；
  2. `dumpApi`、`scripts/verification.py consumer-pin` 与完整 `verifyHost`（四模块单测、Lint、本地候选发布、独立 `samples` R8 混淆构建与消费校验、`api/*.txt` 与已发布 `1.1.0`/`1.2.0` 公开 API 超集校验）；
  3. `benchmarks/host-core/*.java` 纯 JDK 编译校验（确认 `android-runtime/.../core/*.java` 无 AndroidX 泄漏）。
- **当前宿主门禁测试规模**：共 **329 项**（`android-runtime` 122、`android-window` 112、`android-lifecycle` 28、`android-resources-loader` 10、`gate-negatives` 57），四模块 `lintDebug` 0 Error。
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
