# Forge、NeoForge 与对照模组

## 在隔离目录安装

在项目根目录的 Windows PowerShell 7 中运行。安装脚本读取 `JAVA17_HOME`、`JAVA21_HOME`、`JAVA25_HOME`，也可以逐次传入 `-JavaHome`。未配置时会检查 PATH 中的 Java 版本。检查字节码需要带 `javap` 的 JDK 25。

```powershell
foreach ($mc in '1.20.1','1.21.1','26.1.2','26.4.1','26.4') {
    ./tools/loaders/install.ps1 -Minecraft $mc
}
./tools/loaders/inspect.ps1 | Export-Csv .cache/loaders/check.csv -Encoding utf8
./tools/loaders/controls.ps1
```

[安装脚本](../tools/loaders/install.ps1)校验官方安装器的 SHA-256、Mojang 服务端和映射的 SHA-1。它先从本地 Gradle 缓存和可选的 `-LibraryCaches` 目录按摘要匹配依赖，再由官方安装器完成安装。缓存位于 `.cache/loaders/`，每个目标安装到 `.servers/<加载器>-<游戏版本>/`。脚本只执行 `--installServer`，不会启动游戏或写入 EULA 同意值。

| Minecraft | 安装器 | 本次 Java | 专用服务器参数文件，相对安装目录 |
| --- | --- | --- | --- |
| 1.20.1 | Forge 47.4.10 | Microsoft 17.0.8+7 | `libraries/net/minecraftforge/forge/1.20.1-47.4.10/win_args.txt` |
| 1.21.1 | NeoForge 21.1.268 | Oracle 21.0.12.1 | `libraries/net/neoforged/neoforge/21.1.268/win_args.txt` |
| 26.1.2 | NeoForge 26.1.2.130 | Oracle 25.0.5.0.3 | `libraries/net/neoforged/neoforge/26.1.2.130/win_args.txt` |
| 26.4.1 | NeoForge 26.4.1.0-beta | Oracle 25.0.5.0.3 | `libraries/net/neoforged/neoforge/26.4.1.0-beta/win_args.txt` |
| 26.4 | NeoForge 26.4.0.34-beta | Oracle 25.0.5.0.3 | `libraries/net/neoforged/neoforge/26.4.0.34-beta/win_args.txt` |

五个官方安装器均完成补丁写入。空载预检查中，Forge 1.20.1 的 `--initSettings nogui` 正常退出。NeoForge 1.21.1 与 26.1.2 在空目录先检查 EULA 并提前退出，26.1.2 的 FML 还会报告找不到服务器线程。这个阶段未进入世界。测试启动时应使用已获授权的隔离服配置，切换到目标安装目录，命令形如 `& "$env:JAVA17_HOME/bin/java" -Xmx2G '@libraries/net/minecraftforge/forge/1.20.1-47.4.10/win_args.txt' nogui`。实际装载模组的结果需单独核对。

## 补丁后字节码

[逐目标实测记录](../tools/loaders/verified.csv)包含安装产物 SHA-256 与四个调用的字节码偏移量。[检查脚本](../tools/loaders/inspect.ps1)读取安装器输出，1.x 按补丁包、重映射基础包的顺序查找类，26.x 直接使用 `minecraft-server-patched`。完整反汇编保存在 `.cache/loaders/<目标>.javap.txt`。可传 `-Minecraft 1.20.1` 单独检查。方法数量、关键调用次数、顺序或描述符不匹配时会报错。

| 目标 | 集合迭代器 | 获取导航 | 精确判断 | 重算 |
| --- | ---: | ---: | ---: | ---: |
| Forge 1.20.1 | 78 | 109 | 117 | 174 |
| NeoForge 四个目标 | 86 | 117 | 125 | 182 |

* Forge 的入口为 `m_7260_`，读取 `f_143246_`，调用 `Mob.m_21573_`、`PathNavigation.m_200903_` 和 `m_26569_`。四个 NeoForge 目标保留 `sendBlockUpdated`、`navigatingMobs`、`getNavigation`、`shouldRecomputePath` 和 `recomputePath` 的名称。NeoForge 1.21.1 的基础包虽带 `-srg` 后缀，这些成员使用 Mojang 名称。
* 五个目标的集合均为 fastutil `ObjectOpenHashSet`。成员由 `ServerLevel$EntityCallbacks.onTrackingStart/onTrackingEnd` 增删，Forge 对应 `m_141985_/m_141981_`。形状比较通过后才读取集合，命中依次加入列表，重算阶段独立迭代该列表。写入重入标志的三处指令覆盖开始、正常清理和异常清理。NeoForge 的 `PathTypeCache.invalidate` 位于形状比较前。
* 精确判定以导航所属生物的双精度坐标和路径末节点的整数坐标求中点。剩余节点数先做整数减法再转 double。方块坐标各加 0.5，严格小于半径平方才命中。检查覆盖延迟标志、路径为空、结束、节点数、坐标类型及比较指令。
* 本表覆盖加载器提供的字节码。其他模组应用 Mixin 后的变换以及性能需在实际运行中另验。

## 用发布包检查链接

先构建十个发布包并准备对应的服务器目录。Fabric 1.x 需要由 Loader 0.20.1 生成的 `.fabric/remappedJars/minecraft-<版本>-0.20.1/server-intermediary.jar`，优先读模板目录，也可读取 `.servers` 下的试跑或基准副本。Fabric 26.x 使用解包的 `versions/<版本>/server-<版本>.jar`。在项目根目录用 JDK 25 运行，ASM 来自 Gradle 构建时校验过的依赖。

```powershell
./gradlew.bat build auditPorts
node tools/release-check.mjs --record
```

