# BoundedMailbox 用法、契约与多线程快路径

`android-runtime` 的 `BoundedMailbox` 是有界、多生产者的 latest-state + FIFO-command 邮箱，也是跨线程交接点，无需在其外层再包装线程池或无界异步队列。任意线程可直接调用 `offer*` / `tryOffer*` / 生产者独占 `Offers` 提交任务；owner 线程负责帧调度、drain 与生命周期管理。

- 源码实现：`android-runtime/src/main/java/io/github/jichuo1/meguviz/android/runtime/core/BoundedMailbox.java`
- 可编译多线程示例：`android-runtime/src/test/java/io/github/jichuo1/meguviz/android/runtime/core/MailboxBackgroundProducerExampleTest.java`
- 分配演进与基准数据：[MAILBOX_ALLOCATION.md](MAILBOX_ALLOCATION.md) · [RUNTIME_FAST_PATHS.md](RUNTIME_FAST_PATHS.md)
- 模块独立性：该能力纯属 `android-runtime`（零 AndroidX 依赖），不依赖 `MeguvizUI` 或其他桥接库。

## 一、提交入口选型（按需选择分配成本最低的路径）

> `tryOfferState`、`tryOfferCommand`、`Offers.submitWithoutHandles()`、7 参 `parentScope` 构造器与 `setOwnerCloseListener` 均包含在 `1.2.3` 中；已发布的 Maven Central `1.2.0` 请使用 `offer*` 与 `Offers.submit()`。

| 入口类别 | 签名 | 返回值 | 适用场景 |
| --- | --- | --- | --- |
| **无句柄快路径（推荐）** | `tryOfferState(Slot, WorkToken, Runnable[, Runnable])`<br>`tryOfferCommand(WorkToken, Runnable[, Runnable])` | `Admission` | 无需逐条取消/查询 `WorkHandle` 的绝大多数高频提交；无 `release` 简写重载复用内部节点，JVM 与 ART 均达 `0 B/offer` |
| **生产者独占批提交（推荐）** | `Offers offers = box.offers();`<br>`offers.state(...).command(...).submit()`（或 `submitWithoutHandles()`；Kotlin 用 `offers.submitBatch { ... }`） | `int`（接收计数） | 单次加锁无交错提交多项，不分配 `Submission`；配合 `submitWithoutHandles()` 可进一步复用无 `release` 节点 |
| **带句柄单条提交** | `offerState(Slot, WorkToken, Runnable[, Runnable])`<br>`offerCommand(WorkToken, Runnable[, Runnable])` | `Submission`（含 `WorkHandle`） | 需要调用 `handle.cancel()` 或轮询 `handle.outcome()` 时使用 |
| **原子多步命令批** | `offerBatch(WorkToken, List<Runnable>[, Runnable])` | `Submission` | 多个 `Runnable` 须作为单条命令整批原子入队、批内顺序执行 |

> **简写重载与带 `release` 重载的区别**：省略 `release` 的简写形式内部复用静态空操作 `NOOP_RELEASE`，归属校验、容量背压与状态机与完整重载一致。仅当 `action` 不持有待释放的外部资源时使用简写；若持有原生句柄或缓冲区等需要回收的资源，应传入线程安全且轻量的 `release`，并在提交被拒收时由调用方立即自行释放（拒收不会触发 `release`）。

## 二、推荐装配与多线程模式

```java
// 1. owner（主）线程：使用共享主线程分发器与默认帧预算驱动装配
OwnerDispatcher owner = MainThreadDispatcher.shared(); // Central 1.2.0 用 new MainThreadDispatcher()
FrameScheduler scheduler = new FrameScheduler(owner, new BudgetFrameDriver(owner, true), errors, 64);
LifecycleScope scope = new LifecycleScope(owner, errors);
scope.setAttached(true);
scope.setStarted(true);
final WorkToken token = scope.lease(LifecycleScope.ALL).token();
BoundedMailbox box = new BoundedMailbox(scope, scheduler, errors, 64, 1024, 512);
BoundedMailbox.Slot slot = box.newSlot(); // newSlot() 只能在 owner 线程创建

// 2A. 后台线程 — 无自持资源、无需 WorkHandle（零分配首选）：
BoundedMailbox.Admission adm = box.tryOfferState(slot, token, () -> applyLatest(value));
if (adm != BoundedMailbox.Admission.ACCEPTED && adm != BoundedMailbox.Admission.REPLACED) {
    // REJECTED_CAPACITY（背压） / REJECTED_CLOSED / UNSUPPORTED
    return;
}

// 2B. 后台线程 — 持有必须释放的外部资源（完整形式）：
NativeHandle res = acquire();
BoundedMailbox.Submission work = box.offerCommand(token, () -> use(res), res::release);
if (!work.accepted()) res.release(); // 被拒收时邮箱不接管，调用方须立即释放

// 2C. 后台生产者线程专属批量缓冲（每线程持有并复用一个 Offers）：
BoundedMailbox.Offers offers = box.offers();
offers.state(slot, token, () -> applyLatest(value))
      .command(token, () -> logApplied());
int accepted = offers.submitWithoutHandles(); // Central 1.2.0 调用 offers.submit()
```

## 三、核心契约与线程边界

