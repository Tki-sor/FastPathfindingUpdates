# 专用服务器基准复现

先按[构建说明](build.md)准备各游戏版本的运行模板，并确认已获本地测试的 Minecraft EULA 授权。以下命令在项目根目录用 PowerShell 和 Node.js 24 执行。模板放在 `.servers/<加载器>-<游戏版本>`，每次指定全新的输出目录。测试仅监听 127.0.0.1 的动态端口，关闭 RCON、Query 和远程管理服务。脚本复制专用测试存档，不读取玩家的存档。

## 正式计时

正式命令不含 `-Dfpu.*`、Java 探针或 JFR。每次从相同初始存档的独立副本启动独立 JVM。对照组使用同一版本的 Java、2 GiB 堆和 `-XX:ActiveProcessorCount=3`。用 `vanilla` 表示直接运行官方服务端，用 `loader` 表示相同加载器且没有模组。两组都与只装 FPU 的默认配置对比。先按启动日志确认 `mode=ACTIVE stats=false`、导航快速入口和各个优化的安装次数，再检查未出现诊断文件。

### 双村庄、活塞阵和对照场景

26.4.1 的主对比使用 Fabric 0.20.1 与官方原版。首次复现可以先生成五个初始存档。存档复用时检查文件树的名称和内容，包含实体区块、兴趣点和数据包。各进程的随机数流会独立演进。

```powershell
$java = "$env:JAVA25_HOME/bin/java.exe"
$mod = 'build/libs/fastpathfindingupdates-fabric-26.4.1-0.6.0.jar'
node tools/bench/run.mjs --java $java --server .servers/fabric-26.4.1 --version 26.4.1 --out .servers/worlds06 --scenes 'split,array,dense,moving,small' --modes without --prepare-only -- -jar server.jar nogui
$common = @('--java', $java, '--mod', $mod, '--reuse', '.servers/worlds06', '--warmup', '1200', '--ticks', '6000', '--lanes', 'auto')
node tools/bench/sprint.mjs @common --out .servers/duel06f --scenes 'split,array' --pairs 1 --modes 'vanilla,active'
node tools/bench/sprint.mjs @common --out .servers/duel06fmore --scenes 'split,array' --pairs 4 --modes 'active,vanilla'
node tools/bench/sprint-report.mjs .servers/duel06f build/duel06f
node tools/bench/sprint-report.mjs .servers/duel06fmore build/duel06fmore
node tools/bench/combine.mjs build/duel06f build/duel06fmore | Set-Content -Encoding utf8 build/combined.json
node tools/bench/census.mjs .servers/duel06f .servers/duel06fmore
node tools/bench/sprint.mjs @common --out .servers/independent06 --scenes 'split,array' --pairs 5 --modes 'vanilla,active' --independent
node tools/bench/sprint-report.mjs .servers/independent06 build/independent06
node tools/bench/census.mjs .servers/independent06
node tools/bench/combine.mjs build/independent06 | Set-Content -Encoding utf8 build/independent-combined.json
node tools/bench/sprint.mjs @common --out .servers/fabricOnly06 --scenes 'split,array,dense,moving,small' --pairs 5 --modes 'fabric,active' --independent
node tools/bench/sprint-report.mjs .servers/fabricOnly06 build/fabricOnly06
node tools/bench/census.mjs .servers/fabricOnly06
node tools/bench/combine.mjs build/fabricOnly06 | Set-Content -Encoding utf8 build/fabric-combined.json
node tools/bench/sprint.mjs @common --out .servers/other06f --scenes 'dense,moving,small' --pairs 5 --modes 'vanilla,active'
node tools/bench/sprint-report.mjs .servers/other06f build/other06f
node tools/bench/census.mjs .servers/other06f
node tools/bench/combine.mjs build/other06f | Set-Content -Encoding utf8 build/other-combined.json
```

本次沿用前批次初始存档，`--reuse` 为 `.servers/bench-fab26,.servers/worlds03a,.servers/worlds03b`。第一处提供双村庄，第二处提供活塞阵，第三处提供其余三种场景。重新生成的世界种子一致，但实体唯一标识与 AI 状态可能不同。每个场景内始终比较同一初始存档。

