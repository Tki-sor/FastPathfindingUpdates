# 本地独立服复现

## 关闭统计的性能对照

运行 `pulse.mjs` 和 `sprint.mjs` 时，三组均不传任何 `-Dfpu.*` 参数。导航使用快速入口，0.5.0 在十个仅装 FPU 的目标上还会加载行为遍历和碰撞优化。脚本检查启动日志及诊断文件，原版直接启动官方服务端，空载 Fabric 为加载器对照。三个组使用同一 Java、相同的堆和活动 CPU 数，均在回环地址开服，每个进程从初始存档的独立副本开始。以下命令在项目根目录执行，测试模板需已获使用者的 Minecraft EULA 授权，每次指定新的输出目录。

### 多版本对照及怪物验证

先按[构建步骤](build.md)准备测试模板。这里的批次 `.servers/smoke-b` 必须包含生成好的各目标 `vanilla` 世界。其他批次名用 `--snapshots` 指定。每个目标对照同一个加载器空目录与仅安装 FPU，两边分别复制相同的双村庄存档，校验文件树、JAR 和启动命令。可用 `--targets forge-1.20.1,fabric-1.21.1` 选择子集，多个批次可一起汇总，每个目标只能出现一次。默认每个目标各一对，用 `--pairs` 增加重复次数，偶数轮反转顺序。

```powershell
node tools/bench/ports.mjs --out .servers/ports05legacy --targets 'forge-1.20.1,fabric-1.20.1,neoforge-1.21.1,fabric-1.21.1'
node tools/bench/ports.mjs --out .servers/ports05new --targets 'neoforge-26.1.2,fabric-26.1.2,neoforge-26.4.1,fabric-26.4.1,neoforge-26.4,fabric-26.4' --simultaneous
node tools/bench/ports.mjs --report evidence/ports-0.5.0 .servers/ports05legacy .servers/ports05new
node tools/bench/monsters.mjs --java "$env:JAVA25_HOME/bin/java.exe" --out .servers/monsters05 --evidence evidence/monsters-0.5.0
```

0.5.0 的 1.20.1、1.21.1 首轮按默认顺序。为检查顺序敏感性，另外做如下两种实验。延长预热和改变进程运行方式的实验分别保留，避免把它们当成同一组重复测量。下列每条命令都应单独运行，勿在同一时间手工开启其他测试。

```powershell
node tools/bench/ports.mjs --out .servers/ports05paired --targets 'neoforge-1.21.1,fabric-1.21.1' --simultaneous --order 'active,loader'
node tools/bench/ports.mjs --report evidence/paired-0.5.0 .servers/ports05paired
node tools/bench/ports.mjs --out .servers/ports05long --targets fabric-1.20.1 --pulse-warmup 96 --samples 40 --pairs 2 --order 'active,loader'
node tools/bench/ports.mjs --report evidence/pulse-long-0.5.0 .servers/ports05long
```

`--simultaneous` 仅适用于 sprint。两台服务器分别从同一初始存档的副本启动，不互相等待。每轮按指定顺序启动进程，在同一单调时钟上记录两侧计时的起点和持续时间。报告中的 `startDeltaMs` 为 FPU 开始时刻减去空加载器开始时刻，`overlapMs` 是计时交集长度。两台服务器共享机器资源，重叠程度随启动速度而变。

1.20.1 在 96 名村民的双村庄中测试单刻 5,000 次形状切换，预热 24 批再计时 40 批。其余版本默认预热 1,200 刻，计时 6,000 刻。与下文直接启动官方原版的测试分开报告。怪物测试只验证筛选与重算，单独开启统计，三个区域相隔 128 格，难度普通，夜间，每区 32 只同种怪物，保留 AI。对照与实际筛选各自独立建档。

### 同刻高频碰撞变化

