# Runtime 快路径与最新宿主基准总览

本文件汇总 `MeguvizAndroid` `android-runtime`（及窗口联动核心路径）的现行快路径架构、零分配接口指引、最新 Round 2 宿主 JVM 静默基准数据及跨平台复现方式。

> **专题深入阅读**：
> - 有界邮箱契约、多线程用法与无句柄快路径：[MAILBOX_API.md](MAILBOX_API.md)
> - 邮箱分配结构拆解与演进：[MAILBOX_ALLOCATION.md](MAILBOX_ALLOCATION.md)
> - `RetiringRegistry` 无锁分条读路径与 JMM：[REGISTRY_READ_PATH.md](REGISTRY_READ_PATH.md)
> - 窗口 Insets 与回调分发加固：[WINDOW_DISPATCH.md](WINDOW_DISPATCH.md)

## 一、现行快路径总览

| 组件 | 现行快路径实现 | 面向开发者的显式指引（`[main]` 为当前源码新增，尚未进 Central `1.2.0`） |
| --- | --- | --- |
| **`BoundedMailbox`** | `WorkHandle` 压至 **48 B**（`volatile byte outcome` + `byte flags` + 互斥合并 `mailboxOrFailure` / `slotOrPrev`）；侵入式 `Slot.latest` / `SlotQueue` / `HandleQueue`；`drainBatch` 复用且在 `finally { synchronized(lock) }` 内清理；`offerInternal` 拆分令 `offer*` 可热内联；无句柄路径复用上限 `64` 的 `freeHead` 池 | 不需逐条取消句柄时优先用 `tryOfferState`/`tryOfferCommand` `[main]`（无 `release` 稳态 **`0 B/offer`**）或复用生产者独占 `Offers` + `submitWithoutHandles()` `[main]`（Central `1.2.0` 用 `Offers.submit()`） |
| **`FrameScheduler`** | `int pendingCount` O(1) 有活判定 + `channels.size() <= 64` 时用 `long pendingBits` + `Long.numberOfTrailingZeros` 实现真 **O(pending)** 轮转派发；复用实例数组 `BatchEntry[]`（重入安全退让） | 单窗口共享一个 `FrameScheduler`；`WindowSession.open` 默认懒创建，纯观察页面零调度器开销 |
| **`FrameTick`** | 原始字段直存 `boolean hasDeadline` / `hasPresentation` + `long` 时间戳，避免 48 B 不可变帧对象外任何额外装箱；无异常符号溢出计算 | 帧回调热路径用 `hasDeadline()` + `deadlineNanosOr(fb)` / `expectedPresentationNanosOr(fb)` / `workBudgetNanosOr(now, reserve, fb)` `[main]`，替代装箱 `Long` 访问器 |
| **`BudgetFrameDriver` / `ChoreographerDriver`** | `WindowSession.open` 默认接入 `BudgetFrameDriver(owner, true)`（API 33+ 读 `FrameTimeline.deadlineNanos`，过滤非正 deadline 与元数据异常回退 unknown）；双驱动均维护 2 槽位 `pending`/`spare` 乒乓复用 | 无需额外包装 `Choreographer`；独立构造 `FrameScheduler` 时也推荐传入 `new BudgetFrameDriver(owner, true)` |
| **`MainThreadDispatcher`** | 进程级共享主线程 `Handler` 单例（按 `Looper.getMainLooper()` 身份核验，测试替换 Looper 自动重建） | 用 `MainThreadDispatcher.shared()` `[main]` 替代多处 `new MainThreadDispatcher()` |
| **`LifecycleScope`** | 同 `OwnerDispatcher` 额外域走 `EpochDomain.matchesForOwner` 消除重复 `checkOwner()`；`observeActive` 仅在活跃态翻转时同步通知 | 子组件用 `observeActive(Consumer<Boolean>)` `[main]` 与 `onClose(Runnable)` `[main]` 挂接，避免手工串联启停状态 |
| **`RetiringRegistry`** | `maxLeases <= 16` 缓存行填充单许可 `PermitStripe`（1 次 L1 CAS + Dekker + `lazySet(null)`）；`>16` 16 分条无锁计数；`Lease.close()` 用 `AtomicReferenceFieldUpdater` CAS 无锁释放；`replace()` 先校验再分配 | 稳态并发读直接走 `tryAcquire()` / `snapshot()` / `close()`（零全局锁）；控制 `maxLeases <= 16` 可命中单许可快路径 |

