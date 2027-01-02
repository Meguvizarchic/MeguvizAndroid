# BoundedMailbox 分配优化与侵入式数据结构

本文件记录 `android-runtime` `BoundedMailbox` 从早期容器实现到当前侵入式链表、48 B 紧凑 `WorkHandle` 与无句柄 0 分配快路径的架构、不变量与最新宿主 JVM 静默实测数据。完整 API 契约与用法见 [MAILBOX_API.md](MAILBOX_API.md)，全库基准汇总见 [RUNTIME_FAST_PATHS.md](RUNTIME_FAST_PATHS.md)。

## 一、现行架构与分配优化

### 1. 第一层：零 API 变更的布局与内联优化
- **`WorkHandle` 压缩至 `48 B`（`56 B → 48 B`，64-bit CompressedOops）**：
  - `volatile Outcome`（4 B 引用）→ `volatile byte outcome`（1 B，查静态 `OUTCOMES[]`）+ `byte flags`（1 B：`FLAG_STATE` / `FLAG_EXTRACTED` / `FLAG_REPLACED` / `FLAG_UNEXPOSED` / `FLAG_IN_BATCH` / `FLAG_POOLABLE`）；
  - 严格互斥的 `mailbox`（`final class BoundedMailbox`）与 `failure`（终态才写）合并为 `volatile Object mailboxOrFailure`（先写 `mailboxOrFailure` 再写 `outcome` 保证 JMM 可见性）；
  - 用 `int extractedCount` + 复用 `drainBatch`（仅重入时懒建 `nestedBatches`）替代独立的 `HandleQueue extracted`，并将 `drainBatch.clear()` 移入 `drain()` 尾部已有的 `synchronized (lock)` 块内（无额外锁、消除并发 `terminateAll` 竞态）；此后状态项永不进入 `HandleQueue`、命令项永无 `Slot`，将 `slot` 与 `previousLink` 合并为 `Object slotOrPrev`。
- **热路径方法内联拆分**：将 `offerState`/`offerCommand` 的重逻辑抽入 `offerInternal`，使公开薄包装满足 HotSpot C2 内联阈值，在合适调用点允许标量替换 `new Submission(...)`（`-24 B/offer`）；同时 `Offers.reset(false)` 跳过已被 `submit()` 清空的载荷数组，`admitAll` 直接返回 `accepted` 计数。
- **全 O(1) 侵入式队列**：最新状态直接挂在 `Slot.latest`、状态排空序为侵入式双向链表 `SlotQueue`、待决命令为侵入式双向链表 `HandleQueue`；取消、替换、暂停与 `terminateLocked` 均为 O(1) 摘链（消除早期 `IdentityHashMap` / `ArrayDeque` 分配与 `pendingCommands` 退化风险）。

### 2. 第二层：无句柄零分配快路径（`1.2.3`）
- 新增 `tryOfferState(Slot, WorkToken, Runnable[, Runnable])`、`tryOfferCommand(WorkToken, Runnable[, Runnable])` 与 `Offers.submitWithoutHandles()`。
- **并发与对象池安全不变量**：仅当未向调用方暴露 `WorkHandle`（`unexposed == true`）且 `release == NOOP_RELEASE` 时标记 `FLAG_POOLABLE`；`recycleLocked` 校验 `!closed && (flags & (FLAG_POOLABLE | FLAG_IN_BATCH)) == FLAG_POOLABLE && outcome != OUTCOME_PENDING && outcome != OUTCOME_RUNNING` 并清空全部载荷后，才在既有 `synchronized (lock)` 内归还上限 `64` 的单向空闲链表 `freeHead`（防止 `setPaused(true)` 中途重入队的状态项被误回收）；`terminateAll()` 立即置空 `freeHead = null`。

