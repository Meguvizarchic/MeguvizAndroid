<div align="center">
<img src="docs/brand/MeguvizAndroid.svg" width="96" height="96" alt="MeguvizAndroid">

# MeguvizAndroid

**Android 窗口、生命周期、资源与任务调度基础库**

[Maven Central](https://central.sonatype.com/artifact/io.github.jichuo1.meguviz/meguviz-android-window) · [AI 接入与迁移技能](.agents/skills/meguviz-android/SKILL.md) · [示例](samples) · [快路径与基准](docs/performance/RUNTIME_FAST_PATHS.md) · [许可证](LICENSE)

</div>

MeguvizAndroid 为窗口和 View 提供明确的生命周期及资源作用域，可将监听、资源更新与帧任务绑定到具体所有者，并在窗口关闭或 View 重新绑定时释放旧工作。

## 快速开始

在 Gradle 仓库配置中启用 `google()` 与 `mavenCentral()`（全系列仅使用 Maven Central，无 JitPack）。Android 工程需使用 `compileSdk 37` 或更新版本，`minSdk 27`，Java 字节码目标维持 Java 17。

> **版本说明**：
> - **当前版本 `1.2.3`（`main`）**：已升级至 Gradle `9.9.4`、AGP `9.5.3`、Kotlin `2.5.0`（`meguviz-android-window` 含 Kotlin `2.5.0` 元数据，Kotlin 消费方需 Kotlin `2.4+`，推荐 `2.5.0`），并在根配置启用 `kotlin.stdlib.default.dependency=false`，使 `android-runtime`、`android-resources-loader` 与 `android-lifecycle` 三个纯 Java 模块自身保持 0 `kotlin-stdlib` 直接依赖（其中 `runtime` 与 `resources-loader` 传递闭包亦零 `kotlin-stdlib`，仅含 Kotlin 扩展的 `android-window` 显式声明 `kotlin-stdlib:2.5.0`）。四个模块均内置 `consumer-rules.pro` 提供 R8 开箱保护，并包含下文标注 **`[1.2.3]`** 的新增 API。纯 Java 消费方无 Kotlin 编译器版本要求。
> - **Maven Central 已发布版本 `1.2.0`**（含家族 BOM `io.github.jichuo1.meguviz:meguviz-bom:1.2.0`）：以 Kotlin `2.4.21` 编译（`meguviz-android-window` 含 Kotlin `2.4.0` 元数据，Kotlin 消费方需 Kotlin `2.3+`）；在 `1.2.3` 上线 Maven Central 前，通过 Maven Central 解析仍使用 `1.2.0` 坐标，不含 `[1.2.3]` 新增 API。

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

会话跟随 Activity 启停并在销毁时自动关闭，请始终在主线程打开和管理会话。同一窗口同时只允许一个 `OWN_WINDOW` 会话；直接使用原生 Android `Activity`（未实现 `LifecycleOwner`）时，在 `1.2.3` 可直接调用 `LifecycleAdapters.openActivityWindow(this, Permission.OWN_WINDOW)` / `bindActivityWindow(this, session)`（API 29+ 走局部 `Activity.registerActivityLifecycleCallbacks`，API 27–28 回退 `Application` 按实例过滤），或参考 [PlainActivity.java](samples/plain/src/main/java/io/github/jichuo1/meguviz/samples/plain/PlainActivity.java) 使用 `WindowSession.open(getWindow(), this, permission)` `[1.2.3]` / `ManualWindowOwner` 管理会话。

## 场景速查表

| 使用场景 | 推荐入口 | 所需模块 |
| --- | --- | --- |
| `ComponentActivity` / `AppCompatActivity` 窗口会话 | `LifecycleAdapters.openWindow(this, Permission.OWN_WINDOW)` | `meguviz-android-lifecycle` |
| 原生裸 `Activity`（非 AndroidX）窗口会话 | `LifecycleAdapters.openActivityWindow(this, Permission.OWN_WINDOW)` / `bindActivityWindow(this, session)` `[1.2.3]`（API 29+ 局部注册） | `meguviz-android-lifecycle` |
| Fragment 视图绑定（防回退栈泄漏） | `LifecycleAdapters.bindFragmentView(this, session.scope(view))` | `meguviz-android-lifecycle` |
| `Dialog` / `PopupWindow` 手动窗口管理 | `WindowSession.open(window, context, Permission.OWN_WINDOW)` `[1.2.3]`（3 参默认取包名命名空间）+ `ManualWindowOwner` | `meguviz-android-lifecycle`（或仅 `window` 手动转发） |
| `RecyclerView` 异步绑定防错位 | `ViewScope.rebind()` + `binding()` `[1.2.3]` / `binding(ResourceState.ALL)` + `openMailbox(...)`（公开 `onClose()` 可直接注册 `[1.2.3]`） | `meguviz-android-window` |
| 后台高频免句柄状态/命令投递 | `BoundedMailbox.tryOfferState` / `tryOfferCommand` / `Offers.submitWithoutHandles()` `[1.2.3]`（Central `1.2.0` 用 `Offers.submit()`） | `meguviz-android-runtime` |
| 独占窗口 Insets 与子容器自动边距/内边距 | `InsetsSlot.claimExclusive(scope)`（迟到订阅自动回放末次快照，`SUPPORTED_TYPES` 含 `systemOverlays()` `[1.2.3]`）+ `applyPaddingToOwnedContainer([target,] mask)` / `applyMarginsToOwnedContainer([target,] mask)` `[1.2.3]` | `meguviz-android-window` |
| 包装 `Window.Callback`（不覆写后继组件） | `WindowCallbackLease.install(session, prev -> ...)` | `meguviz-android-window` |
| 主线程分发器复用与即时派发 | `MainThreadDispatcher.shared()` + `dispatch(Runnable)` `[1.2.3]` | `meguviz-android-runtime` |
| 资源派生缓存按压力缩容/清空 | `ResourceState.trimCache(maxEntries)` / `clearCache()` `[1.2.3]`（不推进代次、不作废既有令牌） | `meguviz-android-runtime` |
| API 30+ 动态加载外部 APK 资源 | `ScopedResourceLoader.open(scope, res)` + 后台 `prepareApk` | `meguviz-android-resources-loader` |
| API 37.2 进程/包级内存预算观察 | `MemoryBudgetObserver.observeProcess/observePackage/observeAuto(context, cb)` `[1.2.3]`（共享后台 `HandlerThread`，任意线程安全 `close()`） | `meguviz-android-runtime` |
| API 36+ / API 37 版本安全探测 | `AndroidVersion.CINNAMON_BUN` / `API_37` / `isAtLeastApi37()` / `isAtLeastFull(37, 2)` `[1.2.3]` | `meguviz-android-window` |

## 常见误区与推荐写法

| 场景 | 不推荐写法 | 推荐写法 | 说明 |
| --- | --- | --- | --- |
| **宿主绑定存储（注意内存泄漏）** | 用 `WeakHashMap<View, Binding>` 缓存绑定对象，但 `Binding` 又强引用 `View`（或 `ViewScope`/`Context`） | 挂在 `ViewScope.own(...)` / `ownBinding(...)` / `WindowSession.own(...)` 随生命周期释放 | 避免 `WeakHashMap` 反向强引用环导致的 Activity/View 泄漏 |
| **主线程分发器** | 每处 `new MainThreadDispatcher()` 反复新建 `Handler` | `MainThreadDispatcher.shared()` 与 `dispatch(Runnable)` `[1.2.3]` | 进程级共享主线程 `Handler`（独立实例构造亦已改为惰性解析 Looper）；主线程调用 `dispatch` 内联执行 |
| **高频后台入队** | 循环逐条调 `offerState`/`offerCommand`（每条加锁并分配 `Submission` + `WorkHandle`） | 不需逐条取消句柄时用 `tryOfferState`/`tryOfferCommand`（无 `release` 稳态 `0 B/offer`）或复用 `Offers` + `submitWithoutHandles()` `[1.2.3]`；Central `1.2.0` 复用 `Offers` + `submit()` | 单锁批提交、关闭态无锁快拒、峰值后自动缩容，稳态宿主实测邮箱分配由 `3,376 B/帧` 压至 `0 B/offer`（仅留基准 lambda + `FrameTick` `816 B/帧`） |
| **帧截止时间与预算** | 每帧调 `tick.deadlineNanos()` / `tick.workBudgetNanos(...)` 触发 `Long` 装箱 | `tick.hasDeadline()` + `tick.deadlineNanosOr(fallback)` / `tick.workBudgetNanosOr(now, reserve, fallback)` `[1.2.3]` | 零 `Long` 装箱，热路径直接走原语 `long`；`FrameScheduler` 与 `BoundedMailbox` 在 API 33+ 已按 `1 ms` 尾留自动切片（且命令不被状态饿死） |
| **读取 WindowInsets** | 遍历 `snapshot.types()` 自行汇总各类型边距 | `snapshot.combined(typeMask)` | 直接按位解包 `long[]`（含 `systemOverlays()` 共 9 类），零中间对象分配（全零复用 `InsetsValue.ZERO`）；迟到注册自动回放末次快照 |
| **全屏蒙层收 Insets 偏移内部卡片** | 在 `InsetsSlot.observe` 里手写 `WeakReference<View>` + 人工维护基线与恢复 | `slot.applyMarginsToOwnedContainer(cardView, mask)` `[1.2.3]` | 复用 `LocalLayout` RTL 转换、基线追踪与关闭自动还原，并自动清空 `target` |
| **Kotlin dp 转像素与版本判断** | `(16 as Number).toPx(ctx)` 或裸读 `Build.VERSION.SDK_INT_FULL` | `16.toPx(ctx)` / `16f.toPx(res)` 与 `AndroidVersion.isAtLeastApi37()` / `isAtLeastFull(37, 2)` `[1.2.3]` | 原始类型零装箱并校验有限值与正密度；API `< 36` 安全隔离，不触发 `NoSuchFieldError` |
| **API 37.2 内存预算回调** | 绑主线程 `Looper.getMainLooper()` 且把回调 `long` 参数当当前用量传给分级器 | 优先用 2 参 `observeAuto`/`observeProcess`/`observePackage(context, cb)` `[1.2.3]`（或传自定义后台 `HandlerThread` Looper），回调内读 `observer.snapshot().processUsageBytes`（或 `packageUsageBytes`） | 回调入参为平台阈值 **`budgetBytes`** 而非用量；2 参重载按需共享后台守护 `HandlerThread`；`close()` 任意线程且死线程安全 |
| **主题变更与异步重绑** | 直接调 `context.getTheme().applyStyle(...)` 漏失效，或在列表 `rebind()` 的后台 lambda 捕获可变字段 `currentLease` | 统一调 `resourceScope.applyStyle(id, force)`（自动失效）；后台 lambda 仅捕获局部 `final BindingLease` 并检查 `!sub.accepted()`；低内存时可调 `resourceState.trimCache(n)` / `clearCache()` `[1.2.3]` | 防止陈旧主题缓存与重绑后陈旧租约错写，低内存裁剪不作废既有令牌 |

## 按需选择模块

下表制品使用同一 `groupId`：`io.github.jichuo1.meguviz`，当前仓库版本已提升至 **`1.2.3`**（Maven Central 已发布稳定基线为 `1.2.0`，支持 `meguviz-bom:1.2.0`）。四个模块均随 AAR 携带 `consumer-rules.pro`，R8 全量混淆模式下开箱可用。

| 制品 | 用途 |
| --- | --- |
| `meguviz-android-runtime` | 纯 Java（零 AndroidX、零 `kotlin-stdlib`）：生命周期与资源作用域（`trimCache`/`clearCache`）、有界任务队列（无句柄 0 分配快路径、无锁快拒、7 参 `parentScope` 门控、高水位缩容）、按 `Looper` 共享 VSync 扇出 Hub、帧调度（API 33+ deadline 切片、`>64` 多字位图）、无锁退役注册表与 API 37.2 内存预算观察 `[1.2.3]` |
| `meguviz-android-window` | 窗口会话（3 参 `open`）、View 作用域（无参 `binding()`、归还公开 `onClose()`）、窗口内边距（子容器重载、末次快照回放、`systemOverlays()`）、`WindowCallbackLease` 与 Kotlin 扩展（`AndroidVersion.CINNAMON_BUN`/`API_37`/`isAtLeastApi37()`） |
| `meguviz-android-lifecycle` | 纯 Java（自身 0 `kotlin-stdlib` 直接依赖）：AndroidX Activity/Dialog/Fragment View 生命周期桥与裸 `Activity` 适配器（`openActivityWindow`/`bindActivityWindow`，API 29+ 局部注册，兼容 SDK 37 非空 `Bundle`） |
| `meguviz-android-resources-loader` | 纯 Java（零 AndroidX、零 `kotlin-stdlib`）：在 API 30 及以上设备动态加载外部 APK 资源（内置 R8 隔离保护规则） |

## 文档与工具

- [AI 接入与迁移技能](.agents/skills/meguviz-android/SKILL.md)：包含工程盘点、模块选型、[API 与模块速查](.agents/skills/meguviz-android/references/api-and-modules.md)、[存量代码迁移对照与排障](.agents/skills/meguviz-android/references/migration-patterns.md)。
- [样例工程](samples)：涵盖 XML 布局、Fragment View、Dialog 与嵌入式宿主接入。
- [开发状态](docs/DEVELOPMENT_STATUS.md) · [Central 本地构建核验](docs/release/CENTRAL_PREPARATION.md) · [快路径与最新基准总览](docs/performance/RUNTIME_FAST_PATHS.md) · [有界邮箱完整契约](docs/performance/MAILBOX_API.md)
- [GitHub Releases](https://github.com/Meguvizarchic/MeguvizAndroid/releases) 提供已归档的离线 Maven 制品。
- 源码遵循 [AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict)](LICENSE)（`LicenseRef-AGPLNC-3.0-Strict`），第三方依赖见 [许可声明](THIRD_PARTY_NOTICES.md)。

> **可选双协议（Dual License）**：本项目亦可选用 [Apache 2.0-NC License](LICENSE-APACHENC)（`LicenseRef-Apache-2.0-NC`，类 Apache-2.0 宽松协议，排除 Anthropic, PBC）。组合 SPDX 表达式：`LicenseRef-AGPLNC-3.0-Strict OR LicenseRef-Apache-2.0-NC`。使用者可任选其一遵守。
