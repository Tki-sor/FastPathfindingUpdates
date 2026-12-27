# Fast Pathfinding Updates

Minecraft Java 逻辑服务端的寻路更新优化模组。碰撞形状变化时缩小导航候选集，保留游戏的精确判定、先收集再重算的顺序和 A*。十个目标均支持 AI 遍历和碰撞优化，可安装在专用服和单机实例中。没有客户端类、网络包或额外模组依赖。

**0.6.0 安装即启用。** 把匹配的 JAR 放入 `mods` 并重启，升级时请替换旧包。无需添加 JVM 参数。普通启动日志会显示 `mode=ACTIVE stats=false`，不写统计或追踪文件。可用 `-Dfpu.mode=off` 临时停用，或用 `-Dfpu.mode=shadow -Dfpu.stats=true` 在测试服核对名单。

## 涵盖哪些生物

村民、动物和怪物都可能受益。26.4.1 Fabric 已实测僵尸、骷髅、苦力怕、蜘蛛、洞穴蜘蛛、蜜蜂、牛、鹦鹉、鳕鱼和村民。先看生物是否在当前服务端世界的 `navigatingMobs` 集合内，再检查导航类型、路径和容器是否安全。玩家、掉落物等不属于该集合。只装本模组时，普通矿车上的乘客也能接受筛选。其他骑乘、自定义导航或无法确定安全的组合会保留原循环。详见[按版本审核的名单](docs/vanilla.md)和[十种生物和换乘实测](docs/results.md#单机和生物覆盖)。

## 构建与安装

构建需要 JDK 25 和 curl。在项目根目录运行 `./gradlew.bat build`，Linux 或 macOS 用 `sh gradlew build`。指定单个目标可运行 `./gradlew.bat jar-forge-1.20.1`。只将下表一个匹配的 JAR 放入服务端或单机实例的 `mods`。Fabric 使用 Loader 0.20.1。

| 游戏 | 游戏 Java | Forge 或 NeoForge | Fabric |
| --- | ---: | --- | --- |
| 1.20.1 | 17 | Forge 47.4.10<br>`fastpathfindingupdates-forge-1.20.1-0.6.0.jar` | `fastpathfindingupdates-fabric-1.20.1-0.6.0.jar` |
| 1.21.1 | 21 | NeoForge 21.1.268<br>`fastpathfindingupdates-neoforge-1.21.1-0.6.0.jar` | `fastpathfindingupdates-fabric-1.21.1-0.6.0.jar` |
| 26.1.2 | 25 | NeoForge 26.1.2.130<br>`fastpathfindingupdates-neoforge-26.1.2-0.6.0.jar` | `fastpathfindingupdates-fabric-26.1.2-0.6.0.jar` |
| 26.4.1 | 25 | NeoForge 26.4.1.0-beta<br>`fastpathfindingupdates-neoforge-26.4.1-0.6.0.jar` | `fastpathfindingupdates-fabric-26.4.1-0.6.0.jar` |
| 26.4 | 25 | NeoForge 26.4.0.34-beta<br>`fastpathfindingupdates-neoforge-26.4-0.6.0.jar` | `fastpathfindingupdates-fabric-26.4-0.6.0.jar` |

构建文件在 `build/libs/`，每包只声明一个游戏版本。26.4.1 和 26.4 分包，请按完整版本号选择。可按[校验值](evidence/build/0.6.0/SHA256SUMS)确认文件。运行时链接审计见 [links.csv](tools/loaders/links.csv)。`./gradlew.bat distribution` 将源码、证据和十个模组包归档到 `build/distributions/`。

## 配置

| JVM 属性 | 默认值 | 作用 |
| --- | --- | --- |
| `fpu.enabled` | `true` | 设为 `false` 禁用全部挂钩，包括计时 |
| `fpu.mode` | `active` | `off` 保留原循环。 `observe` 记录原始遍历。 `shadow` 对照真实命中及顺序。 `active` 启用候选迭代 |
| `fpu.index` | `true` | 设为 `false` 关闭 shadow 和 active 的导航挂钩，保留 observe 能力 |
| `fpu.brain` | `true` | 行为遍历、工作地点竞争检查与记忆槽位查找，仅限下述环境 |
| `fpu.collisions` | `true` | 增量碰撞游标与按需形状创建，仅限下述环境 |
| `fpu.columns` | `true` | 连续更新同一方块列时再检查水平距离，保留边界和不确定成员 |
| `fpu.pending` | `true` | 第一次命中时才分配本次更新的待重算列表 |
| `fpu.shapes` | `true` | 在碰撞优化开启时，直接比较受支持的规则网格 |
| `fpu.requirements` | `true` | 在行为优化开启时，复用不可变记忆条件的遍历顺序，逐项读取当前状态 |
| `fpu.species` | `false` | 仅与 `fpu.stats=true` 一起启用，按实际生物类和导航类分列计数 |
| `fpu.grid` / `fpu.maxBuckets` | `32` / `64` | XZ 网格边长和单条目覆盖上限，超过上限进入全局候选 |
| `fpu.threshold` | `32` | active 下小集合直接用原循环 |
| `fpu.baseline` | `false` | 强制使用稀疏索引，按全量原序过滤并对比排序成本 |
| `fpu.stats` | `false` | 采集逐刻耗时和查询 CSV。单独配合 off 只计时 |
| `fpu.trace` | 仅 observe 且未开 stats 时开启 | 记录有序的成员和导航身份，短期诊断使用 |
| `fpu.sampleRate` | `1` | 查询每 N 次记录一次，不跳过影子验证，逐刻 CSV 不抽样 |

**额外优化的范围**　十个目标都在只安装 FPU、启用 active 和索引、关闭 baseline 时加载 AI 和碰撞优化。单机进程中两端共用的类也会使用这些实现。如果装有其他模组（包括单独安装的 Fabric API），这两项和同刻复用会自动停用。可分别用 `-Dfpu.brain=false` 和 `-Dfpu.collisions=false` 关闭。详见[热点分析和等价性验证](docs/hotspots.md)。

0.6.0 在方块更新时进一步筛选同列候选，延迟分配重算名单，减少规则碰撞形状比较的中间对象。行为启动保留洗牌后的原序和短路规则。每个保留的候选仍执行游戏原判定。成员移除时会释放相关索引引用。

**关闭统计的整服实测**　26.4.1 Fabric 只装本模组，对照官方原版。两种起跑方式各测五对，每轮 6,000 刻，普通双村庄和 256 活塞阵均为 10/10 更快。同步起跑累计用时分别减少 26.3% 和 36.0%。为排除等待时的额外预热，又让双方各自就绪就开始，分别减少 21.9% 和 27.4%。另用两边相同的只读探针采集完整 30,000 刻，双村庄 P99 从 16.46 降到 13.63 毫秒，活塞阵从 63.21 降到 46.51 毫秒。重负载下仍无法保证 20 TPS。详见[逐轮结果和测试条件](docs/results.md)。

**功能验证**　十个目标的默认启动、共存和影子校验均通过。跨版本 4,680 次影子核对未发现漏判或乱序。26.4.1 Fabric 另完成[长时间原循环核对](docs/results.md#同存档的完整原循环核对)，覆盖 1,757,200 次更新、463,567,200 次原判定，同样没有发现差异。

启动时识别 Lithium、Canary、Radium、PWT 和 Vanadium 并让出导航挂钩。没有与这些模组叠加加速的实测依据。第三方对原版类体的未识别改写和异步写入不在安全证明范围内。详见[原版审核](docs/vanilla.md)、[索引原理](docs/index.md)与[兼容说明](docs/loaders.md)。

## 验证

- [构建、映射和实服验证步骤](docs/build.md) · [实服矩阵](evidence/matrix-0.6.0/summary.csv) · [运行记录和启动参数](evidence/matrix-0.6.0/runs.json)
- [无统计性能对照和功能测试](docs/bench.md) · [短测和原始数据](evidence/bench/README.md) · [测试重试记录](evidence/matrix-0.6.0/retried.json)
- [10 万事件差分回放](docs/index.md) · [Java 17](evidence/build/0.6.0/java17.txt) · [Java 21](evidence/build/0.6.0/java21.txt) · [Java 25](evidence/build/0.6.0/java25.txt)

影子模式在首次差异时停止该世界的索引并写入 `logs/fpu-mismatch-*.csv`。运行 `./gradlew.bat replaySnapshot '-Psnapshot=日志文件路径'` 重放候选计划。仓库中的 `src/test/resources/geometry.csv` 是测试夹具，未发生真实差异。