- 使用原生 `tick sprint`，去除等待下一刻的休眠，不冻结村民和动物。计时前后按场地核对成员数和 AI。对有活塞的场景，先在计时区间外等指定活塞头完全伸出，再逐一检查所有底座朝向和伸出状态。计时内继续执行定时的活塞开关和断电前抽检。
- `--lanes auto` 让两个进程共用操作系统调度。两边都就绪后才发送预热命令。两边都完成预热和场地检查后才发正式计时命令。等待期间世界仍按正常速度运行。记录等待时长、两次计时起点的偏移量和交集长度。两台服务器会竞争 CPU，不能把配对测试等同于机器空闲时的单独运行。
- 另加 `--independent` 可以保留同时启动的两个进程，让各自预热和测试都从就绪时独立开始。这样可检查等候时额外运行的刻数对结果的影响。不同起跑方式的数据分开汇总。`census.mjs` 在本机逐个比对起始与结束存档的实体身份、分区人数和 AI，只输出计数、存档哈希和世界时间，不导出实体标识。
- 每对交换启动先后。第一批后续跑时，要按上一批末轮的相反顺序传入 `--modes`。`combine.mjs` 核对游戏、JVM、JAR、命令、存档、顺序和每轮结果。省略 `--lanes` 可做独立顺序试验，需分开报告。
- 纯牛群场景没有村民，运行时可能不会加载工作地点竞争、行为门控与记忆前提对应的游戏类。只有这个场景允许缺少这三条类加载记录。只要某类确实加载，挂钩数错误或日志重复仍会报错。其他场景继续逐个核验全部挂钩。
- 进程外耗时从收到游戏开始加速的标记到收到完成报告。累计变化率按两组总毫秒数的比值减一计算。平均 MSPT 直接读取游戏报告。`tick query` 的 P50、P95、P99 仅覆盖最近的短样本。需要全 6,000 刻分位数和逐次查询记录时，另运行[逐刻诊断](instrument.md)。

空 Fabric 组实测时，旧脚本对纯牛群也要求村民行为类必须加载，首个牛群试次在跑完后未通过日志检查。双村庄、活塞阵和集中村民已经各完成五对。修正校验后从牛群第一对开始，在新目录跑完其余两组。没有把失败试次的一侧计入统计。正常复现只需使用上面的单批命令。如需重现此次两段合并，命令如下。

```powershell
node tools/bench/sprint.mjs @common --out .servers/fabricOnly06controls --scenes 'moving,small' --pairs 5 --modes 'fabric,active' --independent
node tools/bench/sprint-report.mjs .servers/fabricOnly06 build/fabricOnly06 .servers/fabricOnly06controls
node tools/bench/census.mjs .servers/fabricOnly06 --continuation .servers/fabricOnly06controls
```

续跑校验要求首批在下一场景第一对完成前中断，且新批次的 JAR、初始世界、启动方式和测量配置与首批一致。合并时保留所有完整对照。未配对的单次记录和两份原始批次校验值另存为 `continuation.json`。

### 各版本的官方原版和空加载器对照

`ports.mjs` 默认从 `.servers/smoke-b` 中的 `<目标>-vanilla/test-world` 复制各目标的双村庄存档。这里的目录名沿用冒烟测试约定，表示空加载器。复现示例通过 `--snapshots` 显式选择构建说明生成的 `.servers/smoke-full`。本次实测沿用 `.servers/smoke-b`。两组都从同一存档起步，重置旧的定时活塞开关，并等待场地连续三次通过装载和村民数量检查。使用 `--reference vanilla` 时还会用本地版本清单核对官方服务端哈希。按加载器区分的比较请使用 `--reference loader`。

```powershell
$legacy = @('--targets','fabric-1.20.1,forge-1.20.1','--pulse-warmup','96','--samples','180')
$new = @('--targets','neoforge-1.21.1,fabric-1.21.1,neoforge-26.1.2,fabric-26.1.2,neoforge-26.4.1,fabric-26.4.1,neoforge-26.4,fabric-26.4','--warmup','1200','--ticks','6000')
foreach ($ref in 'loader','vanilla') {
    node tools/bench/ports.mjs @legacy --snapshots .servers/smoke-full --out ".servers/${ref}06legacy" --reference $ref --simultaneous --pairs 5
    node tools/bench/ports.mjs @new --snapshots .servers/smoke-full --out ".servers/${ref}06new" --reference $ref --simultaneous --pairs 5
    node tools/bench/ports.mjs --report "build/${ref}06" ".servers/${ref}06legacy" ".servers/${ref}06new"
    node tools/bench/port-summary.mjs "build/${ref}06" --write
}
```