| 性质 | 行为 |
| --- | --- |
| **每 key latest** | 同一 `Slot` 多次 `offerState`/`tryOfferState`：旧项转为 `SUPERSEDED` 并立即释放，仅最后接收的值被执行一次；已排队槽位原位替换不改变 drain 顺序 |
| **command FIFO** | `offerCommand` / `tryOfferCommand` / `offerBatch` 按入队顺序执行；单生产者相对顺序严格保持，批内按序 |
| **背压与无锁快拒** | 新槽位或命令超过 `stateCapacity` / `commandCapacity` 返回 `REJECTED_CAPACITY`（零分配静态单例）；已存在 `Slot` 替换始终允许（`REPLACED`）；邮箱关闭或所属/父级作用域关闭受理后，`offerInternal`/`tryOfferInternal` 与 `Offers` 批提交在锁前通过 `volatile` 快速拒收并返回 `REJECTED_CLOSED` |
| **父域门控** | 7 参构造器 `BoundedMailbox(scope, parentScope, scheduler, sink, stateCapacity, commandCapacity, perFrameQuota)`（同 `OwnerDispatcher`）；`ViewScope.openMailbox` 自动传入 `session.lifecycle()` 作为 `parentScope`。一旦 `parentScope.admissionClosed()` 为真，新提交立即拒收、唤醒停止、已提取项终止为 `STALE` |
| **API 33+ 帧预算切片与命令饥饿防护** | `drain()` 在 `tick.hasDeadline()` 生效且 `i > 0` 时按 `1 ms` 尾留余量检查剩余预算（通过 `[1, 4]` 自适应采样步长减少时钟查询），超时时将未执行项逆序放回各自队列头部留待下一帧；每帧至少放行一条待决命令，避免高频状态更新导致命令饥饿 |
| **峰值高水位缩容** | `Offers.reset()` 在底层暂存数组长度超过 `256` 时缩容回 `64`；`drainBatch` 在历史容量超过 `256` 且队列排空后回缩至 `64`，避免偶发突发流长期占用内存 |
| **唤醒合并** | 任意数量并发跨线程提交仅维持一个未决唤醒（`signalPending`；10,000 次并发提交测试中 `posts == 1`）；owner 线程提交且调度器已排期或正在 drain 时直接内联标脏，避免多余驱动调用；极端抢占下的多余唤醒会早退，不会漏唤醒也不重复请求平台帧 |
| **资源释放与清理线程** | 每个已入队终止项的 `release` 恰好执行一次；被替换项的 `release` 可能在生产者线程执行，回调须线程安全、非阻塞且不抛业务异常；被拒收项不执行 `release` |
| **暂停与恢复** | `setPaused(true)` 保留已入队最新状态待恢复后派发，同时将待决与在途命令终止为 `INACTIVE` 并取消待决帧 |
| **异常、关闭与公开 `onClose()`** | `action` 或 `release` 抛错关闭当前邮箱、释放全部待决项并经 `ErrorSink` 上报；`close()` 释放全部待决项且不再执行 `action`。内部 `setOwnerCloseListener(Runnable)` 供 `ViewScope` 挂接回收，公开的 `onClose(Runnable)` 留给外部调用方自由注册 |
| **令牌失效与归属** | `WorkToken` 过期（`rebind` / `detach` / 资源失效）后项转为 `STALE`；非法 `Slot` / 跨作用域 `WorkToken` 返回 `UNSUPPORTED` |

**线程调用约束（对照源码）**：
- **任意线程安全**：`offerState`、`offerCommand`、`offerBatch`、`tryOfferState`、`tryOfferCommand`、`pendingStateCount()`、`pendingCommandCount()`、`isClosed()`、`lastFailure()`、`WorkHandle.outcome()`/`failure()`/`cancel()`。
- **单生产者线程独占**：`Offers` 实例可在任意线程创建并长期复用，不可跨线程共享同一个 `Offers` 实例。
- **仅 owner 线程（`checkOwner()` 校验）**：构造器（6 参 / 7 参）、`newSlot()`、`setPaused(boolean)`、`onClose(Runnable)`、`setOwnerCloseListener(Runnable)`、`close()`。

## 四、常见误用与替代写法

- 不要在邮箱外层再套无界 `Executor` 或 `LinkedBlockingQueue`：这会绕过有界背压与单唤醒合并，跨线程生产者直接调用邮箱即可。
- 不要把外部资源的释放逻辑写在 `action` 内部：在 `STALE`、`SUPERSEDED`、`INACTIVE` 或 `CLOSED` 终态下 `action` 不会执行，容易造成资源泄漏；应使用带 `release` 参数的重载，并在拒收分支自行释放。
- 不要在循环内调用返回 `Submission` 的 `offer*` 却丢弃返回的 `WorkHandle`：无需逐条取消或查状态时，改用 `tryOffer*` 或复用生产者专属的 `Offers`。

## 五、验证命令与适用范围

```bash
# Linux / macOS（Robolectric SDK 37 需 JDK 21+）
./gradlew :android-runtime:testDebugUnitTest --no-daemon
```

```powershell
# Windows PowerShell
.\gradlew.bat :android-runtime:testDebugUnitTest --no-daemon
```

`MailboxContractTest`、`MailboxConvenienceContractTest`、`MailboxHandleItemContractTest`、`MailboxOffersEquivalenceTest` 与 `MailboxBackgroundProducerExampleTest` 覆盖全部并发、背压、节点复用、取消与故障隔离契约。上述测试运行于宿主 JVM，真机 ART 性能与帧 pacing 需结合目标设备验证。
