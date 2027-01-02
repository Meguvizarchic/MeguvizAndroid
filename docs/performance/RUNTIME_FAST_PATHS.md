# Runtime 快路径与最新宿主基准总览

本文件汇总 `MeguvizAndroid` `android-runtime`（及窗口联动核心路径）的现行快路径架构、零分配接口指引、宿主 JVM 静默基准数据及跨平台复现方式。

> **专题深入阅读**：
> - 有界邮箱契约、多线程用法与无句柄快路径：[MAILBOX_API.md](MAILBOX_API.md)
> - 邮箱分配结构拆解与演进：[MAILBOX_ALLOCATION.md](MAILBOX_ALLOCATION.md)
> - `RetiringRegistry` 无锁分条读路径与 JMM：[REGISTRY_READ_PATH.md](REGISTRY_READ_PATH.md)
> - 窗口 Insets 与回调分发加固：[WINDOW_DISPATCH.md](WINDOW_DISPATCH.md)

## 一、现行快路径与自适应后端总览

| 组件 | 现行快路径与自适应后端实现 | 面向开发者的显式指引（`1.2.3` 相对 Central `1.2.0` 增量见 [开发状态](../DEVELOPMENT_STATUS.md)） |
| --- | --- | --- |
| **`BoundedMailbox`** | `WorkHandle` 压至 **48 B**（`volatile byte outcome` + `byte flags` + 互斥合并 `mailboxOrFailure` / `slotOrPrev`）；侵入式 `Slot.latest` / `SlotQueue` / `HandleQueue`；锁前 `closed`/父域无锁快拒；7 参 `parentScope` 门控；owner 线程已排期时直接内联标脏；`drain()` API 33+ `1 ms` 尾留切片（`[1, 4]` 自适应时钟采样步长）并每帧至少放行一条待决命令，避免高频状态更新导致命令饥饿；`Offers` 与 `drainBatch` 超过 `256` 后自动回缩至 `64`；无句柄路径复用上限 `64` 的 `freeHead` 池；`setOwnerCloseListener` 让公开 `onClose()` 留给外部调用方使用 | 不需逐条取消句柄时优先用 `tryOfferState`/`tryOfferCommand`（无 `release` 稳态 `0 B/offer`）或复用生产者独占 `Offers` + `submitWithoutHandles()`（Central `1.2.0` 用 `Offers.submit()`）；通过 `ViewScope.openMailbox` 创建的邮箱已自动接入父窗口门控并可直接调用 `onClose()` |
| **`FrameScheduler`** | `int pendingCount` O(1) 有活判定；`channels.size() <= 64` 走单字 `long pendingBits` + `Long.numberOfTrailingZeros` 的 O(pending) 轮转，`>64` 自动扩展至多字 `long[] extraPendingBits` 位图（删通道自动压缩回退单字）；API 33+ 按 `1 ms` 尾留切片（每帧至少推进 1 个通道），配额或截止时间截断后锁存耗尽态并在下一帧从首个延后通道优先续跑；实例数组 `BatchEntry[]` 复用且在 `length >= 64` 连续 8 帧低水位时迟滞缩容至 `max(16, size * 2)` | 单窗口共享一个 `FrameScheduler`；`WindowSession.open` 默认懒创建，纯观察页面零调度器开销 |
| **`FrameTick`** | 原始字段直存 `boolean hasDeadline` / 内部 `hasPresentation`（同时要求 `hasDeadline && expectedPresentationNanos > 0`）+ `long` 时间戳，避免 48 B 不可变帧对象外任何额外装箱；无异常符号溢出计算 | 帧回调热路径用 `hasDeadline()` + `deadlineNanosOr(fb)` / `expectedPresentationNanosOr(fb)` / `workBudgetNanosOr(now, reserve, fb)`，替代装箱 `Long` 访问器 |
| **`BudgetFrameDriver` / `ChoreographerDriver`** | `WindowSession.open` 默认接入 `BudgetFrameDriver(owner, true)`（API 33+ 读 `FrameTimeline.deadlineNanos`，过滤非正 deadline 与元数据异常回退 unknown）；两驱动均按 `Looper` 建立引用计数共享 VSync/Frame 扇出 Hub（`VsyncHub` / `FrameHub`），同一线程多个驱动合并为单次平台回调注册并按轮转公平派发；主 `Looper` 保留可复用的单一专用槽（空闲清空全部客户端引用并按上限裁缓冲），非主 `Looper` 空闲归零立即从静态表摘除，同时保留单客户端零快照数组快路径与回调对象复用 | 无需额外包装 `Choreographer`；独立构造 `FrameScheduler` 时也推荐传入 `new BudgetFrameDriver(owner, true)` |
| **`MainThreadDispatcher`** | 进程级共享主线程 `Handler` 单例（按 `Looper.getMainLooper()` 身份核验，测试替换 Looper 自动重建）；`new MainThreadDispatcher()` 惰性 DCL 解析 `Looper`/`Handler`，支持纯 JVM 构造与空操作 `remove`；新增 `dispatch(Runnable)` 主线程内联/跨线程投递 | 生产优先用 `MainThreadDispatcher.shared()`，并可用 `dispatch(Runnable)` 简化主/子线程统一派发 |
| **`LifecycleScope` / `ResourceState`** | 同 `OwnerDispatcher` 额外域走 `EpochDomain.matchesForOwner` 消除重复 `checkOwner()`；`observeActive` 仅在活跃态翻转时同步通知；`trySetAttached`/`trySetStarted`/`trySetVisible` 避免关闭竞态抛错；`ResourceState.trimCache(maxEntries)` / `clearCache()` 按 LRU 裁剪或清空派生值缓存而不推进代次 | 子组件用 `observeActive(Consumer<Boolean>)` 与 `onClose(Runnable)` 挂接；低内存回调可调 `resourceState.trimCache(n)` / `clearCache()` 释放缓存而不作废既有令牌 |
| **`MemoryBudgetObserver`** | API 37.2 `MemoryBudgetApi37` 运行时完整版本隔离；同域同 `Looper`（进程/包）订阅者按单点平台监听扇出，减少重复 Binder 注册；2 参默认重载按订阅者引用计数复用进程共享后台守护 `HandlerThread`（`"meguviz-memory-budget"`），最后一位订阅者关闭时安全退出线程；`close()` 立即断开静态 `Relay`，在归属线程、退出中线程或已死线程场景均可安全注销 | 优先用 `observeAuto` / `observeProcess` / `observePackage(context, cb)`，回调收阈值 `budgetBytes`，在归属 Looper 上读 `snapshot()` 获取当前用量 |
| **`RetiringRegistry`** | `maxLeases <= 16` 缓存行填充单许可 `PermitStripe`（1 次 L1 CAS + Dekker + `lazySet(null)`）；`>16` 16 分条无锁计数；黄金比例 `threadHash()` + 互质 `probeStep()` 降低条带碰撞；`Lease.close()` 用 `AtomicReferenceFieldUpdater` CAS 无锁释放；`replace()` 先校验再分配；内置 R8 `consumer-rules.pro` 保护反射字段名、API 33 VSync 隔离与 API 37.2 `MemoryBudgetObserver` 防垂直合并 | 稳态并发读直接走 `tryAcquire()` / `snapshot()` / `close()`（零全局锁）；控制 `maxLeases <= 16` 可命中单许可快路径 |