`--simultaneous` 让两个进程同步发出预热和计时命令。各版本启动时核对准确的游戏版本、加载器版本及全部活塞的朝向和状态。使用定时活塞时，在每次断电时递增一次计分板。在正式测量前后用世界时间核对累计周期数，允许首尾一个不完整周期。两侧都执行同样的校验。1.21.1 和 26.x 运行整服加速测试。1.20.1 没有这一命令，改测 96 名村民同服时每批 5,000 次形状切换。单刻内将同一方块交替设为石头和上半台阶，路面高度不变。取每批开始和结束标记的接收时间差，检查游戏刻、最终方块和下一刻的应答。只累加正式批次的区间。交集不含两次应答间的空档。这个指标包含命令处理和日志传送，不能当作整服 MSPT。

### 1.20.1 常规速度下的整服耗时

下列补充测试在两个 JVM 中都启用同一只读计时探针。FPU 统计保持默认关闭。探针不改写字节码，不启动网络 JMX 连接。测试服使用本机平台 MBean 读取游戏已有的 100 个计时槽。游戏循环每完成一刻记录纳秒数，采样时刻尚未写入。每隔 40 刻在服务端线程同步复制一次，验证时间标记、环形槽写入起点、每个窗口的变化范围和完整性。缺帧、重复帧、异步回调以及起点不唯一均判为无效。主结果保留所有刻，另给出剔除采样刻后的结果。指标不含刻间休眠，也不等同于整个进程的运行时间。

```powershell
./tools/bench/window.ps1
node tools/bench/run.mjs --server .servers/fabric-1.20.1 --java "$env:JAVA17_HOME/bin/java.exe" --version 1.20.1 --out .servers/legacyWorlds06 --scenes 'split,array' --modes without --prepare-only -- '-XX:ActiveProcessorCount=3' '-XX:TieredStopAtLevel=1' -jar server.jar nogui
$window = @('--targets','fabric-1.20.1,forge-1.20.1','--reference','vanilla','--simultaneous','--profile','window','--snapshots','.servers/legacyWorlds06','--warmup','1200','--ticks','6000','--pairs','5')
node tools/bench/ports.mjs @window --out .servers/window06split --scene split
node tools/bench/ports.mjs @window --out .servers/window06array --scene array
node tools/bench/ports.mjs --window-report build/window06 .servers/window06split .servers/window06array
```

### 生物与换乘验证

三个试验独立建服。26.4.1 Fabric 使用普通难度、夜间、无自然生成，保留 AI 和持久化。每种 32 个成员，不同场地区隔 128 格。先运行 shadow，再用 active 检查实际筛选。开启 `fpu.stats` 和 `fpu.species` 读取真实生物类、导航类、候选、判定和重算次数。反复修改同列的部分单独汇总。第三组还有一名乘坐普通矿车的村民。先在矿车中触发更新，接着在同一刻改乘船并重复更新，最后换回矿车，核验失效和恢复。三组数据只用于功能验证。

```powershell
foreach ($type in 'hostile','mixed','specialized') {
    node tools/bench/monsters.mjs --population $type --out ".servers/${type}06" --evidence "build/${type}06"
}
```

### 带诊断的功能校验与建档

以下 `run.mjs` 独立采集诊断数据。只生成基础存档时可以使用 `--modes without --prepare-only`，无需模组。

用 Node.js 24 或更新版本，无需安装 npm 包。在仓库根执行下列命令可检查生成器和统计程序，第二个命令只生成数据包。

```powershell
node --test tools/bench/test.mjs tools/bench/port-summary-test.mjs tools/bench/instrument-test.mjs
node tools/bench/run.mjs --plan --version 1.20.1 --out build/bench-plan
```

## 运行

