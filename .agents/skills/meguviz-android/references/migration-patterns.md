# MeguvizAndroid 迁移对照与排障

本文档提供存量 Android 代码迁移到 `MeguvizAndroid`（Central `1.2.0` 与源码 `main` 下一版本预备）的前后写法对照、高频反模式与推荐快路径、生命周期与所有权规则、常见错误排查及可逆回退方案。标注 **`[main]`** 的 API 仅在当前源码 `main`（下一发布版预备）可用，Central `1.2.0` 消费方请使用对应 `1.2.0` 写法。

## 1. 存量代码迁移范式

### 1.1 Activity 手工生命周期管理 -> `LifecycleAdapters.openWindow`

**迁移前**：Activity 自行维护布尔标志与待注销列表，在 `onStart`/`onStop`/`onDestroy` 手工转发并容易遗漏。

```java
// 迁移前：手工维护监听器集合，异常或分支返回容易漏释放
private final List<AutoCloseable> owned = new ArrayList<>();
@Override protected void onDestroy() {
    for (AutoCloseable c : owned) { /* 逐个关闭 */ }
    super.onDestroy();
}
```

**迁移后**（AndroidX `ComponentActivity` / `AppCompatActivity`）：

```java
WindowSession session;

@Override protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    setContentView(R.layout.activity_main);
    session = LifecycleAdapters.openWindow(this, WindowSession.Permission.OWN_WINDOW);
    ViewScope rootScope = session.scope(findViewById(R.id.root));
    // 由 session 或 rootScope 托管注册项，随生命周期自动注销
    rootScope.own(ObserverRegistration.onPreDraw(rootScope, this::onPreDrawTick));
}
```

> 若宿主是原生 `android.app.Activity`（未实现 `LifecycleOwner`），参考 `samples/plain/src/main/java/io/github/jichuo1/meguviz/samples/plain/PlainActivity.java` 在 `onCreate` 调用 `WindowSession.open(...)`，在 `onStart`/`onStop`/`onDestroy` 转发 `setStarted(true/false)` 与 `close()`，或交由 `ManualWindowOwner` 管理。

### 1.2 Fragment View 泄漏 -> `LifecycleAdapters.bindFragmentView`

**迁移前**：把 View 相关观察者或异步请求绑定到 `Fragment` 本身，在 ViewPager / 回退栈场景下 View 已销毁而回调仍尝试访问。

**迁移后**：绑定到 `Fragment` 的 `viewLifecycleOwner`，并在 `onDestroyView` 置空引用：

```java
private ViewScope viewScope;

@Override public void onViewCreated(View view, Bundle savedInstanceState) {
    WindowSession activitySession = requireHostSession();
    viewScope = activitySession.scope(view);
    LifecycleAdapters.bindFragmentView(this, viewScope);
}

@Override public void onDestroyView() {
    viewScope = null;
    super.onDestroyView();
}
```

### 1.3 Dialog 或局部浮窗 -> 独立 `WindowSession`

每个 `Dialog` 拥有独立 `Window`，应开启独立 `WindowSession` 并在 `onDismiss` 关闭，不与 Activity 会话混用：

```java
WindowSession dialogSession = WindowSession.open(
        dialog.getWindow(), dialog.getContext(),
        getPackageName() + ":dialog", WindowSession.Permission.OWN_WINDOW);
ManualWindowOwner owner = new ManualWindowOwner(dialogSession);
owner.onStart();
dialog.setOnDismissListener(d -> owner.onDismiss());
```

### 1.4 异步回调错位与无界 `Handler.post` -> `ViewScope.rebind` + `BoundedMailbox`

**迁移前**：后台线程每次收到数据就 `mainHandler.post(() -> textView.setText(...))`，列表滚动复用或快速切换后旧结果覆盖新内容，且高频投递堆积消息队列。

**迁移后**：用 `ViewScope.rebind()` 使旧 `BindingLease` 失效，跨线程通过 `BoundedMailbox` 合并同一 `Slot` 的状态。注意后台 lambda **必须捕获局部 `final BindingLease`**，切勿捕获可变的成员字段：