使用 1.20.1、Java 17。先用下文的场景生成器建立 `large` 存档。把对应批次的 `runtime` 目录传给 `--template`，其中应有 `initial-large`。三处各 96 个村民，AI 正常运行。连续三次确认 48 个区块已加载、各村人数正确后才启动测试。每个批次交替放置整块石头和顶部石台阶 5,000 次，在同一游戏刻改变碰撞形状且保持路面高度。每批检查人数、游戏刻和最终方块。Node 进程以单调时钟记录两条控制台标记的接收间隔，包含命令执行、世界更新和日志传递成本。不要把这项负载的百分比直接套用于整服。

```powershell
node tools/bench/pulse.mjs --java "$env:JAVA17_HOME/bin/java.exe" --template .servers/large020/runtime --out .servers/pulse05 --order 'vanilla,fabric,fpu' --version 0.5.0 --warmup 24 --samples 40 --rounds 5
node tools/bench/pulse-report.mjs .servers/pulse05 build/pulse-report
```

### 固定游戏刻的全服耗时

使用 26.4.1、Java 25。先用下文的工具生成对应场景，在 `--reuse` 后传入一份或多份包含初始存档的批次目录。示例中 `.servers/bench-fab26` 提供 split 存档，`.servers/worlds03a` 提供 array 存档，`.servers/worlds03b` 提供额外的 dense、small 和 moving 存档。不使用第三个目录时可以从参数中去掉。各组都通过游戏的 `tick sprint` 运行固定刻数，避免常规 20 TPS 休眠掩盖差异。脚本在启动、预热和计时阶段核验服务端回复。记录游戏报告的平均每刻毫秒数、进程外耗时及 `tick query` 返回的最近一段样本分位数，保留实际样本量。

```powershell
$mod = 'build/libs/fastpathfindingupdates-fabric-26.4.1-0.5.0.jar'
$common = @('--java', "$env:JAVA25_HOME/bin/java.exe", '--mod', $mod, '--reuse', '.servers/bench-fab26,.servers/worlds03a,.servers/worlds03b', '--warmup', '1200', '--ticks', '6000')
node tools/bench/sprint.mjs @common --out .servers/duel05 --scenes 'split,array' --pairs 1 --modes 'vanilla,active' --lanes auto
node tools/bench/sprint-report.mjs .servers/duel05 build/duel05
node tools/bench/sprint.mjs @common --out .servers/duel05more --scenes 'split,array' --pairs 4 --modes 'active,vanilla' --lanes auto
node tools/bench/sprint-report.mjs .servers/duel05more build/duel05more
node tools/bench/combine.mjs build/duel05 build/duel05more | Set-Content -Encoding utf8 build/combined.json
node tools/bench/sprint.mjs @common --out .servers/serial05 --scenes 'split,array' --pairs 1 --modes 'vanilla,active,fabric'
node tools/bench/sprint-report.mjs .servers/serial05 build/serial05
```

0.5.0 的直接原版复核先跑一对，再交换顺序追加四对。`combine.mjs` 检查每组的版本、存档、JVM、运行命令、模组摘要和跨批次交替顺序，保留每轮原始计时和最近一段样本的分位数。最后两行是可选的单独运行对照。不传 `--lanes` 时各进程依次运行，偶数轮反向。传入 `--lanes auto` 时每对进程近同时启动，仍交换启动顺序，交给操作系统调度。服务器一旦就绪就开始加载测试场景和预热，全程不等待另一组，不冻结实体。两个进程分用独立的服务器目录和存档，计时窗口的开始偏移与重叠长度写入报告。两进程争用主机资源，配对测试与顺序测试需分开解释。只传 `--lanes 273,1092` 这样的具体掩码时才会在 Windows 上限制两个测试进程的逻辑处理器，须根据硬件选择两组等宽且不相交的掩码。

`--profile jfr` 用于单独查找热点，详见[诊断记录](hotspots.md)。禁止将诊断批次混入性能对照。用 `tick query` 得到的百分位数只覆盖最近的游戏刻。

### 带诊断的功能校验与建档