## 二、Round 2 静默宿主 JVM 基准真值（OpenJDK `25.0.5.1`）

以下数据在静默宿主环境下采集自当前 `HEAD`（纯 HotSpot JVM 25.0.5.1，无 Android / Robolectric / 真机 ART）：

### 1. 邮箱与帧排空（`8 邮箱 × 16 slot × 10,000 帧`，热身 `3,000` 帧，测量窗 `7,000` 帧 = `224,000 ops/rep`）

| 基准配置 | 每帧主线程分配（3 reps） | 每帧耗时 `ns/frame`（3 reps） | GC 次数 | 逐字节构成与说明 |
| --- | --- | --- | --- | --- |
| `FrameBufferBenchmark`（`benchmarks/host-core/` 未改基准，`offer*` 返回 `Submission`） | `2,826` / **`2,352`** / `3,120 B` | `16,572` / `5,238` / `14,194 ns` | `1 / 0 / 0` | 相对 R1 基线 `3,376 B/帧` 下降 **`-7.6% ~ -30.3%`**（`WorkHandle 56→48 B` 稳降 `256 B/帧`；C2 标量替换 `Submission` 时达 `2,352 B/帧`） |
| 无句柄带清理对照探针（同夹具将 `offer*` 改为 `tryOffer*` 4/3 参带 `release`）* | **`2,352 / 2,352 / 2,352 B`** | `10,175` / `7,182` / `9,897 ns` | `0 / 0 / 0` | 不依赖 C2 逃逸分析即可稳定消除全部 `Submission`（`768 B` 基准 lambda + `1,536 B` `WorkHandle` + `48 B` `FrameTick`） |
| 无句柄无清理池化对照探针（同夹具改为 `tryOffer*` 3/2 参无 `release` 快路径）* | **`816 / 816 / 816 B`** | `9,299` / `8,826` / `5,732 ns` | `0 / 0 / 0` | **`BoundedMailbox` 精确 `0 B/offer`**（`816 B` 全为基准捕获的 `32×24 B` lambda + `48 B` 不可变 `FrameTick`，总分配较 R1 `-75.8%`，邮箱侧 `-100%`） |

> \* 注：上述两项无句柄对照探针为基于 `FrameBufferBenchmark` 同一工作量仅替换提交调用的独立宿主对照基准，未随 `benchmarks/host-core/` 提交；第 4 节命令复现仓内自带的 `FrameBufferBenchmark`、`MailboxOffersBenchmark` 与 `RegistryReadBenchmark`。

### 2. 多生产者批量提交（`MailboxOffersBenchmark`，`batch=8, rounds=10,000, drain=live`）

| 模式 | 生产者数 | 生产者每 offer 分配 | 生产者耗时 `ns/offer` | 唤醒次数 | `staging_to_run` p50 / p99 | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| `items`（逐条 `offerCommand`） | `1` | **`76.0 B/offer`** | `630.8 ns` | `6` | `4,756.7 / 7,790.4 µs` | 较 R1 `84.0 B/offer` 稳定再降 **`-8.0 B/offer`**（`WorkHandle 56→48 B`） |
| `batch`（复用 `Offers.submit()`） | `4` | **`52.0 B/offer`** | `1,324.7 ns` | `4` | `28,175.0 / 40,978.3 µs` | 较 R1 `60.0 B/offer` 稳定再降 **`-8.0 B/offer`**，直抵 `48 B WorkHandle + 4 B 计时 lambda` 下界 |

