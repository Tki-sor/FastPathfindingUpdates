# 构建、映射与复现

## 只构建模组

使用 JDK 25，命令行要能找到 `curl`。Gradle Wrapper 固定为 9.2.1，配置了发行版校验值。Java 源码按 UTF-8 编译。Gradle 进程用 `file.encoding=COMPAT`，使 Windows 上测试进程的类路径参数文件能匹配系统代码页。

```powershell
$env:JAVA_HOME = $env:JAVA25_HOME
./gradlew.bat build
./gradlew.bat jar-forge-1.20.1
./gradlew.bat indexTest
./gradlew.bat replaySnapshot '-Psnapshot=src/test/resources/geometry.csv'
```

所有构建目标都可用 `jar-<加载器>-<游戏版本>` 选择。默认构建包含自动化测试和十个独立 JAR，目标文件在 `build/libs/`。首次构建需下载编译依赖，已校验的缓存可供离线重建。Gradle 不将 Minecraft、加载器、ASM、Mixin 或测试库打入模组。交付目录中的每个模组都只使用游戏和对应加载器自带的运行库。

### 复核交付压缩包

在 Git 工作区根目录使用 JDK 25。归档不含游戏文件、世界、运行目录、飞行记录或本机启动参数文件。校验程序逐个比对压缩包与 Git 跟踪的工作区文件，还会核对十个模组 JAR 和 `evidence/build/SHA256SUMS`。有缺失、额外文件、重复文件或内容差异就报错。

```powershell
./gradlew.bat distribution
& "$env:JAVA25_HOME/bin/java.exe" tools/VerifyDistribution.java build/distributions/fastpathfindingupdates-0.6.0.zip
```

### 版本适配

共享源码以官方 26.1.2 专用服签名为编译接口，JDK 25 使用 `--release 17`，同一份核心代码可以在三个游戏 Java 版本运行。[Pack.java](../tools/pack/Pack.java) 只对模组类重写链接引用。它也生成 FML 入口标记、加载器元数据、选择器与当前版本的白名单。生成入口只含标准的 `@Mod` 和无参构造函数。

- Forge 1.20.1 以官方类名配合 SRG 成员名，Fabric 1.20.1 和 1.21.1 使用 intermediary，NeoForge 和 26.x Fabric 使用官方名。映射文件和名单已存入 [versions](../versions)，普通构建不需要十份已安装的游戏。
- [resolve.mjs](../tools/resolve.mjs) 从官方服务端映射、Fabric tiny 和 MCPConfig joined.tsrg 提取使用到的链接。它会在缺少符号时中止。旧版只提供生产命名空间，未提供 Loom 或 ForgeGradle 的开发运行配置。
- 0.6.0 按版本选择 Brain 的记忆实现。1.20.1 和 1.21.1 会移除依赖 `MemorySlot` 的字段和方法，并将行为注册定位到 `addActivityAndRemoveMemoriesWhenStopped`。26.x 直接使用槽位和 `addActivity`。碰撞计算分别匹配 Entity 和 CollisionContext 两种构造签名。所有符号在打包时转换到目标命名空间。
- [原版审核](vanilla.md)逐版验证辅助方法的字节码以及具体生物继承链。[加载器审核](loaders.md)另对补丁后的真实类、混淆符号、注入基数、字段访问与包内引用做核验。修改源码、升级依赖后应重新运行，不应将编译成功当作跨版本验证。

## 从头准备实服

复现工具使用 Node.js 22+、PowerShell 7、Java 17/21/25。把 `JAVA17_HOME`、`JAVA21_HOME`、`JAVA25_HOME` 分别指向对应 Java 的根目录，其中 25 要有 JDK 工具。以下命令从仓库根目录执行。

```powershell
$env:JAVA_HOME = $env:JAVA25_HOME
node tools/setup.mjs
node tools/resolve.mjs
& "$env:JAVA25_HOME/bin/java" -Xmx256m tools/audit/Vanilla.java
foreach ($v in '1.20.1','1.21.1','26.1.2','26.4.1','26.4') {
    ./tools/loaders/install.ps1 -Minecraft $v
}
./tools/loaders/controls.ps1
./tools/loaders/inspect.ps1
./gradlew.bat build
node --test tools/bench/test.mjs tools/bench/port-summary-test.mjs tools/bench/instrument-test.mjs
```