使用已安装并已接受游戏 EULA 的本地服务端模板。脚本只复制启动依赖、模组和配置，并新建独立目录。每次指定新的 `--out`，保留初始存档、每轮存档和原始日志。服务端绑定 127.0.0.1 的动态端口，关闭 RCON、Query 和管理服务。启动参数使用模板内的相对路径。

以下是 PowerShell 示例。把 `$env:JAVA17_HOME` 和 `$jar` 指向测试所用的 Java 与 FPU 构建。对照模组预先放在模板的 `mods` 下。每次运行只选用与当前游戏版本和加载器匹配的 JAR。

```powershell
$server = '.servers/forge-1.20.1'
$java = "$env:JAVA17_HOME/bin/java.exe"
$jar = 'build/libs/fastpathfindingupdates-forge-1.20.1-0.6.0.jar'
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

默认运行下表四个场景。另可通过 `--scenes large` 验证三处分散聚落的筛选，X 为 0、192 和 384 的三个聚落各有 96 名村民，共 288 名，第一处设 12 个活塞，每 10 刻切换。该场景需独立建档。另可选择 `array`，三处聚落不变，第一处改用 32 × 8 个活塞，每 4 刻切换。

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

所有村民均有床、制图台和集合钟。每处场地固定加载 4×4 区块。数据包不冻结实体。`sprint` 在外部控制台发出命令以移除常规休眠。活塞顶起并收回路面，以游戏刻调度，在每次断电前检查伸出状态。运行时如出现 `FPU_INVALID_*`、缺少开始或结束标记、缺刻、重复刻等，先查对应轮次的 `console.log`。缩短采样只适用于功能检查。

数据包按 [1.20](https://www.minecraft.net/en-us/article/trails-tales-update-out-today-java)、[1.21](https://www.minecraft.net/en-us/article/minecraft-java-edition-1-21)、[26.1](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-1)、[26.4](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-4) 分别生成，兼顾 [包格式调整](https://www.minecraft.net/en-us/article/minecraft-java-edition-1-21-9) 和 [游戏规则重命名](https://www.minecraft.net/en-us/article/minecraft-java-edition-1-21-11)。

## 读数与对照

* `observe,active` 对比保留迭代的带统计基线和启用版。active 组省略模式参数以验证默认值。两边均传入 `-Dfpu.stats=true -Dfpu.sampleRate=1`。记录每次更新也会消耗时间。再跑 `off,active` 检查与关闭查询挂钩的基线相比，整服 MSPT 是否退化。
* `without` 不装 FPU，仅记录带有起止标记的控制台日志和两次收到标记间的墙钟毫秒。模组列表为空时是纯加载器对照。模板只装对照模组时可用 `--modes without,active --yielded` 检查预期冲突旁路，要求共同安装轮次仍有逐刻数据且没有查询记录。另查看日志中的实际旁路原因。
* `shadow` 用于功能校验。短跑时加 `--trace` 可导出 `fpu-trace.csv`，记录对象身份、检查次序和命中情况。`check-trace.mjs` 对照每条原始查询检查对象重复、命中次数和查询编号，输出包含预热的总量。性能采集去掉此参数并关闭影子模式。网格试验分别指定 `--grid 16`、`32`、`64`。
* 输出根目录的 `config.json` 记录 Java、种子和模组 SHA-256。每轮有 `command.json`、`console.log`，统计开启时包含 `fpu-ticks.csv` 及适用的 `fpu-queries.csv`。预热数据保留在原始 CSV 中。每轮 `summary.json` 和合并的 `runs.ndjson` 只统计 `warmup + 1` 至 `warmup + ticks`。
* 每个字段给出总值、均值和最近秩 P50/P95/P99。时间列以纳秒计，`msptNanos` 除以 1,000,000 得到毫秒。内存为 JVM 已用堆字节。不要把墙钟用时除以刻数当作 MSPT。比较各对结果时优先看整服 P99 及包含维护开销的总时间，保留每一对原始值。其他进程争用 CPU 时只用于确认功能。
* `queries.reducedChecks` 统计精确判定次数少于原集合大小的查询数。`queries.reasons` 按运行原因分组，可据此区分真实筛选与回退。