[离线检查器](../tools/loaders/Audit.java)在 `auditPorts` 中先写入 `build/loader-audit.csv`。其余四项检查分别输出 AI、网格、待重算列表和写入点的记录。第二条命令先核对全部十个 JAR 的摘要、变换次数和差分结果，再刷新[链接记录](../tools/loaders/links.csv)、[写点记录](../evidence/mutations/negatives.csv)和[版本归档](../evidence/build/0.6.0/)。两步都只读取本机游戏类。

* 十个 JAR 均解析了发布包的游戏类型、直接调用的游戏方法、字段、六个基础 Mixin 目标与两个 `@Shadow` 字段。所有版本还检查行为遍历、工作地点竞争、GateBehavior、记忆条件、碰撞及形状网格六个按环境加载的 Mixin。26.x 的 Brain 需要三个 `@Shadow` 字段，1.20.1 和 1.21.1 需要两个字段及独立的 `LegacyMemoryMixin`。体素形状另有一个只读网格字段。逐包核对注册与清空入口、覆盖方法签名、碰撞和行为变换的锚点数，并验证重复变换会遭拒绝。检查覆盖访问权限、静态属性、描述符、Shadow 的 final 标志和白名单生物的导航继承关系。
* 每包 `tickServer(BooleanSupplier)` 或对应映射方法唯一。入口各一处，1.x 有一个正常返回位置，26.x 有两个。返回位置数表示字节码中的分支数量。
* 检查器分别加载每包中的 `LoopHooks`，对真实服务器类的内存副本运行注入，分别验证默认路径的一个 `Query.fast` 调用和诊断路径的五个 `Query` 调用。`MutationHooks` 在实体、集合回调、导航、路径中分别核对 3、2、5、5 或 6 处写入，要求每处写入后紧邻正确层级的失效调用。分别检查成员、路径、几何信息失效方法的映射。另外在副本上删除或复制一次迭代器调用。所有十包都拒绝了这两种错误，共 20 次负向验证。这里只验证静态链接和独立变换，不覆盖完整的 Mixin 加载流程。

* [GateAudit](../tools/loaders/GateAudit.java)核对两种行为启动策略、打乱后的遍历、行为记忆前提和原版回退。[ShapeAudit](../tools/loaders/ShapeAudit.java)用实际游戏类检查规则网格与原方法的结果。[PendingCheck](../tools/loaders/PendingCheck.java)对原循环和两种查询路径进行栈检查，保留原异常范围。[MutationNegative](../tools/loaders/MutationNegative.java)逐个破坏写点、重复应用并检查移除后的清理回调。

## 对照组

[锁定清单](../tools/loaders/controls.json)来自 [Canary](https://modrinth.com/mod/canary/versions) 与 [Lithium](https://modrinth.com/mod/lithium/versions) 的 Modrinth 发布信息。[下载脚本](../tools/loaders/controls.ps1)对每个 JAR 校验 SHA-512，写入 `.cache/compat/<加载器>-<游戏版本>/`。可传 `-Target fabric-26.4.1`。实际校验通过 10 个目录、8 个不同文件。对照 JAR 独立保存，不随本模组发布。

| Minecraft | Forge / NeoForge | Fabric |
| --- | --- | --- |
| 1.20.1 | [Canary 0.3.3](https://modrinth.com/mod/canary/version/lauzXB0n) | [Lithium 0.11.4](https://modrinth.com/mod/lithium/version/iEcXOkz4) |
| 1.21.1 | [Lithium 0.15.4](https://modrinth.com/mod/lithium/version/DDUrRVCA) | [Lithium 0.15.4](https://modrinth.com/mod/lithium/version/N08Z8wog) |
| 26.1.2 | [Lithium 0.24.7](https://modrinth.com/mod/lithium/version/eZ0KJiEA) | [Lithium 0.24.7](https://modrinth.com/mod/lithium/version/Oqq8TOAV) |
| 26.4.1、26.4 | [Lithium 0.27.1](https://modrinth.com/mod/lithium/version/pdf2OfgE) | [Lithium 0.27.1](https://modrinth.com/mod/lithium/version/8yeb3Imo) |

Canary 需要 Forge 47 以上。Lithium 的 Fabric 包对 Loader 的最低要求分别为 0.12.11、0.15.1、0.15.1、0.20.1。26.4 系列还要求 MixinExtras ≥ 0.5.5，实测 Fabric Loader 0.20.1 已内置 0.5.5。上述组合无需另装其他模组。各包均含 `entity/inactive_navigations`，Fabric 1.20.1 的类为 `ServerWorldMixin`，其余为 `ServerLevelMixin`。逐包用 `javap -p -v` 检查该类，八个不同 JAR 均声明对目标循环 `java/util/Set.iterator()Ljava/util/Iterator;` 的 `@Redirect`。

比较时给相同的世界副本分别配置空模组目录、仅对照、仅本模组及两者共装。共装时检查日志中的 `yielding navigation loop to`，确认本模组让出导航循环。共装旁路只验证兼容性，不能据此声称有叠加收益。

[PWT 的参考版本](https://github.com/tianhangj/PWT-Carpet-Addition/blob/2ebbd68c104b4d3e058dc0494238de35b6691fb4/src/main/resources/fabric.mod.json)声明 `pwt-carpet-addition`、Minecraft `~26.1`，并需要 Carpet ≥ 26.1。查验时[其 GitHub 发布页](https://github.com/tianhangj/PWT-Carpet-Addition/releases)没有发布包。[Vanadium 的参考版本](https://github.com/synsejse/Vanadium/blob/a413ce03049e9c45580ce202de16a2d879a212ef/src/main/resources/fabric.mod.json)声明 Minecraft 26.3，依赖 Lithium 且关闭它的 `inactive_navigations`。这两者未列入上面的二进制对照清单。