```java
// 主线程初始化（如 ViewHolder 构造或首次绑定）
ViewScope rowScope = session.scope(itemView);
BoundedMailbox mailbox = rowScope.openMailbox(16, 32, 8);
BoundedMailbox.Slot titleSlot = mailbox.newSlot();

// 列表项重绑（rebind 后新建局部 final lease 并捕获）
void bindItem(ItemData item) {
    rowScope.rebind();
    final BindingLease lease = rowScope.binding(ResourceState.ALL);
    final WorkToken token = lease.token();
    executor.execute(() -> {
        String rendered = formatHeavy(item);
        // Central 1.2.0 通用写法（需要 handle 取消时）：
        BoundedMailbox.Submission sub = mailbox.offerState(titleSlot, token, () ->
                rowScope.commit(lease, () ->
                        ((TextView) rowScope.view()).setText(rendered)));
        if (!sub.accepted()) {
            // 若携带了原生句柄等需手动释放的对象，此处立即释放
        }

        // [main] 不需要 WorkHandle 时使用无句柄 0 分配快路径：
        // BoundedMailbox.Admission adm = mailbox.tryOfferState(titleSlot, token, () ->
        //         rowScope.commit(lease, () -> ((TextView) rowScope.view()).setText(rendered)));
        // if (adm != BoundedMailbox.Admission.ACCEPTED && adm != BoundedMailbox.Admission.REPLACED) { ... }
    });
}
```

对于需要一次提交多条状态或命令的场景，优先复用生产者线程持有的 `BoundedMailbox.Offers`：Central `1.2.0` 调用 `offers.submit()`（Kotlin 可配合 `offers.submitBatch { ... }`）；`[main]` 若不需逐条 `WorkHandle`，直接调用 `offers.submitWithoutHandles()` 复用内部节点。

### 1.5 `WindowInsets` 与 `Window.Callback` 冲突 -> `InsetsSlot` 与 `WindowCallbackLease`

**迁移前**：直接调 `ViewCompat.setOnApplyWindowInsetsListener` 会静默顶掉原有监听；多处累加 padding 导致界面偏移；或全屏蒙层内手写 `WeakReference<View>` 把 insets 写到子卡片。

**迁移后**：

```java
InsetsSlot insetsSlot = InsetsSlot.claimExclusive(rootScope);
InsetsSlot.LocalLayout paddingLease = insetsSlot.applyPaddingToOwnedContainer(
        WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.ime());

// [main] 若要在全屏蒙层 rootScope 收 insets，但仅对内部子卡片应用 margin（省去手工 WeakReference 与基线维护）：
// InsetsSlot.LocalLayout cardMargin = insetsSlot.applyMarginsToOwnedContainer(
//         cardView, WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.ime());

// 如宿主修改了基础 padding/margin，通知基线重设避免重复叠加：
// paddingLease.rebaseBaseline();
// 如需把该 View 交还外部框架自行监听：
// insetsSlot.handOffToExternalOwner();
```

需要包装 `Window.Callback` 时使用 `WindowCallbackLease.install(session, previous -> new MyCallback(previous))`，内部链采用 `WeakReference` 防止反向持有 Activity/PhoneWindow，关闭时仅在当前回调仍为本租约安装实例时才还原（并自动跳过中间已关闭租约），不会误覆写后继组件。

### 1.6 动态 APK 资源加载 -> `ScopedResourceLoader`

**迁移前**：主线程直接解析 APK 并 `Resources.addLoaders`，未追踪配置/主题失效或旧 `ResourcesProvider` 未关闭。

**迁移后**（API 30+ 生效，API 27–29 安全返回 `UNSUPPORTED`）：

```java
ScopedResourceLoader.OpenResult openResult =
        ScopedResourceLoader.open(session.resources(), getResources());
if (openResult.status == ScopedResourceLoader.Status.OPENED) {
    ScopedResourceLoader loader = openResult.loader;
    // 在后台线程解析 APK，再回主线程安装
    executor.execute(() -> {
        try (ParcelFileDescriptor pfd = openApkPfd()) {
            ScopedResourceLoader.PreparedApk prepared = loader.prepareApk(pfd);
            mainHandler.post(() -> {
                try {
                    loader.putPrepared("plugin-theme", prepared);
                } catch (RuntimeException ignored) {
                    prepared.close(); // 若未成功交接（如 loader 已关闭），由调用方释放
                }
            });
        } catch (IOException ignored) { }
    });
}
```

### 1.7 API 37.2 内存预算观察 -> 后台 `HandlerThread` + `snapshot()`

