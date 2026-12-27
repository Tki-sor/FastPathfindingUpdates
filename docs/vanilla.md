# 原版服务端字节码审核

在仓库根目录用 JDK 25 运行 [Vanilla.java](../tools/audit/Vanilla.java)。工具使用 `java.lang.classfile` 读取本地 JAR，不启动游戏。输入文件由构建准备步骤提供。

| 适用范围 | 文件 |
| --- | --- |
| 所有版本 | `.cache/mc/META-INF/versions/<version>/server-<version>.jar`，原版服务端捆绑包中的内层 JAR |
| 1.20.1、1.21.1 | `.cache/mc/<version>.txt`，Mojang 服务端映射 |
| 1.20.1、1.21.1 Fabric | `.cache/mc/<version>/mappings/mappings.tiny`，Fabric intermediary 映射 |

```powershell
java -Xmx256m tools/audit/Vanilla.java
java -Xmx256m tools/audit/Vanilla.java --describe 1.20.1
```

首条命令按 1.20.1、1.21.1、26.1.2、26.4.1、26.4 顺序审核，成功后生成每版 `versions/<version>-mobs.txt` 和 `versions/<version>-navigations.txt` 及 `versions/<version>-passive-vehicles.txt`，并生成前两版各自的 `-fabric-mobs.txt` 与 `-fabric-navigations.txt` 与 `-fabric-passive-vehicles.txt`。每行是一个具体类的全限定名。旧版 Fabric 的对应行使用 intermediary。第二条命令仅打印指定版本的指令和摘要，不写名单。审核其他版本时可替换或追加版本号。

## 审核结果

| 版本 | 允许的具体 Mob 类数 | 导航类型数 | PathFinder 创建节点列表 | 原始摘要 |
| --- | ---: | ---: | --- | --- |
| 1.20.1 | 79 | [10](../versions/1.20.1-navigations.txt) | Guava `Lists.newArrayList()` | [1.20.1](../evidence/vanilla/1.20.1.txt) |
| 1.21.1 | 82 | [10](../versions/1.21.1-navigations.txt) | Guava `Lists.newArrayList()` | [1.21.1](../evidence/vanilla/1.21.1.txt) |
| 26.1.2 | 89 | [12](../versions/26.1.2-navigations.txt) | Guava `Lists.newArrayList()` | [26.1.2](../evidence/vanilla/26.1.2.txt) |
| 26.4.1 | 91 | [12](../versions/26.4.1-navigations.txt) | `new ArrayList` | [26.4.1](../evidence/vanilla/26.4.1.txt) |
| 26.4 | 91 | [12](../versions/26.4-navigations.txt) | `new ArrayList` | [26.4](../evidence/vanilla/26.4.txt) |

所有版本的 `ServerLevel` 均将 `navigatingMobs` 初始化为 fastutil `ObjectOpenHashSet`。内部类 `EntityCallbacks` 在跟踪开始和结束时分别添加、移除成员。`sendBlockUpdated` 中有一个从该字段获取迭代器的调用点，按字节码顺序各有一处 `getNavigation`、`shouldRecomputePath` 和 `recomputePath`。这些数量指静态调用点。运行时判定和重算次数由集合成员与谓词结果决定。

五版受检的 24 个方法归一化后得到同一个 SHA-256 指纹 `2390c7e58e12d024be1f73b13e3eebed8b09fa8d69d56574c50d79ac940f81af`。指纹覆盖操作码、成员引用及其描述符、常量、局部变量槽和分支目标，排除调试信息和常量池编号。方法指纹变化、调用点缺失或重复、关键字段类型不匹配会中止名单生成。先用 `--describe` 复核差异和更新测试，再决定是否修改工具中批准的指纹。

## 为什么还要检查运行时类型