以下 `run.mjs` 独立采集诊断数据。只生成基础存档时可以使用 `--modes without --pairs 1`，无需模组。

用 Node.js 22 或更新版本，无需安装 npm 包。在仓库根执行下列命令可检查生成器和统计程序，第二个命令只生成数据包。

```powershell
node --test tools/bench/test.mjs
node tools/bench/run.mjs --plan --version 1.20.1 --out build/bench-plan
```

## 运行

使用已安装并已接受游戏 EULA 的本地服务端模板。脚本只复制启动依赖、模组和配置，并新建独立目录。每次指定新的 `--out`，保留初始存档、每轮存档和原始日志。服务端绑定 127.0.0.1 的动态端口，关闭 RCON、Query 和管理服务。启动参数使用模板内的相对路径。

以下是 PowerShell 示例。把 `$env:JAVA17_HOME` 和 `$jar` 指向测试所用的 Java 与 FPU 构建。对照模组预先放在模板的 `mods` 下。每次运行只选用与当前游戏版本和加载器匹配的 JAR。

```powershell
$server = '.servers/forge-1.20.1'
$java = "$env:JAVA17_HOME/bin/java.exe"
$jar = 'build/libs/fastpathfindingupdates-forge-1.20.1-0.5.0.jar'
$common = @('--server', $server, '--java', $java, '--version', '1.20.1', '--mod', $jar)
$launch = @('--', '@libraries/net/minecraftforge/forge/1.20.1-47.4.10/win_args.txt', 'nogui')
node tools/bench/run.mjs @common --out build/first --scenes split --pairs 1 --modes 'observe,shadow,active' --trace --warmup 200 --ticks 200 @launch
node tools/bench/check-trace.mjs build/first/split-1-observe build/first/split-1-shadow build/first/split-1-active
node tools/bench/run.mjs @common --out build/pairs --modes 'observe,active' @launch
node tools/bench/compare.mjs build/pairs > build/pairs/comparison.json
node tools/bench/run.mjs @common --out build/off --modes 'off,active' @launch
```

Fabric 启动参数可用 `@('--', '-jar', 'fabric-server-launch.jar', 'nogui')`。已在 `libs` 放入加载器依赖和映射、根目录有 `server.jar` 的 Windows 模板可用 `@('--', '-cp', 'libs/*;server.jar', 'net.fabricmc.loader.impl.launch.knot.KnotServer', 'nogui')`。NeoForge 使用对应版本安装包生成的 `@libraries/net/neoforged/neoforge/版本/win_args.txt`。切换版本时同时更新 `--version`、模板、Java 和模组。

## 场景

默认运行下表四个场景。另可通过 `--scenes large` 验证稀疏索引，X 为 0、192 和 384 的三个聚落各有 96 名村民，共 288 名，第一处设 12 个活塞，每 10 刻切换。该场景需独立建档。另可选择 `array`，三处聚落不变，第一处改用 32 × 8 个活塞，每 4 刻切换。

默认 `--seed 12001384 --heap 2G --grid 32 --warmup 1200 --ticks 6000 --pairs 5`。每个场景先执行一次 `function fpu_bench:prepare`。它等待所有场地区块加载、造村、验证实体数量和床头等样本后保存世界。每一轮都复制同一场景的完整初始存档并启动独立 JVM。奇数对按指定模式顺序执行，偶数对反向。存档中的强加载区、计分板和自动加载函数会在重启后驱动测试。

运行 `node tools/bench/archive.mjs build/pairs build/verified-bench` 可校验当前包哈希及启动参数，复算结果并压缩保存原始数据。

`compare.mjs` 复核每对运行的先后次序及原始逐刻数据。它先逐查询相加维护、查桶、排序和精确判定的耗时，再计算总量和分位数，另给出包含重算的总成本。`activeMinusOriginal` 是 active 减去 observe 的差值，正数表示启用后耗时增加。`meetsSamplingMinimum` 仅检查采样设置，不证明机器负载稳定或存在性能收益。