```java
// 推荐在专用后台 HandlerThread 上注册，避免回收期阻塞主线程导致 ANR
final AtomicReference<MemoryBudgetObserver> observerRef = new AtomicReference<>();
MemoryBudgetObserver observer = MemoryBudgetObserver.observeProcess(
        context, bgHandlerThread.getLooper(), budgetBytes -> {
            // 回调参数 budgetBytes 是触发阈值，而非当前内存用量！
            MemoryBudgetObserver active = observerRef.get();
            if (active == null) return;
            // 在同一 Looper 线程调用 snapshot() 读取真实用量：
            MemoryBudgetObserver.Snapshot snap = active.snapshot();
            long usage = snap.processUsageBytes;
            // 若需操作主线程 UI/图形资源，经 MainThreadDispatcher.shared().post(...) 切回主线程
        });
observerRef.set(observer);
// [main] 若应用在 Manifest <application><memory-budget> 声明了包级预算，改用/补充 observePackage(...)
// 销毁时务必回到 bgHandlerThread 的 Looper 线程关闭（API < 37.2 时 observer 为 null）：
// MemoryBudgetObserver active = observerRef.getAndSet(null);
// if (active != null) new Handler(bgHandlerThread.getLooper()).post(active::close);
```

## 2. 高频反模式 vs 推荐快路径对照

| 反模式（常见笨拙写法） | 隐患 / 额外开销 | 推荐快路径写法 |
| --- | --- | --- |
| **`WeakHashMap<View, Binding>` 存宿主绑定**（头号红线） | `Binding` 强引 `View`/`ViewScope` 形成反向强引用环，`WeakHashMap` 永不回收，Activity 泄漏 | 用 `ViewScope.own(...)` / `ownBinding(...)` / `WindowSession.own(...)` 随生命周期释放 |
| 多处 `new MainThreadDispatcher()` | 每个实例新建 `Handler(Looper.getMainLooper())` | `MainThreadDispatcher.shared()` **`[main]`** |
| 高频后台逐条调 `offerState`/`offerCommand` | 每次独立加锁并分配 `Submission` + `WorkHandle` | 无需 `WorkHandle` 时改用 `tryOfferState`/`tryOfferCommand` 或 `Offers.submitWithoutHandles()` **`[main]`**；`1.2.0` 复用 `Offers.submit()` |
| 帧回调内调 `tick.deadlineNanos()` / `tick.workBudgetNanos(...)` | 每次返回装箱 `Long`（16 B/帧） | `tick.hasDeadline()` + `tick.deadlineNanosOr(fb)` / `tick.workBudgetNanosOr(now, reserve, fb)` **`[main]`** |
| 遍历 `insetsSnapshot.types()` 自行取最大边值 | 首次触发物化 9 个 `TypeInsets` + `InsetsValue` | `insetsSnapshot.combined(typeMask)`（直接按位解包，全零复用 `InsetsValue.ZERO`） |
| 列表 `rebind()` 在后台 lambda 捕获可变字段 `this.currentLease` | 重绑后后台闭包可能读到新租约或竞态混乱 | 在 `bindItem` 内创建并捕获局部 `final BindingLease lease` |
| 直接调 `context.getTheme().applyStyle(...)` | 绕过 `ResourceScope`，主题派生缓存不会自动失效 | 优先调 `resourceScope.applyStyle(id, force)`（自动失效）；若无法绕开，必须紧跟 `resourceScope.invalidateTheme()` |
| `MemoryBudgetObserver` 绑主线程 Looper 且把回调入参当用量 | 回收期易致主线程 ANR；`budgetBytes` 恒等于阈值导致分级逻辑失灵 | 传后台 `HandlerThread` Looper，并在回调内读 `snapshot().processUsageBytes`（或 `packageUsageBytes`） |
| Kotlin 写 `(16 as Number).toPx(ctx)` 或直读 `Build.VERSION.SDK_INT_FULL` | 装箱 `Integer`；API `< 36` 触发 `NoSuchFieldError` | `16.toPx(ctx)` / `16f.toPx(res)` 与 `AndroidVersion.isAtLeastFull(37, 2)` **`[main]`** |

## 3. 生命周期、线程与所有权规则汇总