### 3. 第三层：自适应缩容、无锁快拒与帧预算切片（`1.2.3`）
- **锁前无锁快拒**：`offerInternal`、`tryOfferInternal` 与 `admitAll` 进入 `synchronized (lock)` 前先读 `volatile boolean closed` 与 `admissionClosedByScopeOrParent()`，邮箱或父域已关闭时直接返回 `REJECTED_CLOSED`，避免退场期无谓争锁。
- **父域门控与公开 `onClose()`**：新增 7 参 `parentScope` 构造器供 `ViewScope.openMailbox` 接入 `session.lifecycle()`；新增独立 `setOwnerCloseListener(Runnable)`，让外部调用方可持续使用公开 `onClose(Runnable)`。
- **owner 线程内联标脏与唤醒合并**：在 owner 线程提交且无需先释放被替换项时，直接内联请求帧；批量 `admitAll` 中若调度器已排期或正在 drain，在持锁期内直接标脏通道，减少额外驱动调用。
- **帧预算切片与命令饥饿防护**：`drain()` 在 `tick.hasDeadline()` 生效且 `i > 0` 时按 `1 ms` 尾留（`DEADLINE_RESERVE_NANOS`）切片，采用 `[1, 4]` 自适应采样步长减少快任务下的 `System.nanoTime()` 调用，并将未执行项逆序放回各自队列头部；若本帧尚未运行过命令，放行首条待决命令（`allowFirstCommand`），避免持续状态更新导致命令饥饿。
- **高水位缩容**：`Offers.reset()` 在暂存数组长度 `> 256` 时缩容回 `64`；`drainBatch` 在历史容量 `> 256` 且队列排空后经 `trimToSize()` + `ensureCapacity(64)` 回缩，避免突发尖峰后长期驻留大数组。

## 二、静默宿主 JVM 实测（OpenJDK `25.0.5.1`）

采集环境：静默宿主 JVM（纯 HotSpot JVM `25.0.5.1`；下表为 Round 2 分配基线采集，帧排空组为 `8 邮箱 × 16 slot × 10,000 帧`，热身 `3,000` 帧、测量窗 `7,000` 帧、`224,000 ops/rep`；`MailboxOffersBenchmark` 为 `batch=8, rounds=10,000, drain=live`；Round 3/4 稳态分配保持 `2,352 B/帧` 与 `52.0 B/offer` 不变）：

| 基准与路径 | 实测分配（3 reps / 单轮） | 较 Round 1 基线变化 | 逐字节分解 |
| --- | --- | --- | --- |
| `FrameBufferBenchmark`（`benchmarks/host-core/` 原 `offer*`） | `2,826` / **`2,352`** / `3,120 B/帧` | 较 `3,376 B/帧` 降 **`-7.6% ~ -30.3%`** | `WorkHandle 56→48 B` 稳省 `256 B/帧`；rep1 C2 标量替换 `Submission` 再省 `768 B/帧` |
| 同夹具独立对照（`tryOffer*` 带 `release`）* | **`2,352 / 2,352 / 2,352 B/帧`**（`gc=0`） | 较 `3,376 B/帧` 稳降 **`-30.3%`** | `768 B` 基准 lambda + `1,536 B` `WorkHandle` + `48 B` `FrameTick`（不依赖 C2 逃逸分析） |
| 同夹具独立对照（`tryOffer*` 无 `release` 简写）* | **`816 / 816 / 816 B/帧`**（`gc=0`） | 较 `3,376 B/帧` 稳降 **`-75.8%`**（邮箱侧 `-100%`） | `768 B` 基准 lambda + `48 B` `FrameTick` + **`0 B` `BoundedMailbox`** |
| `MailboxOffersBenchmark` `items`（1 生产者） | **`76.0 B/offer`**（`630.8 ns/offer`） | 较 `84.0 B/offer` 降 **`-8.0 B/offer`** | `48 B WorkHandle + 24 B Submission + 4 B` 计时 lambda |
| `MailboxOffersBenchmark` `batch`（4 生产者 `Offers`） | **`52.0 B/offer`**（`1,324.7 ns/offer`） | 较 `60.0 B/offer` 降 **`-8.0 B/offer`** | `48 B WorkHandle + 4 B` 计时 lambda（零 `Submission`） |

