# Central 本地生产准备

当前工程仅配置本机 `Candidate` Maven 仓库，未配置 Maven Central 上传端点；启用本流程只会在本地生成候选包，不代表自动上传。四个模块的 release publication 各包含 AAR、POM、Gradle metadata、sources JAR 与 `javadoc` classifier。`javadoc` JAR 由本次 release AAR 的 `classes.jar` 经 JDK `javap -public` 生成，记录 JVM 可见公开声明摘要与 AAR SHA-256，并非完整 KDoc 文档，也可能包含 Kotlin `internal` 或合成的 JVM 可见成员。

## 构建与签名规则

- **无密钥默认构建**：日常宿主验证、GitHub Release 与本地候选构建均不要求 GPG 签名密钥。
- **按需启用签名**：仅当显式传入 `-Pmeguviz.centralPrepare=true` 时，Gradle `signing` 插件才会为 publication 签名；未开启时执行 `prepareCentralLocal` 会按预期阻塞。
- **不可变版本约束**：`1.0.0`、`1.1.0` 与 `1.2.0` 均已发布至 Maven Central，已发布的版本号不可覆盖。当前仓库已将候选版本提升至 **`1.2.3`**（准备发布候选时可直接配合 `-Pmeguviz.releaseVersion=1.2.3` 或更新的不可变非 SNAPSHOT 版本）。
- **编译、元数据与传递依赖声明**：
  - `android-runtime` 使用 `compileSdkMinor = 2` 编译 API 37.2 的 `MemoryBudgetApi37` 内部实现，并以运行时完整版本检查隔离；其 AAR 元数据（`aarMetadata.minCompileSdk`）保持为 `37`，消费方无需升级至 `37.2`。
  - 当前 `1.2.3`（`main`）使用 Gradle `9.9.4`、AGP `9.5.3`、Kotlin `2.5.0` 编译（Java 字节码目标维持 Java 17）；根 `gradle.properties` 设置 `kotlin.stdlib.default.dependency=false`，三个纯 Java 模块（`android-runtime`、`android-resources-loader`、`android-lifecycle`）的 POM 不再直接声明 `kotlin-stdlib`（其中 `android-runtime` 与 `android-resources-loader` 传递闭包亦零 `kotlin-stdlib`），仅包含 Kotlin 扩展源码的 `android-window` 显式声明 `org.jetbrains.kotlin:kotlin-stdlib:2.5.0` 并携带 Kotlin `2.5.0` 元数据。
  - 四个模块均在 AAR 内置 `consumer-rules.pro`：保护 `RetiringRegistry` 的 `Atomic*FieldUpdater` 字段名，防止 R8 内联或垂直合并 API 29/30/33/37.2 隔离类，并对 API 37.0 消费方屏蔽 `android.app.MemoryBudgetManager*` 告警。
  - POM `url` 与 `scm` 已统一指向 `https://github.com/Meguvizarchic/MeguvizAndroid`，许可证声明完整包含 `AGPLNC-3.0-Strict` 与可选 `Apache 2.0-NC`。
- **凭据安全**：签名密钥与口令须通过安全的本机 Gradle/GPG 环境提供，禁止写入仓库文件、命令行日志或验证回执。

## 本地候选构建与只读核验

在确认本机候选仓库路径、不可变版本号及 JDK 25 路径后，可分别在 Linux/macOS 或 Windows 上执行本地准备与只读校验：

```bash
# Linux / macOS（需先提供安全的本地 GPG 签名环境）
./gradlew prepareCentralLocal -Pmeguviz.centralPrepare=true -Pmeguviz.releaseVersion=<不可变版本> --console=plain --no-daemon
python3 scripts/verify_central_local.py --repo build/repo --version <不可变版本> --javap "$JAVA_HOME/bin/javap"
```

```powershell
# Windows PowerShell
pwsh -File scripts/run-gradle.ps1 prepareCentralLocal -Pmeguviz.centralPrepare=true -Pmeguviz.releaseVersion=<不可变版本>
python scripts/verify_central_local.py --repo build/repo --version <不可变版本> --javap "$env:JAVA_HOME\bin\javap.exe"
```

校验脚本会检查四模块的 AAR、sources、POM/Gradle metadata 与 `javadoc` 参考 JAR 的完整性，并用 `javap` 抽查公开声明：
- 若缺少 `.asc` 文件，返回 `BLOCKED_MISSING_SIGNATURES`；
- 脚本仅核验 `.asc` 文件是否存在而不读取私钥或校验信任链，文件齐全时返回 `BLOCKED_SIGNATURES_UNVERIFIED`，正式发布前仍须使用发布公钥独立验签；
- 缺失或损坏的文档、制品与元数据均判定失败。

## 适用范围与验证说明

- 本地候选构建与只读核验覆盖静态制品格式、元数据及声明边界；消费方依赖闭包、R8 混淆消费、跨库桥接与设备运行表现仍需通过独立的消费者与设备测试验证。
