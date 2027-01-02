<div align="center">
<img src="docs/brand/MeguvizAndroid.svg" width="96" height="96" alt="MeguvizAndroid">

# MeguvizAndroid

**Android 窗口、生命周期、资源与任务调度基础库**

[Maven Central](https://central.sonatype.com/artifact/io.github.jichuo1.meguviz/meguviz-android-window) · [AI 接入与迁移技能](.agents/skills/meguviz-android/SKILL.md) · [示例](samples) · [快路径与基准](docs/performance/RUNTIME_FAST_PATHS.md) · [许可证](LICENSE)

</div>

MeguvizAndroid 为窗口和 View 提供明确的生命周期及资源作用域，可将监听、资源更新与帧任务绑定到具体所有者，并在窗口关闭或 View 重新绑定时释放旧工作。

## 快速开始

在 Gradle 仓库配置中启用 `google()` 与 `mavenCentral()`（全系列仅使用 Maven Central，无 JitPack）。Android 工程需使用 `compileSdk 37` 或更新版本，`minSdk 27`，Java 字节码目标维持 Java 17。

> **版本基线**：当前仓库版本为 **`1.2.3`**（Gradle `9.9.4`、AGP `9.5.3`、Kotlin `2.5.0`，Kotlin 消费方需 `2.4+`；`android-runtime`、`android-resources-loader`、`android-lifecycle` 保持纯 Java 零直接 `kotlin-stdlib` 依赖，仅含 Kotlin 扩展的 `android-window` 显式声明 `kotlin-stdlib:2.5.0`，四模块均随 AAR 内置 R8 规则）。在 `1.2.3` 上线前，Maven Central 已发布基线为 **`1.2.0`**（由家族 BOM `io.github.jichuo1.meguviz:meguviz-bom:1.2.0` 统一管理，Kotlin 消费方需 `2.3+`）；`1.2.3` 相对 `1.2.0` 的增量 API 明细见 [开发状态](docs/DEVELOPMENT_STATUS.md)。

```kotlin
dependencies {
    implementation("io.github.jichuo1.meguviz:meguviz-android-lifecycle:1.2.3")
    // 若通过 Maven Central 当前已发布的 1.2.0 家族 BOM 接入：
    // implementation(platform("io.github.jichuo1.meguviz:meguviz-bom:1.2.0"))
    // implementation("io.github.jichuo1.meguviz:meguviz-android-lifecycle")
}
```

```java
import io.github.jichuo1.meguviz.android.lifecycle.LifecycleAdapters;
import io.github.jichuo1.meguviz.android.window.WindowSession;

// 在 ComponentActivity 或 AppCompatActivity 的 onCreate 中调用。
WindowSession session = LifecycleAdapters.openWindow(
        this, WindowSession.Permission.OWN_WINDOW);
```

会话跟随 Activity 启停并在销毁时自动关闭；宿主实现 `OnConfigurationChangedProvider` 时，`openWindow` 与 `bindWindow` 还会自动把配置变化转发到 `session.refreshConfiguration()`。请始终在主线程打开和管理会话。同一窗口同时只允许一个 `OWN_WINDOW` 会话；使用原生 Android `Activity`（未实现 `LifecycleOwner`）时，可直接调用 `LifecycleAdapters.openActivityWindow(this, Permission.OWN_WINDOW)` / `bindActivityWindow(this, session)`（API 29+ 走局部注册，API 27–28 按实例过滤），或参考 [PlainActivity.java](samples/plain/src/main/java/io/github/jichuo1/meguviz/samples/plain/PlainActivity.java) 使用 `WindowSession.open(getWindow(), this, permission)` 与 `ManualWindowOwner` 管理会话。

## 场景速查表

| 使用场景 | 默认入口 | 所需模块 |
| --- | --- | --- |
| `ComponentActivity` / `AppCompatActivity` 窗口会话 | `LifecycleAdapters.openWindow(this, Permission.OWN_WINDOW)`（自动同步启停、销毁与配置变化） | `meguviz-android-lifecycle` |
| 原生裸 `Activity`（非 AndroidX）窗口会话 | `LifecycleAdapters.openActivityWindow(this, Permission.OWN_WINDOW)` / `bindActivityWindow(this, session)` | `meguviz-android-lifecycle` |
| Fragment 视图绑定（防回退栈泄漏） | `LifecycleAdapters.bindFragmentView(this, session.scope(view))` | `meguviz-android-lifecycle` |
| `Dialog` / `PopupWindow` 手动窗口管理 | `WindowSession.open(window, context, Permission.OWN_WINDOW)` + `ManualWindowOwner` | `meguviz-android-lifecycle`（或仅 `window` 手动转发） |
| `RecyclerView` 异步绑定防错位 | `ViewScope.rebind()` + `binding()` / `binding(ResourceState.ALL)` + `openMailbox(...)` | `meguviz-android-window` |
| 后台高频状态与命令投递 | `BoundedMailbox.tryOfferState` / `tryOfferCommand` / `Offers.submitWithoutHandles()`（需要取消句柄时用 `offer*` / `Offers.submit()`） | `meguviz-android-runtime` |
| 独占窗口 Insets 与子容器边距/内边距 | `InsetsSlot.claimExclusive(scope)` + `applyPaddingToOwnedContainer([target,] mask)` / `applyMarginsToOwnedContainer([target,] mask)` | `meguviz-android-window` |
| 包装 `Window.Callback`（不覆写后继组件） | `WindowCallbackLease.install(session, prev -> ...)` | `meguviz-android-window` |
| 主线程分发器复用与即时派发 | `MainThreadDispatcher.shared()` + `dispatch(Runnable)` | `meguviz-android-runtime` |
| 资源派生缓存按压力缩容/清空 | `ResourceState.trimCache(maxEntries)` / `clearCache()` | `meguviz-android-runtime` |
| API 30+ 动态加载外部 APK 资源 | `ScopedResourceLoader.open(scope, res)` + 后台 `prepareApk` | `meguviz-android-resources-loader` |
| API 37.2 进程/包级内存预算观察 | `MemoryBudgetObserver.observeAuto(context, cb)` / `observeProcess` / `observePackage` | `meguviz-android-runtime` |
| API 36+ / API 37 版本安全探测 | `AndroidVersion.CINNAMON_BUN` / `API_37` / `isAtLeastApi37()` / `isAtLeastFull(37, 2)` | `meguviz-android-window` |

## 常见误区与推荐写法

| 场景 | 不推荐写法 | 推荐写法 | 说明 |
| --- | --- | --- | --- |
| **宿主绑定存储** | 用 `WeakHashMap<View, Binding>` 缓存绑定对象，而 `Binding` 又强引用 `View`（或 `ViewScope`/`Context`） | 挂在 `ViewScope.own(...)` / `ownBinding(...)` / `WindowSession.own(...)` 随生命周期释放 | 避免反向强引用环导致的 Activity/View 泄漏 |
| **主线程分发器** | 每处 `new MainThreadDispatcher()` 反复新建 `Handler` | `MainThreadDispatcher.shared()` 与 `dispatch(Runnable)` | 进程内共享主线程 `Handler`，主线程调用 `dispatch` 直接内联执行 |
| **高频后台入队** | 循环逐条调 `offerState`/`offerCommand` 却丢弃返回的 `WorkHandle` | 无需逐条取消时用 `tryOfferState`/`tryOfferCommand` 或复用 `Offers` + `submitWithoutHandles()` | 省去冗余句柄与包装分配，单锁批提交并在峰值后自动回缩缓冲 |
| **帧调度与截止时间** | 每帧调装箱访问器 `tick.deadlineNanos()` / `tick.workBudgetNanos(...)` | `tick.hasDeadline()` + `tick.deadlineNanosOr(fallback)` / `tick.workBudgetNanosOr(now, reserve, fallback)` | 直接走原语 `long` 避免装箱；`FrameScheduler` 在配额或预算截断后下一帧优先续跑首个延后通道，`BudgetFrameDriver`/`ChoreographerDriver` 对主 `Looper` 复用单一 VSync 槽并在非主 `Looper` 空闲后及时回收 |
| **读取与应用 WindowInsets** | 遍历 `snapshot.types()` 自行汇总，或在 `observe` 里手写 `WeakReference<View>` 维护子容器基线 | `snapshot.combined(typeMask)` 与 `slot.applyMarginsToOwnedContainer(target, mask)` / `applyPaddingToOwnedContainer` | 直接按位汇总免中间对象；迟到注册自动回放末次快照；运行期动态切换 LTR/RTL 时自动翻转基线重基并在关闭时还原 |
| **监听窗口与视图激活态** | 在多个回调中手工拼接 `started`/`visible`/`attached` 标志 | `session.lifecycle().observeActive(...)` 与 `viewScope.lifecycle().observeActive(...)` | `WindowSession` 与 `ViewScope` 先同步全部子视图、帧通道与邮箱状态，再派发外部 `observeActive`，避免观察者读到不一致的中间状态 |
| **Kotlin dp 转像素与版本判断** | `(16 as Number).toPx(ctx)` 或裸读 `Build.VERSION.SDK_INT_FULL` | `16.toPx(ctx)` / `16f.toPx(res)` 与 `AndroidVersion.isAtLeastApi37()` / `isAtLeastFull(37, 2)` | 原始类型无装箱并校验有限值与正密度；API `< 36` 安全隔离，避免 `NoSuchFieldError` |
| **API 37.2 内存预算回调** | 绑主线程 `Looper` 且把回调 `long` 参数当作当前用量 | 直接调用 2 参 `observeAuto`/`observeProcess`/`observePackage(context, cb)`，回调内读 `observer.snapshot()` | 回调入参为平台阈值 `budgetBytes` 而非当前用量；同域同 Looper 订阅共享单点平台监听并扇出，共享后台守护线程在最后一位订阅者关闭时安全退出，`close()` 支持任意线程调用 |
| **主题变更与低内存缓存释放** | 直接调 `context.getTheme().applyStyle(...)`，或在列表 `rebind()` 的后台闭包中捕获可变成员字段 | 调 `resourceScope.applyStyle(id, force)` 触发主题失效；后台闭包仅捕获局部 `final BindingLease` 并检查接收状态；低内存时调 `resourceState.trimCache(n)` / `clearCache()` | 避免陈旧主题或重绑后旧租约错写；裁剪缓存不推进代次、不作废既有令牌 |

## 按需选择模块

下表制品使用同一 `groupId`：`io.github.jichuo1.meguviz`。四个模块均随 AAR 携带 `consumer-rules.pro`，启用 R8 全量混淆时无需额外补充规则。

| 制品 | 用途 |
| --- | --- |
| `meguviz-android-runtime` | 纯 Java（零 AndroidX、零 `kotlin-stdlib`）：生命周期与资源作用域、有界邮箱、按 `Looper` 共享 VSync 扇出（主 `Looper` 专用槽复用、非主 `Looper` 空闲回收）、公平轮转帧调度、无锁退役注册表与 API 37.2 单点扇出内存预算观察 |
| `meguviz-android-window` | 窗口会话、View 作用域、窗口内边距（含子容器应用、末次快照回放与动态 RTL 重基）、`WindowCallbackLease` 与 Kotlin 扩展 |
| `meguviz-android-lifecycle` | 纯 Java（零直接 `kotlin-stdlib` 依赖）：AndroidX Activity/Dialog/Fragment View 生命周期桥（含配置变化自动转发）与原生裸 `Activity` 适配器 |
| `meguviz-android-resources-loader` | 纯 Java（零 AndroidX、零 `kotlin-stdlib`）：API 30 及以上动态加载外部 APK 资源 |

## 与家族库协作

MeguvizAndroid 可独立运行，不依赖同家族其他库。同一页面组合使用多个库时，各自职责边界如下：
- **窗口与生命周期**：由 MeguvizAndroid 的 `WindowSession` / `ViewScope` 统一托管宿主启停、配置刷新、Insets 与 `Window.Callback`。
- **界面树、绘制与视效**：MeguvizUI 负责声明式原生界面树与属性调度；MeguvizDrawable 负责不可变绘制配方与 `FlightCache`；LumenCoacervationEngine 负责玻璃模糊、折射材质与弹性交互，均通过各自的可选桥接模块接入已有会话。
- **内存治理与关闭顺序**：MeguvizAndroid 提供 API 37.2 `MemoryBudgetObserver` 按域单点扇出，MeguvizDrawable 的 `DrawableMemoryPolicies` 与 Lumen 各自独立响应 `ComponentCallbacks2` 压力信号；每个库仅释放自己持有的槽位与注册项，按任意顺序关闭或销毁页面都不会互相干扰。

## 文档与工具

- [AI 接入与迁移技能](.agents/skills/meguviz-android/SKILL.md)：包含工程盘点、模块选型、[API 与模块速查](.agents/skills/meguviz-android/references/api-and-modules.md)、[存量代码迁移对照与排障](.agents/skills/meguviz-android/references/migration-patterns.md)。
- [样例工程](samples)：涵盖 XML 布局、Fragment View、Dialog 与嵌入式宿主接入。
- [开发状态](docs/DEVELOPMENT_STATUS.md) · [Central 本地构建核验](docs/release/CENTRAL_PREPARATION.md) · [快路径与最新基准总览](docs/performance/RUNTIME_FAST_PATHS.md) · [有界邮箱完整契约](docs/performance/MAILBOX_API.md)
- [GitHub Releases](https://github.com/Meguvizarchic/MeguvizAndroid/releases) 提供已归档的离线 Maven 制品。
- 源码遵循 [AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict)](LICENSE)（`LicenseRef-AGPLNC-3.0-Strict`），第三方依赖见 [许可声明](THIRD_PARTY_NOTICES.md)。

> **可选双协议（Dual License）**：本项目亦可选用 [Apache 2.0-NC License](LICENSE-APACHENC)（`LicenseRef-Apache-2.0-NC`，类 Apache-2.0 宽松协议，排除 Anthropic, PBC）。组合 SPDX 表达式：`LicenseRef-AGPLNC-3.0-Strict OR LicenseRef-Apache-2.0-NC`。使用者可任选其一遵守。