| 组件 / 操作 | 允许线程 | 关键生命周期与所有权规则 |
| --- | --- | --- |
| `WindowSession` / `ViewScope` | 仅 owner（主）线程（`requestClose()` 线程安全） | 一个 `Window` 至多一个 `OWN_WINDOW`；宿主与子模块优先用 `OBSERVE` 或 `APPLY_LOCAL` |
| `LifecycleScope` / `BindingLease` | 仅 owner 线程（`requestClose()` / `admissionClosed()` 线程安全） | `rebind()` 使 `BINDING` 代次递增；View detach 使 `ATTACH` 代次递增；两者均导致旧 `WorkToken` 变为 `STALE`；`[main]` 支持 `observeActive` 监听活跃翻转与 `onClose` 挂载所有者清理 |
| `BoundedMailbox.offer*` / `tryOffer*` / `Offers` | 任意线程（单个 `Offers` 限创建它的生产者线程） | 多生产者安全；被替换、取消、邮箱关闭时 `release` 必执行恰好一次（可能在生产者线程执行，须线程安全且轻量）；被拒绝时**不执行** `release` |
| `BoundedMailbox.pending*Count` / `isClosed` | **任意线程（线程安全）** | 内部持锁读取当前待决数量与关闭状态，不调用 `checkOwner()` |
| `BoundedMailbox.newSlot` / `setPaused` / `onClose` / `close` | 仅 owner 线程 | `setPaused(true)` 保留已入队最新状态，丢弃新增与在途命令为 `INACTIVE` |
| `ResourceScope` / `ResourceState` | 仅 owner 线程 | `ResourceScope.applyStyle` **自动**调用 `invalidateTheme()`；仅直接改 `Context.getTheme()` 时需显式调 `invalidateTheme()`；不同命名空间互不混用 |
| `MemoryBudgetObserver` | `observe*` 任意线程；`snapshot()` / `close()` 限注册 `Looper` 线程 | 低于 API 37.2 返回 `null`；回调入参为 `budgetBytes` 阈值，真实用量从 `snapshot()` 读取 |
| `ScopedResourceLoader` | `prepareApk` 与 `PreparedApk.close` 任意线程，其余仅主线程 | `putPrepared` 前发生异常或关闭，由调用方负责 `PreparedApk.close()` |

## 4. 高频错误与排障对照表

| 异常 / 现象 | 常见原因 | 解决方案 |
| --- | --- | --- |
| `IllegalStateException: Window already has an owner` | 对同一个 `Window` 打开了第二个 `Permission.OWN_WINDOW` 会话 | 保持页面唯一 `OWN_WINDOW` 会话，或子组件改用 `OBSERVE` / `APPLY_LOCAL` |
| `IllegalStateException: Activity destroyed` | 在 Activity 已销毁后调用 `LifecycleAdapters.openWindow` | 移至 `onCreate` 等存活阶段调用 |
| `IllegalStateException: Operation requires the owner thread` | 在子线程调用了 `WindowSession`/`ViewScope`/`newSlot`/`commit` | 仅在子线程调用 `BoundedMailbox.offer*`/`tryOffer*`/`Offers`/`pending*Count`/`isClosed`/`requestClose()`/`prepareApk`，其余操作留在主线程 |
| `IllegalStateException: Use the observer Looper` | 在非注册 `Looper` 线程调用 `MemoryBudgetObserver.snapshot()` 或 `close()` | 将 `snapshot()` 与 `close()` 派发回注册时传入的 `Looper`（如 `Handler(bgLooper).post(observer::close)`） |
| Kotlin 编译报错 `Module was compiled with an incompatible version of Kotlin` | Kotlin 编译器版本低于依赖产物的元数据兼容下限 | Central `1.2.0`（`mv=2.4.0`）需 Kotlin `2.3+`；当前 `main`（`mv=2.5.0`）需 Kotlin `2.4+`（推荐 `2.5.0`） |
| `IllegalStateException: Insets listener slot already owned` | 对同一个 View 重复调用 `InsetsSlot.claimExclusive` | 复用已有 `InsetsSlot`，或前任所有者先调用 `handOffToExternalOwner()` |
| `BoundedMailbox` 提交后资源泄漏 | `offerState`/`offerCommand`/`tryOffer*` 拒收（`REJECTED_CAPACITY` / `REJECTED_CLOSED` / `UNSUPPORTED`）后未清理自持资源 | 检查 `submission.accepted()`（或 `admission == ACCEPTED \|\| admission == REPLACED`），拒收时调用方立即释放资源 |
| `ScopedResourceLoader.OpenFailure` | API 30+ 附着或清理阶段异常，抛出含 `recovery` 的异常 | 对 `failure.recovery` 重试 `close()` 直到成功 |

## 5. 安全回退方案

1. **按页面/组件局部回退**：将目标页面从 `OWN_WINDOW` 降级为不接入或移除 `WindowSession` 成员变量即可恢复原生生命周期调用；`InsetsSlot` 通过 `close()` 或 `handOffToExternalOwner()` 自动还原监听槽位（`LocalLayout` 关闭时恢复接管前的 padding/margin 基线）。
2. **版本回退**：若已升级至 `1.2.0` 但因特殊依赖冲突需临时回退到已发布的 `1.1.0`（带 Kotlin `2.2` 元数据），去掉 `meguviz-bom:1.2.0` 约束并在 Gradle 中对四个模块显式声明 `1.1.0`；注意 `1.1.0` 不含 `1.2.0` 的 `BoundedMailbox` 共享唤醒停摆修复与关闭加固，不建议长期停留。
