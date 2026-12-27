# 场景脚本冒烟记录

0.3.0 关闭统计的对照见[同刻更新](../pulse-0.3.0/comparison.json)、[普通双村庄](../paired-0.3.0.json)和[实验说明](../../docs/results.md)。本目录其余数据为历史版本。

0.2.0 的实测条件和限制详见[0.2.0 验证说明](../../docs/results-0.2.0.md)。各组目录保存发布包哈希、去掉本机路径的参数、逐刻和逐查询原始数据与对照结果。可以从[288 名村民](large-0.2.0/comparison.json)和[附加空模组](extra-0.2.0/comparison.json)两组开始复核。

### 0.2.0 双村庄和密集活塞

[两项场景的逐轮数据](fabric-0.2.0/comparison.json)使用既有 1.20.1 初始存档。每轮单独复制初始存档。下面的命令可用于相同环境的新一轮测试，没有原建档目录时去掉 `--reuse` 及路径即可重新建档。重建后随机行为可能不同。

```powershell
$java = "$env:JAVA17_HOME/bin/java.exe"
$mod = 'build/libs/fastpathfindingupdates-fabric-1.20.1-0.2.0.jar'
$launch = @('--', '-XX:ActiveProcessorCount=3', '-cp', 'libs/*;server.jar', 'net.fabricmc.loader.impl.launch.knot.KnotServer', 'nogui')
node tools/bench/run.mjs --server .servers/fabric-1.20.1 --java $java --version 1.20.1 --mod $mod --out .servers/release020 --reuse .servers/bench-fab1 --scenes 'split,dense' --modes 'observe,active' --pairs 1 --warmup 640 --ticks 800 --heap 2G @launch
node tools/bench/archive.mjs .servers/release020 build/verified-020
```

大集合另用 `--scenes large --modes 'observe,shadow,active' --warmup 280 --ticks 140`。额外模组测试另用 `--scenes split --modes 'observe,active,off' --warmup 60 --ticks 80`，在模板的 mods 目录加入仅包含以下 fabric.mod.json 的空 JAR。

```json
{"schemaVersion":1,"id":"fpu_test_extra","version":"1.0.0","name":"FPU empty test fixture","environment":"server"}
```

以下为 0.1.0 的历史记录，命令和路径保留当时版本。

## 1.20.1 Forge 47.4.10 双村庄

在 Forge 上独立建档，无其他模组。运行命令如下，Java 为 Microsoft OpenJDK 17.0.8+7。构建包哈希和启动参数见 [config.json](forge-1.20.1/config.json)。

```powershell
$jar = 'build/libs/fastpathfindingupdates-forge-1.20.1-0.1.0.jar'
$launch = @('--', '-XX:TieredStopAtLevel=1', '-XX:ActiveProcessorCount=3', '@libraries/net/minecraftforge/forge/1.20.1-47.4.10/win_args.txt', 'nogui')
node tools/bench/run.mjs --server .servers/forge-1.20.1 --java "$env:JAVA17_HOME/bin/java.exe" --version 1.20.1 --mod $jar --out .servers/bench-forge-native2 --scenes split --modes observe,shadow,active --trace --pairs 1 --warmup 150 --ticks 100 @launch
node tools/bench/check-trace.mjs .servers/bench-forge-native2/split-1-observe .servers/bench-forge-native2/split-1-shadow .servers/bench-forge-native2/split-1-active
```

[控制台摘录](forge-1.20.1/console.txt) 包含注入计数、回环监听、局域网广播组件告警和场景标记。该次运行 Forge 未能广播局域网发现信息，脚本随后修正了 Windows 换行下的配置替换。三轮均限定回环接口，未开放 RCON。

[窗口汇总](forge-1.20.1/runs.ndjson) 只取每轮第 151 至 250 刻。各轮目录保留完整原始逐刻和逐查询 CSV，以及追踪文件的前三条记录。[追踪校验](forge-1.20.1/trace-audit.ndjson) 使用完整文件，含预热。每轮均使用带追踪的短采样，限制了编译层级和 CPU 数，不能据此声称实际性能收益。

