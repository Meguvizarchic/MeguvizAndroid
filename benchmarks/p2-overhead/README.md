# P2 帧预算与 registry 配对开销探针

范围、工作量、采样计划和限制见 [DESIGN.md](DESIGN.md)。仅允许显式指定任务拥有的 API 33+ 模拟器；本探针本身不修改库默认配置，不操作手机，也不会把模拟器结果写成性能 gate PASS。

当前 host 通过并由主任务确认源码/AAR 稳定后，在仓库根目录使用已配置的 Python、JDK（25/27）与 Android SDK（`run_processes.py` 支持自动跨平台查找 `adb`：`ANDROID_HOME`、`ANDROID_SDK_ROOT`、`local.properties`、`PATH` 与常见 SDK 默认目录，亦可通过 `--adb <路径>` 显式指定）：

### Linux / macOS

```bash
python3 benchmarks/p2-overhead/prepare.py prepare
./gradlew -p benchmarks/p2-overhead --offline --dependency-verification strict --no-daemon --max-workers=1 :app:recordProbeBuild
```

### Windows PowerShell

```powershell
$env:P2_BENCH_PYTHON = '<可用 Python 的绝对路径>'
& $env:P2_BENCH_PYTHON benchmarks/p2-overhead/prepare.py prepare
$env:JAVA_HOME = '<JDK 绝对路径>'
.\gradlew.bat -p benchmarks/p2-overhead --offline --dependency-verification strict --no-daemon --max-workers=1 :app:recordProbeBuild
```

`prepare` 只创建一次 `inputs/`，冻结当前 host 回执及真实 runtime AAR，并复制当前严格验证元数据。Gradle 校验 source、host、AAR、探针源码及校验元数据；如果输入变化则失败，必须使用新的隔离探针目录，不能覆盖旧输入。测试实现在同一个 androidTest APK，主 APK 不依赖 runtime。

选择仅由本任务创建的 API 33+ AVD，串口和 AVD 名称必须明确一致；结果目录必须为本探针 `results/` 下不存在的新目录：

```bash
# Linux / macOS（如自动探测未命中可追加 --adb /path/to/adb）
python3 benchmarks/p2-overhead/run_processes.py --serial emulator-<port> --avd <本任务 AVD 名> --output benchmarks/p2-overhead/results/<新目录>
python3 benchmarks/p2-overhead/analyze.py benchmarks/p2-overhead/results/<新目录>
```

```powershell
# Windows PowerShell（可选追加 --adb <adb.exe 路径>）
& $env:P2_BENCH_PYTHON benchmarks/p2-overhead/run_processes.py --serial emulator-<port> --avd <本任务 AVD 名> --output benchmarks/p2-overhead/results/<新目录>
& $env:P2_BENCH_PYTHON benchmarks/p2-overhead/analyze.py benchmarks/p2-overhead/results/<新目录>
```

安装前若任一同名包已存在，只有两个 APK 的安装回读 SHA 都与本次一致才复用；否则停止。6 个进程均须独立执行一个 JUnit 合同、4 轮预热和 20 对测量块，保存全部原始 JSON 与 instrumentation。分析结果按进程聚合，不输出 p99，模拟器物理性能 gate 始终 BLOCKED。