可加 `--reuse build/pairs` 从前一次实验复制同版本、同种子的初始存档。切换网格或加装对照模组时使用此项，并确认存档不依赖已移除的模组。跨加载器时优先各自建档，给远端村庄留出完整加载时间。固定初始状态无法消除独立 JVM 中 AI 随机数的差异，名单一致性需另用影子模式和确定性回放检验。

| `--scenes` | 固定负载 | 更新来源 |
| --- | --- | --- |
| `split` | 两村中心 X=0 和 384，每村 48 个村民 | 仅第一村 12 个活塞，每 10 刻切换电源 |
| `dense` | 同一场地 96 个村民 | 32 个活塞，每 4 刻切换 |
| `moving` | 同一场地 96 头自由移动的牛 | 采集期不改方块，有查询记录即报错 |
| `small` | 6 个村民 | 1 个活塞，每 60 刻切换 |

所有村民均有床、制图台和集合钟。每处场地固定加载 4×4 区块。数据包不冻结实体，不调整 tick 速度。活塞顶起并收回路面，以游戏刻调度，在每次断电前检查伸出状态。运行时如出现 `FPU_INVALID_*`、缺少开始或结束标记、缺刻、重复刻等，先查对应轮次的 `console.log`。缩短采样只适用于功能检查。

数据包按 [1.20](https://www.minecraft.net/en-us/article/trails-tales-update-out-today-java)、[1.21](https://www.minecraft.net/en-us/article/minecraft-java-edition-1-21)、[26.1](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-1)、[26.4](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-4) 分别生成，兼顾 [包格式调整](https://www.minecraft.net/en-us/article/minecraft-java-edition-1-21-9) 和 [游戏规则重命名](https://www.minecraft.net/en-us/article/minecraft-java-edition-1-21-11)。

## 读数与对照

* `observe,active` 对比保留迭代的带统计基线和启用版。active 组省略模式参数以验证默认值。两边均传入 `-Dfpu.stats=true -Dfpu.sampleRate=1`。记录每次更新也会消耗时间。再跑 `off,active` 检查与关闭查询挂钩的基线相比，整服 MSPT 是否退化。
* `without` 不装 FPU，仅记录带有起止标记的控制台日志和两次收到标记间的墙钟毫秒。模组列表为空时是纯加载器对照。模板只装对照模组时可用 `--modes without,active --yielded` 检查预期冲突旁路，要求共同安装轮次仍有逐刻数据且没有查询记录。另查看日志中的实际旁路原因。
* `shadow` 用于功能校验。短跑时加 `--trace` 可导出 `fpu-trace.csv`，记录对象身份、检查次序和命中情况。`check-trace.mjs` 对照每条原始查询检查对象重复、命中次数和查询编号，输出包含预热的总量。性能采集去掉此参数并关闭影子模式。网格试验分别指定 `--grid 16`、`32`、`64`。
* 输出根目录的 `config.json` 记录 Java、种子和模组 SHA-256。每轮有 `command.json`、`console.log`，统计开启时包含 `fpu-ticks.csv` 及适用的 `fpu-queries.csv`。预热数据保留在原始 CSV 中。每轮 `summary.json` 和合并的 `runs.ndjson` 只统计 `warmup + 1` 至 `warmup + ticks`。
* 每个字段给出总值、均值和最近秩 P50/P95/P99。时间列以纳秒计，`msptNanos` 除以 1,000,000 得到毫秒。内存为 JVM 已用堆字节。不要把墙钟用时除以刻数当作 MSPT。比较各对结果时优先看整服 P99 及包含维护开销的总时间，保留每一对原始值。其他进程争用 CPU 时只用于确认功能。
* `queries.reducedChecks` 统计精确判定次数少于原集合大小的查询数。`queries.reasons` 按运行原因分组，可据此区分真实筛选与回退。
