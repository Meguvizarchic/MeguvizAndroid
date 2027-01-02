# BoundedMailbox 多线程生产者用法（快捷入口）

> 本页内容已合并至主文档 **[MAILBOX_API.md](MAILBOX_API.md)**（涵盖提交入口选型、`tryOffer*` / `Offers.submitWithoutHandles()` 零分配快路径、并发契约、线程边界与常见误用对照）。以下 `MainThreadDispatcher.shared()`、无句柄快路径、7 参 `parentScope` 与 `setOwnerCloseListener` 均包含在 `1.2.3` 中；使用 Maven Central `1.2.0` 时请改用 `new MainThreadDispatcher()`、`offer*` 与 `Offers.submit()`。

## 核心要点速记

- **邮箱即交接点**：`BoundedMailbox` 本身是多生产者安全的跨线程交接点，无需在外层再套无界队列或线程池；关闭后在锁前无锁快速拒收，支持 7 参 `parentScope` 父域门控（`ViewScope.openMailbox` 自动接入 `session.lifecycle()`）与 API 33+ `1 ms` 尾留切片（采用 `[1, 4]` 自适应时钟采样步长，每帧至少放行一条待决命令，避免高频状态更新导致命令饥饿）。
- **推荐主线程装配**：使用 `MainThreadDispatcher.shared()`（支持 `dispatch(Runnable)`）与默认帧预算驱动 `new BudgetFrameDriver(owner, true)`（按 `Looper` 共享 VSync 扇出 Hub，主 `Looper` 复用专用槽，非主 `Looper` 空闲回收）。
- **并发与线程边界**：
  - 任意线程安全：`offerState` / `offerCommand` / `offerBatch`、`tryOfferState` / `tryOfferCommand`、`pendingStateCount()`、`pendingCommandCount()`、`isClosed()`、`WorkHandle.cancel()`。
  - 单生产者线程复用：`BoundedMailbox.Offers`（Kotlin 端用 `offers.submitBatch { ... }`；无句柄批提交用 `offers.submitWithoutHandles()`，数组超 `256` 自动回缩至 `64`）。
  - 仅 owner 线程：`newSlot()`、`setPaused(boolean)`、`onClose(Runnable)`（`ViewScope.openMailbox` 内部走 `setOwnerCloseListener`，公开 `onClose` 留给外部调用方使用）、`close()`。
- **清理线程注意**：被替换状态项的 `release` 可能在生产者线程执行，须线程安全且轻量；被拒收项不调用 `release`，由调用方立即自行释放。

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