### 3. 无锁退役注册表（`RegistryReadBenchmark`，`4 workers × 10,000 ops/worker = 40,000 ops/rep`，热身 `2,000` + `1 warmup_run`）

| 模式 | 3 reps `ns/op` | 3 reps 总 `cpu_ns` | `rejected` | 说明 |
| --- | --- | --- | --- | --- |
| `steady`（含 `snapshot().bind`） | `171` / `178` / **`27 ns/op`** | `10.51` / `10.20` / **`3.74 ms`** | `0` | 无锁单许可 `PermitStripe`（4 workers `<= 16`）；热态 rep2 达 `27 ns/op`（容器多核调度下前两轮存在 OS 调度抖动，如实保留全部 3 轮） |
| `acquire`（不含 `snapshot`） | **`43`** / `106` / `248 ns/op` | `5.65` / `5.46` / `9.57 ms` | `0` | 同等无锁 `tryAcquire`/`close` 流量，校验和 `148,000` 一致 |

## 三、历史关键加固摘要（2026-11）

- **帧预算默认接线与异常回退**：`BudgetFrameDriver.VsyncDriver` 经 `isUsableDeadline(long)` 过滤非正 deadline，并将 `FrameData` 读取纳入同一 `try` 块，避免异常逃逸导致 `FrameScheduler.scheduled` 卡死；`WindowSession.open` 默认使用 `new BudgetFrameDriver(owner, true)`。
- **重入安全不变量**：`BoundedMailbox.drain` 与 `FrameScheduler.onFrame` 均通过 `wasDraining` 保存/恢复防止嵌套重入破坏外层实例缓冲，且在 `finally` 必清载荷引用。

## 四、跨平台复现方式

```bash
# Linux / macOS — 单元测试与 Lint（Robolectric SDK 37 需 JDK 21+）
./gradlew :android-runtime:testDebugUnitTest :android-runtime:lintDebug --no-daemon

# Linux / macOS — 完整宿主门禁（需 JAVA_HOME 指向 JDK 25 或 JDK 27）
./gradlew verifyHost --console=plain --no-daemon

# Linux / macOS — 纯 JVM 微基准（benchmarks/ 不在根 Gradle 构建内，JDK 21+）
mkdir -p build/host-core-bench
javac -nowarn -d build/host-core-bench \
  android-runtime/src/main/java/io/github/jichuo1/meguviz/android/runtime/core/*.java \
  benchmarks/host-core/*.java
java -cp build/host-core-bench FrameBufferBenchmark 8 16 10000 3000 3
java -cp build/host-core-bench MailboxOffersBenchmark items 1 8 10000 live
java -cp build/host-core-bench MailboxOffersBenchmark batch 4 8 10000 live
java -cp build/host-core-bench RegistryReadBenchmark steady 4 10000 2000 3 1
```

```powershell
# Windows PowerShell — 完整宿主门禁（JDK 25/27）
pwsh -File scripts/run-gradle.ps1 verifyHost

# Windows PowerShell — 纯 JVM 帧缓冲基准
javac -nowarn -d build\host-core-bench `
  android-runtime\src\main\java\io\github\jichuo1\meguviz\android\runtime\core\*.java `
  benchmarks\host-core\*.java
java -cp build\host-core-bench FrameBufferBenchmark 8 16 10000 3000 3
```

## 五、适用范围与验证说明

- `android-runtime` 通过 `aarMetadata` 将消费方最低 `compileSdk` 维持在 `37`，全部快路径改动保持 Java 17 字节码与非破坏性向后兼容。
- 上述基准数据均采集自宿主 HotSpot JVM，不构成真机 ART 性能或设备帧 pacing 结论；`BudgetFrameDriver` 默认路径在真实设备上的 `postVsyncCallback` 兼容性须通过设备矩阵测试确认。
