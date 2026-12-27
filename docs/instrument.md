# Fabric 26.4.1 逐刻诊断

这套工具使用同一个正式 FPU 包，在两组都开启统计的情况下记录原生 `tick sprint` 的完整测量区间。它用于定位耗时和检查候选筛选效果。与官方原版的速度比较请使用[关闭统计的基准](bench.md)，两类结果分开保存。

| 组别 | 启动设置 | 记录内容 |
| --- | --- | --- |
| off | `-Dfpu.mode=off`，开启统计 | 逐刻耗时与已用堆。无查询挂钩，查询数据为 `null` |
| active | 默认启用，开启统计 | 逐刻耗时、已用堆及每次进入导航检查循环的更新 |

两组都传入 `-Dfpu.stats=true -Dfpu.sampleRate=1 -Dfpu.trace=false -Dfpu.species=false`。active 的诊断入口会输出 `fast=false`。逐次计时、查询 CSV 和刷新缓冲的代价可能显著影响结果，尤其在 256 活塞阵中。

## 运行

在项目根目录使用 Node.js 24 和准备正式基准时的 Java 25。`--reuse` 指向一个或多个由 `tools/bench/sprint.mjs` 生成的批次目录，要求包含 `config.json`、`rigChecks: "extended"`、未插桩的 active 配置以及 `initial-场景名`。普通 `run.mjs` 的世界缺少完整的 AI 和活塞检查。脚本继承来源批次的堆大小、活动处理器数和 Java 版本，默认使用已获 EULA 授权的 `.servers/fabric-26.4.1` 模板。传入 `--server` 可以指定相同文件内容的其他模板。

```powershell
$mod = 'build/libs/fastpathfindingupdates-fabric-26.4.1-0.6.0.jar'
$base = @('--java', "$env:JAVA25_HOME/bin/java.exe", '--mod', $mod, '--reuse', '.servers/duel06f,.servers/other06f', '--scenes', 'split,array,dense,moving,small')
node tools/bench/instrument.mjs @base --plan
node tools/bench/instrument.mjs @base --out .servers/instrument06 --warmup 1200 --ticks 6000 --pairs 5
node tools/bench/instrument-report.mjs .servers/instrument06/evidence
node --test tools/bench/instrument-test.mjs
```

`--plan` 只进行文件校验，不启动 Java 或写入结果。首次集成可以用 `--scenes split --warmup 40 --ticks 120` 做短试。脚本默认预热 1,200 刻、测量 6,000 刻、每场景一对。正式命令给出 `--pairs 5`，每对交换 off 和 active 的先后。省略 `--scenes` 时依次测试 `split,array,dense,moving,small`，应在 `--reuse` 中用逗号分隔覆盖这些场景的批次目录。多个来源包含同一场景时使用第一个。若来源批次使用不同构建，脚本提示并分别记录两个包的 SHA-256，诊断两组始终使用当前 `--mod` 指定的同一个包。

每次指定新的 `--out`。每组在独立 JVM 和存档副本中运行，串行执行，奇数对先 off，偶数对先 active。只在 `127.0.0.1:0` 监听。启服前校验服务端、库、模组、原始存档和副本文件树的哈希。预热后和测量后都核对每个区域的实体数量、`NoAI` 状态和每个活塞底座的朝向及伸出状态。存在活塞时先等待活塞头到位。计时期间继续执行同一存档的脉冲函数。

## 如何确定 6,000 刻

1. 从初始 `level.dat` 读取主世界 `Data.Time`，记作 `T0`。禁止空服暂停。服务端从第 1 刻开始，正常推进时主世界时间与服务端刻号的差始终是 `T0`。
2. 预热和测量分别向控制台一次写入 `time query gametime`、`tick sprint Nt`、`time query gametime` 三条命令。两次读数必须相同，记作 `S`。若跨刻，本轮作废。
3. 在本版专用服，`MinecraftServer.tickServer` 先增加刻号。`tickChildren` 先推进主世界时间，再经 `DedicatedServer.tickConnection` 处理控制台。此时原生刻计时数组和 `TickMixin` 的返回点记录都还没有写入。`ServerTickRateManager.checkShouldSprintThisTick` 从下一轮主循环开始扣除冲刺预算。因此测量刻号为闭区间 `[S − T0 + 1, S − T0 + N]`。
4. 原生完成报告后再次查询世界时间，必须大于 `S + N`。完成场景核查后再次查询并停服。最终存档 `Data.Time` 减去 `T0` 必须与全程逐刻 CSV 行数相同，刻号须从 1 连续递增。预热和收尾普通刻原样保留，在统计时排除。`tick query` 的最近样本量单列，分位数使用全部测量刻。

## 复核证据

`instrument-report.mjs` 只读取 `evidence` 即可重新校验和计算。归档保留来源和执行参数、原世界文件清单及哈希、初始和结束存档元数据、场景检查函数、完整控制台日志及逐行 CSV 的 gzip 文件。活塞阵可能产生大量原始行，查询 CSV 会流式处理。每次运行的未压缩日志也保留在 `--out` 的对应试验目录。

