# 窗口 Insets 分发、回调链与会话路径加固

本文件记录 `android-window` 在窗口内边距分发、子容器布局基线、监听器/回调注册竞态、弱引用防泄漏与会话数据结构上的现行实现与验证情况。

## 一、现行实现与加固清单

| 改动 | 位置 | 说明 |
| --- | --- | --- |
| **零迭代 `Observer[]` 写时拷贝快照与末次快照回放** | `InsetsSlot.java` | `dispatchSnapshot` 对 `insets == null` 与空快照早退并缓存 `latestSnapshot`（关闭时清空）；迟到注册的 `observe(callback)` 与 `applyPaddingToOwnedContainer` / `applyMarginsToOwnedContainer` 会立即收到末次快照回放；维护不可变 `volatile Observer[] observerSnapshot = EMPTY_OBSERVERS`（变更时 `observers.toArray(EMPTY_OBSERVERS)`），消除分发期 `ArrayList` 拷贝与 `Iterator` 分配 |
| **子容器布局重载与动态 RTL 重基** | `InsetsSlot.java` | 提供 `applyPaddingToOwnedContainer(View target, int)` / `applyMarginsToOwnedContainer(View target, int)`（按 `(target, property)` 互斥，`LocalLayout.close()` 自动还原基线并清空 `target`）；运行期 LTR↔RTL 动态切换时，对非相对基线在写入相对边距后翻转物理基线并重新计算（关闭时同样按当前方向还原），避免误判为外部修改；`animation` 释放先置空 `animation = null` |
| **扁平化边值打包、`systemOverlays()` 与 `combined(int)` 零中间分配** | `InsetsSnapshot.java`、`InsetsValue.java` | `SUPPORTED_TYPES` 纳入 `WindowInsetsCompat.Type.systemOverlays()`，全部 9 种类型边值打包存入 `long[]`（每类型 2 个 `long`），可见性存入 `int` 位掩码；`combined(int typeMask)` 直接按位解包求边值极值，**不分配任何中间 `InsetsValue`**，全零直接返回 `InsetsValue.ZERO`；`types()` 仅在首次访问时惰性物化并缓存；`InsetsValue.plus`（`Math.addExact` 溢出检查）与 `max` 对零值/支配值短路复用 |
| **`WeakReference` 回调链防泄漏** | `WindowCallbackLease.java` | 全局 `CHAINS` 链节点以 `WeakReference<Window.Callback>` 持有 `installed`/`previous`，打破 `Window`/`Activity` 强引用泄漏环；仅当 `window.getCallback() == installed` 时还原并自动跳过已关闭中间租约，防止误覆写后继组件 |
| **会话/视图作用域时序加固与配置联动** | `WindowSession.java`、`ViewScope.java`、`LifecycleAdapters.java` | `WindowSession.open(Window, Context, Permission)` 默认取 `context.getPackageName()` 命名空间；复用 `MainThreadDispatcher.shared()` 并按需懒建 `BudgetFrameDriver` 驱动的 `FrameScheduler`；`views` 采用 `IdentityHashMap<View, ViewScope>` + `singleView` 单视图快路径；`WindowSession` 与 `ViewScope` 均在构造期优先注册内部 `observeActive`，确保先同步全部子 `ViewScope`、`WindowFrameChannel` 与邮箱状态再派发外部 `observeActive`；window attach 时同步刷新子 `ViewScope` 配置，`LifecycleAdapters.openWindow`/`bindWindow` 自动探测 `OnConfigurationChangedProvider` 转发配置变化；`ViewScope.openMailbox` 自动传入 `session.lifecycle()` 作为父域门控，并通过 `setOwnerCloseListener` 挂接内部回收，让公开 `onClose()` 留给外部调用方使用 |
| **注册回滚统一顺序与 VTO 合并清理** | `InsetsSlot` / `ObserverRegistration` / `WindowCallbackLease` | 统一遵循注册失败立即回滚原则，防止并发 `requestClose()` 或异常留下残留 listener、callback 或全局表项；`ObserverRegistration.onPreDraw` 关闭时除释放旧 `ObserverLease` 外，还会尝试从当前存活的 `view.getViewTreeObserver()` 移除监听，覆盖浮动 VTO 合并后的卸载路径 |
| **Kotlin 扩展快路径、API 37 常量与 R8 保护** | `PlatformExtensions.kt`、`ViewExtensions.kt`、`consumer-rules.pro` | 提供零装箱 `Int/Float.toPx`（含有限值、正有限 `density`、溢出检查与 `-0.0f` 规范化，`spToPx` 同步校验）、`AndroidVersion.CINNAMON_BUN` / `API_37` / `@JvmStatic isAtLeastApi37()` 与 `@JvmStatic isAtLeastFull(major, minor)`；`PackageManagerApi33` 隔离 API 33 标志位并由 `android-window/consumer-rules.pro` 防止 R8 内联至低版本路径；`View.updateMargins`/`setMargins` 自动清除 AOSP 相对边距（`marginStart`/`marginEnd = Int.MIN_VALUE`）并在无变化时跳过 `layoutParams` 写入避免多余 `requestLayout()`；`TextView.textColor` 非状态色无变化短路 |

