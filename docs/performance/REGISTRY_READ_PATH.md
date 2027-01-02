# RetiringRegistry 读路径：无锁分条租约与 JMM 论证

本文件记录 `RetiringRegistry` 的现行无锁分条读/关架构（Round 1 `86175bb` + Round 2 `replace()` 先校后分加固）、Java 内存模型（JMM）论证及最新宿主 JVM 静默基准数据。

## 一、现行无锁架构

源码：`android-runtime/src/main/java/io/github/jichuo1/meguviz/android/runtime/core/RetiringRegistry.java`

1. **双模式缓存行填充无锁读路径**（`MAX_STRIPES = 16`，消除跨核伪共享）：
   - **单许可快路径（`maxLeases <= 16`）**：为每个并发许可分配一个缓存行填充的 `PermitStripe extends AtomicReference<Slot<?>>`。`tryAcquire()` 使用黄金比例混洗后的线程哈希 `threadHash()` 计算起始条带与互质步长 `probeStep()`（分散连续线程 ID 造成的聚集碰撞），执行 `permit.compareAndSet(null, slot)` + Dekker 读 `slot.retired`；若刚遇退役则立即归还并重读 `owner.current`。
   - **分条计数路径（`maxLeases > 16`）**：将 `maxLeases` 均匀分摊到 16 个填充 `PermitStripe`（每条带 `AtomicIntegerFieldUpdater` 维护 `active`，同样采用 `threadHash()` + 互质 `probeStep()` 探查），每个 `Slot` 配备对应的 16 个填充 `SlotStripe`（最高位 `RETIRED_BIT = Integer.MIN_VALUE` 标志退役）。
2. **单引用双职责、无锁 `Lease.close()` 与 R8 保护**：
   - `Lease` 持有 `volatile AdapterRegistry<T> snapshot`（非 `null` 表示未关闭，`null` 表示已关闭），`snapshot()` 仅做一次 `volatile` 读即返回。
   - `Lease.close()` 不再获取全局 `synchronized (state)` 锁：通过 `AtomicReferenceFieldUpdater` 执行 `SNAPSHOT.compareAndSet(this, current, null)` 幂等线性化关闭，清空 `slot`/`state`/`permit` 强引用，随后在单许可路径执行释放语义 `ownedPermit.lazySet(null)`（免去热路径额外 StoreLoad 栅栏），或在分条路径递减 `SlotStripe` 与 `PermitStripe`。
   - `android-runtime/consumer-rules.pro` 为 `RetiringRegistry$Lease.snapshot`、`PermitStripe.active` 与 `SlotStripe.leases` 提供 `-keepclassmembers,allowshrinking` 规则（允许未引用裁剪、不混淆字段名），保证启用 R8 全量混淆时 `Atomic*FieldUpdater` 反射查找无需额外配置即可正常工作。
3. **写路径先校验后分配（Round 2）**：
   - `replace(replacement, releaseReplacement)` 与 `close()` 仍仅在写路径短暂持 `synchronized (state)` 同步快照表与容量上限，不阻塞活跃读线程；Round 2 将参数空校验、关闭态/重复快照/容量检查全部移至分配 `new Slot<>(...)` 之前，拒收时零无效 `SlotStripe[16]` 分配。

## 二、JMM 正确性论证

- **安全发布**：`RetiringRegistry.Lease` 构造器先写入普通字段 `this.slot`、`this.state`、`this.permit`，最后写入 `volatile this.snapshot = slot.snapshot`。任何线程读到非 `null` 的 `snapshot` 均与构造器建立 happens-before，同时 `AdapterRegistry` 构造后不可变。
- **Dekker 无遗漏退役（单许可路径）**：
  - 读侧：`permit.compareAndSet(null, slot)`（全栅栏）后读 `volatile slot.retired`；
  - 写侧：`retireSlot` 先写 `volatile slot.retired = true`，随后 `slotDrained` 依次读每个 `permit.get()`。
  - 若读侧未看到 `retired == true`，则写侧的 `slotDrained` 必然看到该 `permit` 指向 `slot` 而不提前释放；`Lease.close()` 的 `ownedPermit.lazySet(null)` 保证所有对不可变快照的读取均先于许可释放对后续 `slotDrained` 可见。
- **分条路径退役（`maxLeases > 16`）**：`SlotStripe.retire()` 通过 CAS 置位 `RETIRED_BIT`，之后任何 `tryAcquire()` 看到负值即失败并归还 `PermitStripe`；`slotDrained` 仅当所有 16 条 `stripe.leases == RETIRED_BIT`（零活跃租约且已退役）时返回 `true`。
- **强引用断开**：`Lease.close()` 立即置空 `snapshot`/`slot`/`state`/`permit`；`Retirement.tryRelease()` 完成后 `forget()` 置空 `Slot.snapshot`/`release` 并从映射移除，由 `RetiringRegistryTest` 通过反射校验。

## 三、静默宿主 JVM 基准测量（OpenJDK `25.0.5.1`）

采集环境：静默宿主 JVM（纯 HotSpot JVM `25.0.5.1`，Round 2 基线采集；`workers=4, ops=10,000/worker` 即 `40,000 ops/rep`, `warmup=2,000`, `repetitions=3, warmup_runs=1`；4 workers 命中 `maxLeases <= 16` 单许可快路径）：

| 模式 | 3 reps `ns/op` | 3 reps 总 `cpu_ns` | `rejected` | `checksum` | 说明 |
| --- | --- | --- | --- | --- | --- |
| `steady`（`tryAcquire` + `snapshot().bind` + `close`） | `171` / `178` / **`27 ns/op`** | `10.51` / `10.20` / **`3.74 ms`** | `0` | `4,740,000` | 相对早先持锁基线（2026-11 `249.6 ns/op` → `206.5 ns/op`）显著下降；热态 rep2 达 `27 ns/op`（容器多核调度下前两轮存在 OS 调度波动，如实保留全部 3 轮） |
| `acquire`（仅 `tryAcquire` + `close`） | **`43`** / `106` / `248 ns/op` | `5.65` / `5.46` / `9.57 ms` | `0` | `148,000` | 同等无锁租约流量 |

## 四、跨平台复现方式

```bash
# Linux / macOS — 单元测试与 Lint（JDK 21+）
./gradlew :android-runtime:testDebugUnitTest :android-runtime:lintDebug --no-daemon

# Linux / macOS — 纯 JVM 基准（JDK 17+）
mkdir -p build/host-core-bench
javac -nowarn -d build/host-core-bench \
  android-runtime/src/main/java/io/github/jichuo1/meguviz/android/runtime/core/*.java \
  benchmarks/host-core/RegistryReadBenchmark.java
java -cp build/host-core-bench RegistryReadBenchmark steady 4 10000 2000 3 1
java -cp build/host-core-bench RegistryReadBenchmark acquire 4 10000 2000 3 1
```

```powershell
# Windows PowerShell — 完整门禁（JDK 25/27）
pwsh -File scripts/run-gradle.ps1 verifyHost
```

## 五、适用范围与验证说明

- 本文件仅陈述宿主 JVM 的描述性测量与并发语义校验，不设性能门槛，也不外推至 Android ART 或真机收益；跨线程关闭与外部资源生命周期边界仍由调用方保证。
- 宿主 `verifyHost` 门禁（Linux `./gradlew verifyHost` 或 Windows `scripts/run-gradle.ps1 verifyHost`）须在 JDK 25 或 JDK 27 环境下运行。
