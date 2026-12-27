# 0.6.0 主线程热点与等价性检查

## 从哪些样本定位问题

用 JDK Flight Recorder 单独录制诊断服。只汇总服务端主线程中包含游戏刻的调用栈。分配采样的权重是估计字节数。不同进程有各自的 JIT、随机数和系统负载。不能把样本占比直接当成提速，也不能将这些录制并入[关闭统计的正式计时](results.md)。

1.20.1 Fabric 的场景是 96 名村民、每批 5,000 次整块石头与顶部台阶互换。预热 72 批，计时 180 批，录制还包含游戏启动后进入的其他游戏刻。只看 `ServerLevel.sendBlockUpdated` 的栈，0.5.0 中构造 `CubePointRange` 约占该入口分配采样权重的 55.37%，`DiscreteCubeMerger` 约占 11.78%。优先处理了这一段。

| 诊断包和阶段 | 入口执行样本 | 入口分配采样权重 |
| --- | ---: | ---: |
| [0.5.0](../evidence/profile-0.6.0/profile06first/profile06first-fabric-1.20.1-active-sendBlockUpdated.txt) | 250 | 715,880,992 B |
| [0.6.0 早期包，已启用规则网格](../evidence/profile-0.6.0/profile06b/profile06b-fabric-1.20.1-active-sendBlockUpdated.txt) | 48 | 71,025,984 B |

早期包还未延迟创建重算名单。它的剩余分配中，`ObjectArrayList` 本体占 40.72%，迭代器占 48.96%。这推动了后面的按需分配。两次录制的总执行样本量不同。原始录制只在本机保留，文本、录制摘要、存档和 JAR 校验值分别见[第一批](../evidence/profile-0.6.0/profile06first/summary.json)和[第二批](../evidence/profile-0.6.0/profile06b/summary.json)。

另一组[早期包开关实验](../evidence/profile-0.6.0/ablation06a/summary.json)使用同步控制台标记读取主线程 CPU 时间和分配计数。预热 96 批，随后累计 240 批。完整候选包分配 1,249 MiB，关闭规则网格时分配 1,841 MiB。空加载器分配 1,869 MiB。早期包的主线程 CPU 时间虽较少，外部计时却比空加载器更长。各开关只各跑一次，机器在运行其他任务，不能从这组数字断言单一开关的速度收益。这个测试与最终包的速度结果分开保存。

在 [NeoForge 1.21.1 的 0.5.0 双村庄录制](../evidence/profile-0.6.0/profile06first/profile06first-neoforge-1.21.1-active.txt)中，7,060 个有效执行样本有 3,534 个经过 `Brain.tick`，仅 18 个经过方块更新入口。保留已有的行为顺序优化与碰撞游标后，继续减少行为启动和条件检查的临时对象。较早的 26.4.1 录制及基础实现见[0.5.0 热点报告](hotspots-0.5.0.md)。

## 方块更新

- [形状比较](../src/main/java/dev/fpu/hot/ShapeDifference.java)只在原 `sendBlockUpdated` 的 `NOT_SAME` 调用点生效。两次形状获取、原分支、加载器补丁和早退均保留。要求两个形状都来自 `CubeVoxelShape`、网格为 `BitSetDiscreteVoxelShape`、每轴格数为 1、2、4 或 8，合并后的体积不超过 256。其他输入进入原版方法。
- 当每轴格数都是二的幂时，最小公倍数为较大格数，原版整数合并器的下标可由右移得到。先看首尾两格，只要一处不同即可确定不同。若相同，仍要遍历其余格子。每次读取当前网格，不记住上次的结论。
- [待重算列表](../src/main/java/dev/fpu/hot/PendingList.java)只属于当前方法调用。首个真实命中才构建原类型的列表，按原顺序追加导航，包括重复引用。没有命中时提供空迭代器。第二个循环、重入标志、正常清理、异常清理和原异常传播保留。嵌套更新各有独立名单。
- [导航筛选](index.md)对连续同列更新增加水平距离筛选。每个保留成员仍执行原版精确判定，原版未命中就不会触发重算。

## 行为与记忆

- [GateBehavior 启动](../src/main/java/dev/fpu/hot/GateLoops.java)在原策略打乱列表后，依照当前顺序读取每个子行为的状态。只对停止的子行为调用原 `tryStart`。`RUN_ONE` 在第一个成功后返回，`TRY_ALL` 继续尝试。其他策略或自定义容器交回原入口。
- [行为记忆前提](../src/main/java/dev/fpu/hot/MemoryRequirements.java)只对同一 Guava `ImmutableMap` 保存原序条目。每个条目仍逐次读取键、值和当前脑对象，调用原 `checkMemory`，失败立即短路。普通 Map 或无法识别的实现使用原循环。没有缓存记忆内容或检查结果。
- 基础行为表保留优先级、活动组和同一行为出现的次数。激活检查仍在每组开始时进行，每个行为都按当时状态决定是否启动。注册或清空行为会丢弃顺序表。1.x 的 JOB_SITE 引用随写入、清空和暴露底层映射而失效，26.x 只复用永久槽位。碰撞游标按原坐标和边界次序移动，只在使用精确相交时创建包围盒形状。

## 适用条件与验证边界

上述额外优化限于只安装 FPU、确认了写入覆盖、启用 active 与索引且关闭 baseline 的环境。单机中客户端和内置服共用的类也会运行相同实现。其他模组存在时停用额外优化。已知接管导航循环的模组另行旁路。可分开关闭 `fpu.columns`、`fpu.pending`、`fpu.shapes` 与 `fpu.requirements`。`fpu.brain=false` 同时停用记忆前提优化，`fpu.collisions=false` 同时停用形状比较优化。

- [形状差分](../evidence/build/0.6.0/shape-audit.csv)使用十版真实游戏类。每个目标 8,192 对，包括相同、不同和必须回退三类。签名限制下，三个 Fabric 26.x 目标在离线差分中只核验网格。其余七个目标另核验共 57,344 次含访问器的调用。十版均有真实启动验证。
- [待重算列表](../evidence/build/0.6.0/pending-check.csv)用原始、默认和带诊断三种控制流验证栈与异常范围。独立[执行用例](../src/test/java/dev/fpu/bootstrap/PendingHooksVerificationTest.java)覆盖 459 组命中、异常、重入、清理及顺序对照。
- [行为审计](../evidence/build/0.6.0/gate-audit.csv)覆盖启动策略、迭代顺序和记忆条件回退。[记忆前提用例](../src/test/java/dev/fpu/bootstrap/RequirementsHooksVerificationTest.java)在最小夹具中比较原调用与变换后调用，覆盖 1,024 种条件组合。
- 影子模式仅核对原版实际命中者、候选顺序、成员和重复次数。它不会为对照再执行一次 AI、碰撞或寻路。测试不能推出所有自定义类或任意世界状态逐刻完全相同。