## 二、静默宿主 JVM 基准数据（OpenJDK `25.0.5.1`）

以下数据均采集自静默宿主环境（纯 HotSpot JVM 25.0.5.1，无 Android / Robolectric / 真机 ART）；第 1–3 节为 Round 2 分配与吞吐基线，第 4–5 节为 Round 3 与 Round 4 对照补测：

### 1. 邮箱与帧排空（`8 邮箱 × 16 slot × 10,000 帧`，热身 `3,000` 帧，测量窗 `7,000` 帧 = `224,000 ops/rep`）

| 基准配置 | 每帧主线程分配（3 reps） | 每帧耗时 `ns/frame`（3 reps） | GC 次数 | 逐字节构成与说明 |
| --- | --- | --- | --- | --- |
| `FrameBufferBenchmark`（`benchmarks/host-core/` 未改基准，`offer*` 返回 `Submission`） | `2,826` / **`2,352`** / `3,120 B` | `16,572` / `5,238` / `14,194 ns` | `1 / 0 / 0` | 相对 R1 基线 `3,376 B/帧` 下降 **`-7.6% ~ -30.3%`**（`WorkHandle 56→48 B` 稳降 `256 B/帧`；C2 标量替换 `Submission` 时达 `2,352 B/帧`） |
| 无句柄带清理对照探针（同夹具将 `offer*` 改为 `tryOffer*` 4/3 参带 `release`）* | **`2,352 / 2,352 / 2,352 B`** | `10,175` / `7,182` / `9,897 ns` | `0 / 0 / 0` | 不依赖 C2 逃逸分析即可稳定消除全部 `Submission`（`768 B` 基准 lambda + `1,536 B` `WorkHandle` + `48 B` `FrameTick`） |
| 无句柄无清理池化对照探针（同夹具改为 `tryOffer*` 3/2 参无 `release` 快路径）* | **`816 / 816 / 816 B`** | `9,299` / `8,826` / `5,732 ns` | `0 / 0 / 0` | **`BoundedMailbox` 精确 `0 B/offer`**（`816 B` 全为基准捕获的 `32×24 B` lambda + `48 B` 不可变 `FrameTick`，总分配较 R1 `-75.8%`，邮箱侧 `-100%`） |

> \* 注：上述两项无句柄对照探针为基于 `FrameBufferBenchmark` 同一工作量仅替换提交调用的独立宿主对照基准，未随 `benchmarks/host-core/` 提交；第四节命令复现仓内自带的 `FrameBufferBenchmark`、`MailboxOffersBenchmark` 与 `RegistryReadBenchmark`。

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