> \* 注：两项无句柄对照为基于 `FrameBufferBenchmark` 同一工作量仅替换 `offer* → tryOffer*` 的独立宿主对照基准，未随 `benchmarks/host-core/` 提交。Round 4 自适应 `[1, 4]` 时钟采样步长在 `10 × 256` 快命令（余量 `> 256 µs`）场景下将 `System.nanoTime()` 调用次数由 `2,550` 次降至 `682` 次（`-73.3%`），慢任务（单步 `20 µs >= 16 µs`）维持 `630` 次并按预期回退步长 `1`。

## 三、历史演进摘要（2026-11 至 2027-01）

| 阶段 | 关键演进 | 代表收益 |
| --- | --- | --- |
| 2026-11 早期轮次 | 单例 `Signal` 复用、`setPaused` 幂等、移除共享 `Signal` 按引用删除修复唤醒停摆、构造器 `scope.own` 失败回滚通道泄漏、`WorkHandle` 合并 `Item`/`Terminal` | 8 邮箱每帧分配由 `~7,408 B` 逐步降至 `3,112 B`；3,000 轮双生产者并发门控零停摆（窗口侧同类加固见 [WINDOW_DISPATCH.md](WINDOW_DISPATCH.md)） |
| 2026-12 Round 1 (`86175bb`) | 全面侵入式 `Slot.latest` / `SlotQueue` / `HandleQueue` + `terminateLocked` `pendingCommands` 修复 | `staging-to-run` 提速 `1.85–9.69×`，每 offer 减 `8 B` |
| 2026-12 至 2027-01 Round 2–4（当前 `1.2.3`） | `WorkHandle` 压至 `48 B`、`drainBatch` 锁内清理、`offerInternal` 拆分、无句柄 `tryOffer*`/`submitWithoutHandles` 节点池、锁前无锁快拒、7 参 `parentScope`、API 33+ 切片与命令饥饿防护、`[1, 4]` 自适应时钟步长、owner 线程内联标脏、高水位缩容 | `FrameBuffer` 稳态 `2,352 B/帧`；无句柄无 `release` 路径邮箱精确 `0 B/offer`；快任务 `nanoTime()` 调用降 `-73.3%`；突发尖峰后数组自动回缩至 `64` |

## 四、跨平台复现方式

```bash
# Linux / macOS — 单元测试（Robolectric SDK 37 需 JDK 21+）
./gradlew :android-runtime:testDebugUnitTest --no-daemon

# Linux / macOS — 纯 JVM 基准（JDK 21+）
mkdir -p build/host-core-bench
javac -nowarn -d build/host-core-bench \
  android-runtime/src/main/java/io/github/jichuo1/meguviz/android/runtime/core/*.java \
  benchmarks/host-core/*.java
java -cp build/host-core-bench FrameBufferBenchmark 8 16 10000 3000 3
java -cp build/host-core-bench MailboxOffersBenchmark batch 4 8 10000 live
```

```powershell
# Windows PowerShell — 单元测试与完整门禁（verifyHost 需 JDK 25/27）
.\gradlew.bat :android-runtime:testDebugUnitTest --no-daemon
pwsh -File scripts/run-gradle.ps1 verifyHost
```

## 五、残余风险与适用范围说明

- 极端抢占窗口下若 owner 队列出现重复 `Signal`，多余一次会因 `signalPending` 检查早退，不漏唤醒也不重复请求平台帧。
- 上述数据均采集自宿主 HotSpot JVM，不含 ART 与真机测量，不作为真机帧 pacing 验收结论；完整门禁 `verifyHost` 需在 JDK 25 或 JDK 27 环境下执行（当前 `verification/required-host-tests.json` 收录 `android-runtime` 单测 `148` 项，全仓门禁合计 `404` 项）。
