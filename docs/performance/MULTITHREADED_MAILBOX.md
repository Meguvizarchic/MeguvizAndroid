# BoundedMailbox 多线程生产者用法（快捷入口）

> 本页内容已合并至主文档 **[MAILBOX_API.md](MAILBOX_API.md)**（涵盖完整提交入口、`tryOffer*` / `Offers.submitWithoutHandles()` 零分配快路径、并发契约、线程边界与常见误区对照）。

## 核心要点速记

- **邮箱即交接点**：`BoundedMailbox` 本身是多生产者安全的跨线程交接点，无需在外层再套无界队列或线程池。
- **推荐主线程装配**：使用 `MainThreadDispatcher.shared()` `[main]` 与默认帧预算驱动 `new BudgetFrameDriver(owner, true)`。
- **并发与线程边界**：
  - 任意线程安全：`offerState` / `offerCommand` / `offerBatch`、`tryOfferState` / `tryOfferCommand` `[main]`、`pendingStateCount()`、`pendingCommandCount()`、`isClosed()`、`WorkHandle.cancel()`。
  - 单生产者线程复用：`BoundedMailbox.Offers`（Kotlin 端用 `offers.submitBatch { ... }`；`[main]` 无句柄批提交用 `offers.submitWithoutHandles()`）。
  - 仅 owner 线程：`newSlot()`、`setPaused(boolean)`、`onClose(Runnable)`、`close()`。
- **清理线程注意**：被替换状态项的 `release` **可能在生产者线程执行**，须线程安全且轻量；被拒收项不调用 `release`，由调用方立即自行释放。

## 可编译示例与运行方式

- 完整示例：`android-runtime/src/test/java/io/github/jichuo1/meguviz/android/runtime/core/MailboxBackgroundProducerExampleTest.java`
- 测试替身：`android-runtime/src/test/java/io/github/jichuo1/meguviz/android/runtime/core/ControlledRuntime.java`

```bash
# Linux / macOS（JDK 21+；完整门禁 verifyHost 需 JDK 25/27）
./gradlew :android-runtime:testDebugUnitTest --no-daemon
```

```powershell
# Windows PowerShell
.\gradlew.bat :android-runtime:testDebugUnitTest --no-daemon
```