### 4. Round 3 静默宿主对照补测（OpenJDK `25.0.5.1`，Linux `x86_64` 纯宿主 JVM）

以下对照数据在同一静默宿主环境采集（不外推 Android/ART 或真机帧率）：
- **既有基准复测**：`FrameBufferBenchmark` rep2 C2 稳态 `6,762 ns/frame` / `2,352 B/frame`（`gc=0`）；`MailboxOffersBenchmark` `items (1p)` `508.8 ns/offer` / `76.0 B/offer`，`batch (4p)` `1,115.7 ns/offer` / `52.0 B/offer`（吞吐相对 R2 提升 `1.19–1.24×`，分配持平）；`RegistryReadBenchmark` `steady` 中位 `176 ns/op`（最低 `97 ns/op`），`acquire` 中位 `76 ns/op`。
- **共享 VSync / Frame Hub（3 并发驱动对照）**：API 33+ `VsyncDriver`（`VsyncHub`）与 API `<33` `ChoreographerDriver`（`FrameHub`）每帧平台回调注册数均由 `3 → 1`，依次取消 3 个驱动时 `removeVsyncCallback` 为 `0/0/1`（R2 为 `1/2/3`）；Round 3 中全部活跃客户端归零后静态 `hubs` 清零（`1 → 0`），Round 4 起主 `Looper` 改为复用独立 `mainHub` 槽并在空闲时清空全部客户端引用，非主 `Looper` 仍于空闲后立即从 `hubs` 摘除。
- **`FrameScheduler` `size > 64` 多字位图与高水位缩容（100,000 帧中位数）**：
  - 稀疏调度加速（R2 线性扫描 → R3 多字位图）：`size=65`（`p=1/4/8`）`2.06× / 2.32× / 2.52×`；`size=128` `6.52× / 6.05× / 4.16×`；`size=256` `4.75× / 10.05× / 6.93×`；`size=512` `12.11× / 16.67× / 11.09×`；满载 `size=128, p=128` `3,334 → 3,040 ns`（`1.10×`，`0 B/frame`）。
  - 内存回缩验证：`size=256` 缩回 `size=16` 后，`extraPendingBits` 归 `null`，连续 8 帧后 `batchEntries` 由 `256` 缩容至 `32`。

### 5. Round 4 静默宿主对照补测（OpenJDK `25.0.5.1`，Linux `x86_64` 纯宿主 JVM）

- **既有基准回归**：`FrameBufferBenchmark`（`8 mailbox / 16 slot / 20,000 帧 / 5,000 预热 / 5 rep`）ABBA 交错中位数 `5,936 / 6,036 ns/frame`（Round 3 为 `6,617 / 6,130 ns/frame`），稳态分配保持 `2,352 B/frame`；`MailboxOffersBenchmark` `solo batch` 保持 `52.0 B/offer`（`219.8 / 238.4 ns/offer`）。
- **`FrameScheduler` 公平续跑与 `budgetExhausted` 断路器**：
  - 10 通道 `{0, 9}`、`globalQuota=1`（30 帧）：最大饥饿帧数由 `9` 降至 `1`（执行分布由 `[0:3, 9:27]` 变为 `[0:15, 9:15]`）；
  - 10 通道 `{0, 4, 9}` 过期 deadline（`50 µs < 1 ms`，30 帧）：最大饥饿帧数由 `9` 降至 `2`（分布由 `[0:3, 4:12, 9:15]` 变为 `[0:10, 4:10, 9:10]`）；
  - `budgetExhausted` 断路器：10 通道 100 帧 `System.nanoTime()` 调用由 `900` 次降至 `100` 次（`-88.9%`），帧耗时降 `-41.0%`；64 通道 100 帧 `System.nanoTime()` 调用由 `6,300` 次降至 `100` 次（`-98.4%`），帧耗时降 `-58.9%`。
- **`BoundedMailbox` 自适应 `[1, 4]` 时钟步长**：`10 × 256` 快命令（余量 `> 256 µs`）`System.nanoTime()` 调用由 `2,550` 次降至 `682` 次（`-73.3%`）；`10 × 64` 慢命令（单步 `20 µs >= 16 µs`）保持 `630` 次（按预期回退步长 `1`）。

## 三、历史关键加固摘要（2026-11）

- **帧预算默认接线与异常回退**：`BudgetFrameDriver.VsyncDriver` 经 `isUsableDeadline(long)` 过滤非正 deadline，并将 `FrameData` 读取纳入同一 `try` 块，避免异常逃逸导致 `FrameScheduler.scheduled` 卡死；`WindowSession.open` 默认使用 `new BudgetFrameDriver(owner, true)`。
- **重入安全不变量**：`BoundedMailbox.drain` 与 `FrameScheduler.onFrame` 均通过 `wasDraining` 保存/恢复防止嵌套重入破坏外层实例缓冲，且在 `finally` 中清空载荷引用。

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
