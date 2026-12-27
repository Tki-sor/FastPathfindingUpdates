# 双村庄与活塞阵的主线程热点

## 为什么继续减少导航候选仍不够

对 26.4.1 的原版专用服和 Fabric + 0.3.0 分别使用 JDK 25 Flight Recorder 采样。配置为 `settings=profile,jdk.ExecutionSample#period=2ms`，调用栈深度 96。下表只计入 Server thread 上含 `MinecraftServer.tickServer` 或 `tickChildren` 的执行样本，包括加载场景和预热期间的游戏刻。各进程同时受到其他任务、JIT 编译进度和 AI 随机行为影响。**样本占比用于定位代码，不能直接换算为提速百分比。**

| 场景及样本 | 有效样本数 | 方块更新入口 | Brain.tick | 行为两次遍历自身 | 碰撞扫描自身 |
| --- | ---: | ---: | ---: | ---: | ---: |
| [原版双村庄](../evidence/profile-0.3.0/split-1-vanilla.txt) | 6,668 | 0.345% | 59.33% | 8.20% | 7.53% |
| [0.3.0 双村庄](../evidence/profile-0.3.0/split-1-active.txt) | 7,197 | 0.264% | 58.64% | 9.59% | 9.45% |
| [原版 256 活塞](../evidence/profile-0.3.0/array-1-vanilla.txt) | 56,040 | 5.148% | 58.52% | 6.65% | 5.48% |
| [0.3.0 256 活塞](../evidence/profile-0.3.0/array-1-active.txt) | 28,242 | 1.243% | 59.38% | 8.96% | 6.06% |

方块更新一列为 `ServerLevel.sendBlockUpdated`，与 `Brain.tick` 一样计入被调用方法。行为两次遍历一列只相加 `getRunningBehaviors` 和 `startEachNonRunningBehavior` 的自身样本。碰撞一列只统计 `BlockCollisions.computeNext` 自身。各列可能相互包含。0.3.0 的 FPU 代码分别出现在 6 和 77 个执行样本中。双村庄中就算完全消除原版方块更新入口也只影响很小一部分工作。活塞阵中，这个入口有更多优化空间，但仍远小于 AI。

## 0.5.0 的优化和不变量

- 所有构建目标都将 288 个成员的场景纳入小型投影策略。几何频繁改变时优先复用仍然有效的非空路径名单，具体条件见[候选索引](index.md)。移动和游标变化不会使空引用变成非空路径。成员、顺序或路径引用发生变化后须先重新验证。
- `BrainMixin` 从每个 Brain 私有的优先级表生成按原遍历顺序排列的数组，只保留活动组边界和行为引用。原版外层是 TreeMap，内层是 HashMap，行为集合是 LinkedHashSet。内层 entrySet 和 values 的迭代次序一致。注册或清空时主动失效。每到一个组重新读活动集合，每个行为都重新检查状态，保留重复引用及所有 tryStart 调用。仍然先生成一份独立的运行中行为列表，再由原版调用 tickOrStop。
- 26.x 的 Brain 注册记忆时用 putIfAbsent 写入私有表。JOB_SITE 的非空槽位可按 Brain 缓存，未注册时下次重新查找。记忆内容、过期时间、删除与恢复均从活的槽位读取。
- 1.20.1 和 1.21.1 直接替换映射表中的 Optional。`LegacyMemoryMixin` 只复用 JOB_SITE 当前的包装对象，原版仍读取实时的过期值。在写入该键前与清空记忆时失效。任何调用方获得底层表后，永久停止该 Brain 的记忆缓存，后续重新查表。[自动化测试](../src/test/java/dev/fpu/LegacyMemoryVerificationTest.java)覆盖空值、替换、删除、清空和外部多次修改。
- 工作地点竞争检查保留原版五个函数对象，依次过滤、转换、检查存活和工作地点、裁决。每次裁决立刻生效。只有确切的 ArrayList 使用直接遍历，其他列表仍走流处理。GateBehavior 的三个扫描保留各自的原始谓词和动作，按实时打乱后的列表遍历。第二遍重新读取状态并按原条件短路。
- 碰撞迭代器把常规范围的逐格整数除法改成坐标进位，保留原版宽度、高度、终止条件和边界分类。异常维度仍用原始索引计算。每个迭代器首次需要精确相交时以原来的包围盒调用 Shapes.create，不跨迭代器复用。方块访问、形状获取、回调和精确相交测试保持原序。

上述 AI 和碰撞改动支持全部十个构建目标，要求仅安装 FPU，开启 active 与索引并关闭 baseline。内置服同样适用。碰撞和 Brain 是两端共用的类，单机进程中客户端调用这些类时也使用同一实现。启动日志应包含 `brain=true collisions=true`。其他环境沿用原版 AI 与碰撞路径。实现依赖原版私有表的写入方式和同步遍历语义，未覆盖外部 Java agent、反射改写或异步修改。shadow 对照只验证导航候选名单。

## 独立验证

构建中的 [Brain 测试](../src/test/java/dev/fpu/BrainVerificationTest.java) 在内存中对照原版和 Mixin 方法字节码，替换游戏对象边界。覆盖组内外活动变化、重复引用、状态变化、失败重试、记忆槽位和 2,000 步混合回放。注册及清空测试直接调用失效回调。其他[自动化测试](../src/test/java/dev/fpu/bootstrap)核对遍历、边界、顺序、副作用、异常以及字节码变换。编译期测试使用 26.1.2 接口，生产链接审计另读十个目标对应的专用服。实服日志确认三种字节码变换分别识别 7、6、3 处操作，并加载行为遍历优化。测试没有证明任意世界的全部游戏状态逐刻相同。

诊断命令仅为查找热点使用。将[测试步骤](bench.md)中的 `sprint.mjs` 命令加上 `--profile jfr`，去掉 `--lanes`，改用新的输出目录。用 `java tools/bench/Profile.java <每轮目录>/ticks.jfr` 导出摘要。归档保留[环境和存档摘要](../evidence/profile-0.3.0/config.json)、[原始录制哈希](../evidence/profile-0.3.0/SHA256SUMS)与热点文本。原始录制仅留在本机。正常性能报告器会拒绝带 profile 标记的批次。