`setup.mjs` 校验下载的官方捆绑包并解开内层专用服，建立 `.servers/fabric-<游戏版本>/`。Forge 和 NeoForge 由各自的安装器生成目录。控制组的 Lithium 与 Canary 保存在 `.cache/compat/`。这些脚本不会修改系统 Java 或将模组安装到现有游戏。为每个服务器模板准备用户已经接受的 [Minecraft EULA](https://aka.ms/MinecraftEULA) 后才能运行下列测试。

## 专用服功能矩阵

```powershell
$env:FPU_WORKERS='2'
node tools/smoke.mjs full 'vanilla,control,default,together,shadow,active'
./gradlew.bat build auditPorts
node tools/release-check.mjs --record
./tools/verify-jvms.ps1
node tools/collect.mjs build/verified .servers/smoke-full
```

首次准备时需要先启动一次对应的 Fabric 1.x 模板，让加载器在隔离目录里生成 intermediary 缓存。上面的 `smoke.mjs` 可以完成这一步。`auditPorts` 在 `build/` 输出五份 CSV。`--record` 仅在确认要更新随源码交付的验证记录时使用。完整归档可运行 `node tools/release-check.mjs` 复核。

`full` 是新的运行名称，每次应换用尚未存在的目录名。测试目录位于 `.servers/smoke-<运行名称>/`。末尾可加一个或多个目标，例如 `node tools/smoke.mjs forge-check 'observe,shadow,active,off' forge-1.20.1`。脚本只在隔离副本启动，监听回环地址，禁用 RCON 和 Query。单个任务的控制台、JVM 参数、存档、模组和 CSV 均在子目录中。运行需要足够空间容纳服务端副本。

`vanilla` 表示仅加载器，`control` 只含已有优化，`default` 零参数验证自动启用且没有诊断文件，`together` 同样不传参数并验证共装后旁路，`shadow` 和 `active` 分别验证未缩减的单次原循环与实际筛选。`active` 只开统计并关闭追踪，省略模式参数。功能服务器先在同一次启动中建立双村庄，再执行预热和短测。统计只提取 96 个成员都在场的查询，含场景脉冲预热，不使用造村时的查询。逐次功能测试独立生成世界，不用于估算收益。

`auditLoaders` 写入 `build/loader-audit.csv`。旧版 Fabric 首次需由 Loader 生成 intermediary 服务端缓存。若仅建好空模板，可在相应目录使用匹配版本的 Java 启动 `-cp 'libs/*;server.jar' net.fabricmc.loader.impl.launch.knot.KnotServer --initSettings nogui`。26.x 需要解包的内层 JAR。审核脚本检查默认单调用、诊断的五个 Query 调用与四类写入挂钩及其签名，另在副本上验证删去或复制目标调用会被拒绝。

`collect.mjs` 用 [links.csv](../tools/loaders/links.csv) 校验模组的 SHA-256。源码改动后先比较审计结果，再将新记录更新至该 CSV。汇总器可以接收多个批次目录，同一模式和目标使用最后一条记录。它核验阶段标记、挂钩、计数、对照包、旁路情况，导出原始 CSV 的 gzip 文件、`summary.csv` 和 `runs.json`。正式交替性能实验使用[另一套独立存档回放步骤](bench.md)。

## 单机内置服复现

Windows x64，使用本地已安装的原版 1.21.1 客户端、游戏资源和 Fabric 测试模板。设置 `FPU_MINECRAFT` 和 `FPU_PRISM` 指向本地游戏目录和 Prism 根目录，`JAVA21_HOME` 指向 JDK 21。先按上文用批次名 `b` 运行 `vanilla` 生成双村庄副本，已有同一批次则复用。

```powershell
node tools/client/prepare.mjs
./tools/client/window.ps1
node tools/client/quickplay.mjs client06new --uniform-priority
```

可选的 `--uniform-priority` 仅为此次单机功能测试在客户端 JVM 内设置 `-XX:-UseThreadPriorities`，并将启动等待上限从 9 分钟提高至 30 分钟。高负载时低优先级的游戏数据转换初始化线程可能长期等不到 CPU。它不会改动系统设置或模组配置，专用服计时不使用此选项。

测试仅在 `.servers/client06new` 新建实例，禁用联机，使用本地测试玩家和静音输出。专用测试工具隐藏 GLFW 窗口，在收到 `close.request` 后走正常退出流程。测试工具不进入模组 JAR。检查进服、96 名村民、200 刻结束标记、加载日志、诊断文件和正常存档退出。只分享 `result.json`，启动命令文件包含本机路径。

## 诊断文件

- `logs/fpu-queries.csv` 每条记录附有真实集合大小、候选个数、原判定和重算次数、核对、查桶、排序、精确判定阶段和重算阶段的耗时。时间单位均为纳秒。`rosterReused` 和 `pathsReused` 表示这次刷新是否保留成员顺序、非空路径名单。`indexReused` 和 `planReused` 分别记录无需刷新几何信息、直接复用有序候选，1 表示复用。`columnPlan` 标记同列筛选。只有同时设置 `-Dfpu.stats=true -Dfpu.species=true` 才出现 `species` 一列，按实际运行时类名写入 `生物类@导航类=检查数/计划内数/命中数`。各组合以空格分隔。默认关闭。统计仅在两段原循环正常结束时写入，保留原版异常传播。日志不可写时停止诊断并报告一次。
- `logs/fpu-trace.csv` 每个元素为 `序号@成员身份哈希/导航身份哈希±`。加号表示真实命中。哈希只是诊断线索，身份去重和 shadow 使用 Java 引用相等。预发布短测旧格式的首项为实体 ID。每轮诊断生成新文件，回放工具会按轮次归档。
- `logs/fpu-ticks.csv` 为 `tickServer` 进入至正常返回的耗时与 JVM 已用堆字节数。该指标不含等下一刻的睡眠时间。诊断 CSV 的采样及输出仍有开销，影子模式和带追踪的运行只作功能校验。
- `logs/fpu-mismatch-*.csv` 记录首个差异的方块、网格、原序成员、共享身份、位置、末节点、剩余节点数、真实命中及计划序号。`replaySnapshot` 只重建筛选和名单比较，不再次执行游戏判定。原始世界的 AI 后续演化无法从单次快照重建。