## 二、语义与读写权衡

- **快照一致性与热路径建议**：`Observer[]` 保证单次分发内观察者数组不可变且零迭代器分配；消费 `InsetsSnapshot` 时请优先调用 `combined(typeMask)`，避免无谓触发 `types()` 全量物化 9 个对象。
- **读写权衡**：热路径 `dispatchSnapshot` 与 `combined(typeMask)` 避免迭代器与中间对象分配；写路径 `observe()` / `close()` 在观察者增删时重建数组（O(n)），适用于典型个位数观察者场景，不建议在每帧回调内高频反复注册/注销观察者。
- **空值注解（`1.2.3`）**：`android-window` 与 `android-lifecycle` 全部公开参数与返回值已补齐 `@NonNull`（复用已有 `androidx.annotation:annotation:1.10.0`，零额外传递依赖），消除 Kotlin 调用侧平台类型 `T!`。

## 三、验证与适用范围

```bash
# Linux / macOS — 模块单测与 Lint（JDK 21+）
./gradlew :android-window:testDebugUnitTest :android-window:lintDebug --no-daemon

# Linux / macOS — 完整宿主门禁（JDK 25/27）
./gradlew verifyHost --console=plain --no-daemon
```

```powershell
# Windows PowerShell — 完整宿主门禁（JDK 25/27）
pwsh -File scripts/run-gradle.ps1 verifyHost
```

- 宿主门禁清单（`verification/required-host-tests.json`）当前覆盖 `:android-window` **144 项**与 `:android-runtime` **148 项**测试用例，`WindowPlatformTest`、`WindowModelsTest`、`InsetsSlotDynamicRtlTest`、`WindowOrderingContractTest` 与 `ExtensionsGoldenTest` 覆盖了 `types()` 9 类顺序（含 `systemOverlays()`）、`combined()` 零分配/max 语义、末次快照回放、动态 RTL 重基与还原、`WindowSession`/`ViewScope` 激活态派发顺序、子视图 `InsetsSlot` 互斥与回收、`ViewScope` 父域门控与公开 `onClose()` 留给调用方使用、VTO 合并清理、`WindowCallbackLease` 弱引用与后继保护、`WindowFrameChannel.isClosed/onClose` 及 Kotlin 扩展（含 API 37 常量与数值校验）契约。
- `api/android-window.txt` 与 `api/android-runtime.txt` 均纳入已发布 `1.1.0`/`1.2.0` ABI 超集校验。
- 上述测试运行于宿主 JVM（Robolectric），IME 动画与真机帧分发表现须通过设备矩阵测试确认。