- `runs.ndjson` 逐轮记录命令、哈希、全部游戏时间标记、首末测量刻号及前后各排除多少刻。`summary.json` 按场景和配对保存均值及最近秩 P50、P95、P99。`changePercent` 为 `(active / off − 1) × 100`，负值表示这次诊断的数值下降。
- `fpu-ticks.csv.gz` 的 `msptNanos` 是 `tickServer` 入口至返回点的耗时，汇总时除以一百万得到毫秒。`usedBytes` 为 JVM 当刻 `totalMemory() − freeMemory()`，可以观察堆占用与峰值。该值无法直接推导分配速率、常驻内存或模组自身的内存增量。
- `fpu-queries.csv.gz` 保留候选前集合大小、候选数、实际判定数、判定命中并进入重算的次数，以及维护、查找、排序、判定、重算五阶段的纳秒数。重算次数不代表成功找到新路径。`queries.sums` 和 `queries.mean` 分别为测量区间总数和每次更新的均值。校验按世界追踪连续查询序号，允许嵌套查询先结束。`moving` 无活塞，active 测量区间应有零次更新。

若日志提示 `Sprint command straddled two game ticks`、实验中断或数据不一致，请检查对应试验的 `console.log`。只汇总全部配对均通过校验的批次。

## 公开记录与本机记录

`instrument-public.mjs` 在本机先验证完整记录、存档和日志，再导出供复算的最小集合。只保留刻号、时间标记、原始计时与查询值、摘要和哈希。查询 CSV 按最多 125,000 条一份拆开，每份各有一行表头。发布目录不含世界文件或完整控制台。没有原始存档时仍可从标记和连续刻号复算统计值，无法独立读取存档中的 `Data.Time`。

```powershell
node tools/bench/instrument-public.mjs .servers/instrument06/evidence build/instrument-public
node tools/bench/instrument-public.mjs build/instrument-public
```

公开导出还生成 `aggregate.json`，按场景、模式合并所有命令测量窗口内的原始刻，重算每刻耗时和已用堆的 P50、P95、P99。每次更新的平均候选数、精确判断数和各阶段耗时按查询总量加权。逐对报告、逐刻采样和分卷的原始查询均可单独复核。

## 同一场景的长时间影子核对

加上 `--shadow` 后只启动影子组，原循环对全体执行一次真实判定，索引计划只参与命中和顺序校验。每个场景使用与计时试验相同的初始存档，预热和正式区间长度一致。启动会检查导航挂钩、关闭的额外 AI 与碰撞优化、启用的统计和列筛选。该组只用于正确性核对，不参与任何速度比较。

```powershell
node tools/bench/instrument.mjs @base --out .servers/longShadow06 --warmup 1200 --ticks 6000 --pairs 1 --shadow
node tools/bench/instrument-report.mjs .servers/longShadow06/evidence
node tools/bench/instrument-public.mjs .servers/longShadow06/evidence build/longShadow06
```

影子组的每条查询都必须满足 `checks == size`，且实际命中数不能超过候选数。非索引回退时还要求候选数等于全量。逐次查询的序号、时间顺序、原始命中与预期顺序不符合时都会导致校验失败。预热及收尾区间的查询和重算次数另列为 `outside`。

## 已结束试次的归档与续跑

试验进程退出后才整理统计文件。若文件暂时被占用，脚本每秒再试一次，最多重试 60 次。若已保存退出但尚未压缩归档，可用同一条命令增加 `--resume`。脚本会重核已有配置、初始存档、JAR、已完成的每次测量及控制台时间标记，保留已通过的记录。未正常关服、日志不完整、已有部分压缩文件或配置不符的批次会停止，不能把未完成的测量混入报告。正在使用的 CSV 应等服务器关闭、归档成功后再单独读取。

本次诊断的 `array-3-active` 在游戏正常退出后遇到 Windows 的 `EBUSY` 文件占用。用上述流程重核 15 条先前记录后，从原始日志、存档和两个完整 CSV 归档该次测量。该行 `recovery` 字段标识命令清单来自固定脚本，并经日志核对。世界时间从 61 到 7297，逐刻数据共 7,236 行，其中第 1,229–7,228 刻用于统计，测量区间有 1,536,000 次查询。没有用新一轮替换该次结果。

## 关闭模组统计的完整分位数

另有一组官方原版与默认 FPU 双端测试，沿用[整服测试](bench.md)的游戏、Java、存档和场地检查，额外在两边加载同一个只读探针。它使用游戏内置 `tickTimes` 记录，不启用模组统计或查询回调。这里两个进程同时启动，各自就绪后直接开始预热和计时。这样预热较快的进程不会为了等另一侧而多运行数秒。启动先后交替，计时区间可能只部分重叠。

```powershell
./tools/bench/window.ps1
$jar = 'build/libs/fastpathfindingupdates-fabric-26.4.1-0.6.0.jar'
node tools/bench/sprint.mjs --java "$env:JAVA25_HOME/bin/java.exe" --mod $jar --out .servers/full06 --reuse .servers/worlds06 --warmup 1200 --ticks 6000 --pairs 5 --scenes 'split,array,dense,moving,small' --modes 'vanilla,active' --lanes auto --profile window
node tools/bench/sprint-window-report.mjs .servers/full06 build/full06
node tools/bench/sprint-window-report.mjs build/full06
node tools/bench/census.mjs .servers/full06
```

在同一刻内发出起止时间查询、下一刻开始取样的调度命令和 `tick sprint`。第一帧在加速的第一刻内读取前一个已完成刻的历史。之后每隔 40 刻读取一次，最后一帧包含最后一个测量刻。验证两次命令时间一致、每次采样相距 40 刻、环中只有相应连续区间被改写。本机读数探针不会更改类、安装字节码变换或打开远程 JMX。主结果取全部样本，另算去掉所有取样刻后的分位数。将从环中反推的起始槽与初始存档世界时间和开始命令所在游戏刻再交叉核对。两组均有采样开销，与无探针对照分开存放。采样间隔是 40 刻，可能与活塞周期同相，去掉采样刻仅作为敏感性检查。