- 名单只收录具体 Mob 子类。沿各自的继承链，工具排除覆盖 `getNavigation`、`isPassenger`、`getControlledVehicle`、`getVehicle` 或坐标读取方法的类型。原版 `getNavigation` 在控制坐骑时会改为读取坐骑导航。游戏接入层遇到导航所属生物不匹配时回到原循环。
- 乘客只有一个例外。在确认上下车写入均已受监控时，普通矿车的乘客可以用自己的导航接受筛选。五版原版以及十个目标中，`Entity.getVehicle` 直接读取当前载具，普通矿车准确继承 `Entity.getControllingPassenger` 的常量空返回值。此时 `Mob.getNavigation` 不会递归去读载具的导航。比较精确载具类型，其他矿车、船、生物坐骑以及未监控环境都走原循环。上下车立即使成员名单失效。
- 导航类和生物类都要求游戏类加载器和二进制类名精确匹配。除地面、飞行、水下和两栖导航外，五个版本还审核了攀墙导航以及蜜蜂、青蛙、海龟、炽足兽和监守者的专用类。26.x 增加幼年快乐恶魂和`Creaking`的专用类。蜘蛛与洞穴蜘蛛共享 `WallClimberNavigation`。这些类均继承 `PathNavigation` 的 `shouldRecomputePath`、`getPath` 和 `recomputePath`，没有额外的路径和延迟重算字段写入。分别核对了五版原版及十个加载器的父类链。完整名单见上表。遇到未知导航，即使它继承了受支持的类，整个查询仍然回退。
- 原判定先排除延迟重算、空路径、已结束路径和零节点路径。它读取路径末节点三个 `final int` 坐标与导航所属生物的双精度坐标，逐轴相加除以二。半径由节点数减去下一节点下标得到。`Vec3i` 在三轴各加 0.5 后计算距离平方，用严格小于与半径平方比较。`BlockPos` 和 `MutableBlockPos` 均未覆盖相关六个几何方法。
- `Path.getEndNode`、`getNodeCount` 和 `isDone` 都会调用路径内部列表。接入层要求路径精确类型为 `Path` 且列表精确类型为 `ArrayList`，以避开自定义列表的虚调用。空路径本次不可能命中。路径字段写入后重新读取。

以上审核只针对未经加载器和模组变换的原版字节码。它不能证明其他模组没有改写这些方法，也不能证明异步改写、运行时映射、服务器性能或补丁包兼容性。上述名单与指纹均需结合实际平台的变换检查和运行记录使用。

## 同刻复用的写入覆盖

在已安装各加载器的环境中运行 `java -Xmx384m tools/audit/Mutations.java`。该工具使用 JDK 25 逐类检查字段读写和集合访问，保留[五版原版和十个目标的记录](../evidence/mutations)。发布包安装写点时独立核对描述符与数量。每个写点完成后立即使相关层的标记失效，避免等待整个方法返回时漏掉中途的嵌套更新。

| 目标 | 监控操作 | 每个目标的写点数 |
| --- | --- | ---: |
| Entity | 移动与传送共用的 position 写入，上下坐骑的 vehicle 写入 | 3 |
| ServerLevel$EntityCallbacks | 对 navigatingMobs 的 add 和 remove，包括成员数不变的替换 | 2 |
| PathNavigation | moveTo 两处、recomputePath 两处、stop 一处路径写入 | 5 |
| Path | nextNodeIndex 写入、替换节点、截断列表 | 1.20.1 为 5，其他为 6 |

成员或骑乘写入使全部标记失效。路径字段写入只使路径和几何标记失效。实体位置、路径下标和节点列表写入仅使几何标记失效。所有路径共享几何标记，能覆盖复制路径后仍引用同一节点列表的情况。原版末节点坐标仅在构造时写入。1.x 的溺尸与 26.x 的快乐恶魂会在构造后切换导航，这两类生物在集合中时不复用核对结果。若检测到第三方模组或无法确定模组清单，也会停用复用，仅按当前集合筛选并限制每刻刷新次数。已知接管同一循环的模组仍优先旁路。异步直接修改、外部代理和未识别的类体改写未在这些检查中覆盖。

运行 `java -cp '.cache/deps/*' tools/loaders/MutationNegative.java` 可重放[写点负向测试](../evidence/mutations/negatives.csv)。对十个目标逐个删去一个写点，158 个缺失样本均被拒绝。40 次重复应用和 10 次在移除路径中插入意外控制流也均被拒绝。新版还校验移除后保留布尔返回值并立即失效，再通知原所属世界释放名单。实验只对内存副本进行。