| 模式 | 采集期查询 | 原集合累计 | 候选累计 | 精确判定 | 重算 |
| --- | ---: | ---: | ---: | ---: | ---: |
| observe | 480 | 46,080 | 46,080 | 46,080 | 94 |
| shadow | 480 | 46,080 | 11,402 | 46,080 | 74 |
| active | 480 | 46,080 | 10,476 | 10,476 | 60 |

三个独立 JVM 的村民 AI 会继续演化，不同轮次重算总数不相等。正确性证据来自 shadow 在每次真实迭代内对候选与命中名单的核对。采集期的 480 次 shadow 均进入校验分支，无差异报告。active 每次查询均减少检查，但仅维护阶段累计就花了 43.59 毫秒。带追踪的短窗口 MSPT P99 为 observe 77.06 毫秒、active 164.64 毫秒。正式基准仍需预热后交替跑满 5 对各 6000 刻，关闭追踪并控制其他负载。

## Fabric 1.20.1 四场景短测

使用同版本四场景的初始存档，各跑一轮 observe 和 active。原始 CSV、控制台摘要、设置及含分位数的统计位于 [fabric-1.20.1-pair](fabric-1.20.1-pair)。[复算结果](fabric-1.20.1-pair/comparison.json)中的采样达标标记为 false。其 Java、堆、启动参数及 JAR 摘要见 [config.json](fabric-1.20.1-pair/config.json)。此处及上方 Forge 追踪使用写日志异常处理改进前的 JAR，最终 JAR 的哈希和独立实服证据见 [matrix](../matrix)。

```powershell
$launch = @('--', '-XX:ActiveProcessorCount=3', '-cp', 'libs/*;server.jar', 'net.fabricmc.loader.impl.launch.knot.KnotServer', 'nogui')
$jar = 'build/libs/fastpathfindingupdates-fabric-1.20.1-0.1.0.jar'
node tools/bench/run.mjs --server .servers/fabric-1.20.1 --java "$env:JAVA17_HOME/bin/java.exe" --version 1.20.1 --mod $jar --out .servers/fab-short --reuse .servers/bench-fab1 --scenes split,dense,moving,small --modes observe,active --pairs 1 --warmup 120 --ticks 160 --heap 1800M @launch
node tools/bench/compare.mjs evidence/bench/fabric-1.20.1-pair
```

没有既有存档时省略 `--reuse .servers/bench-fab1`，脚本会先建档。移动场景没有查询，对应目录只产生逐刻 CSV。各轮同时存在同机其他测试任务，数据仅适合诊断和比较检查次数。

## Fabric 生成器验证

这些是 Fabric Loader 0.20.1 单独运行的控制台摘录，未装 FPU 或其他模组。每个场景先建档，重启时拷贝存档、预热 80 刻、采集 100 刻。每个 `*.txt` 保留相应启动、验证、错误和停止标记，`runs.ndjson` 是脚本的原始记录。`wallMs` 为接收到两次标记之间的实际毫秒，受同机并发构建、追赶游戏刻和终端缓冲影响。此处没有逐刻采样、性能对比或对 FPU 挂钩的验证。

复现时将 `JAVA17_HOME` 和 `JAVA25_HOME` 指向对应 Java。输出目录应为空闲的新路径。

```powershell
$launch = @('--', '-cp', 'libs/*;server.jar', 'net.fabricmc.loader.impl.launch.knot.KnotServer', 'nogui')
node tools/bench/run.mjs --server .servers/fabric-1.20.1 --java "$env:JAVA17_HOME/bin/java.exe" --version 1.20.1 --out .servers/bench-fab1 --scenes split,dense,moving,small --modes without --pairs 1 --warmup 80 --ticks 100 @launch
node tools/bench/run.mjs --server .servers/fabric-26.4.1 --java "$env:JAVA25_HOME/bin/java.exe" --version 26.4.1 --out .servers/bench-fab26 --scenes split --modes without --pairs 1 --warmup 80 --ticks 100 @launch
```

1.20.1 这次建档使用默认超平坦设置，原版报告 `No key layers` 后按默认配置生成地形。脚本随后显式写入了超平坦地层。26.4.1 使用显式地层设置。平台、床、村民和活塞等由数据包在 Y=100 附近单独搭建。移动场景建档时出现 Yggdrasil 公钥请求失败，未测试玩家登录。
