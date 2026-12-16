# STAGE A.1 — HIERARCHICAL CELL PROMOTION & MULTI-SCALE URBAN GROWTH

> 状态：**Stage A.1 离线原型完成，生产零改动，不进入 Stage B、不合并 main**。
> 分支 `prototype/v2-spatial-planning`；基线 `ab981be`（1.3.0-dev.7.12）。
> 日期：2026-12-16。

## 0. 基线核实（先回答你第五节的问题）

本地 `main` 比 `origin/main`（GitHub 远端）领先 **6 个提交**，都在 `ab981be` 上，均**未推送**。逐个确认：

| 提交 | 版本 | 内容 | 与本轮关系 |
|---|---|---|---|
| `ccb3c95` | dev.7.6 | 地形采样管线只读诊断（`CityMapTerrain`、`GroundPreparation`、`TerrainWorkQueue` 加诊断字段） | 保留 |
| `3f284de` | dev.7.8 | **地形采样管线可靠性与 UNKNOWN 语义**：`GroundPreparation` 改按位置键缓存（区块卸载/重建不再丢预报）、`CityGridPlanning` UNKNOWN 不再当永久拒绝、`CitySimTicker` 采样排队 | **关键**，基线已含 |
| `dcc85dd` | dev.7.9 | 属性翻转不再失效地形勘测（`WorldChunkSurfaceMixin` + `CityMapTerrain`） | 保留 |
| `6bc5cbf` | dev.7.10 | `/city debug territory` 可编辑领地上限（`CityCommand`、`CityRules`） | 保留 |
| `174e354` | dev.7.11 | `/api/test/state` 测试状态 API（`CityMapTerrain.testState`、`CityLand.chunkSnapshot`、`LiveCityMap` 路由） | 保留 |
| `ab981be` | dev.7.12 | Phase4 队列审计与施工码修正（`TerrainWorkQueue`、`CityMapTerrain`） | 当前基线 |

**结论**：Stage A 原型基于 `ab981be`，不是过期基线（它包含 dev.7.8 的 UNKNOWN/采样修复与 dev.7.9 的属性翻转修复）。需要你决定的是：是否先把这 6 个本地提交推到 origin/gitee（它们只在本地）。我未推送，因为它们不属于本轮原型范围。

## 1. 你选择的方案 1：Hierarchical Cell Promotion（层级单元晋升）

实现方式（与“简单跨单元聚合”的区别）：

- **单元是格子本身**（`PlanningUnit.cell`，L0..L4）。晋升 = 四个同级子单元（2×2）被**移除**，其父单元原子**加入**，父的 `rebuilt=true`。
- **内部道路不是在旧层“注销一条路”**：街道网络一直是从已提交单元的**外边界**派生的（`CityPlan.streets()`）。四个 L0 各自贡献 4 条墙线，合并后内部中线（十字）由两个 L0 各自贡献；晋升为 L1 后，L1 只贡献它的四条外墙线（线 0/4 与 0/4），中间线 2 的“贡献”**消失**——派生集合里就不再有它。同一线 2 若仍被未晋升的邻居使用，它只保留邻居那一段（span 收缩）。
- **父边界继承**：L1 (0,0) 的四条外墙 = 线 0（lowLineX/Z）与线 4（highLineX/Z）。它们的等级由线索引纯函数决定：线 0 → L1，线 4 → L3（`trailing zeros(4)+1 = 3`）。在 L0 时代，这四条线本来就是四子单元的外墙（等级相同），所以晋升后父的外边界**自然继承**已有的等级，不需要“重新定级”。
- **晋升不真实拆方块**：`Promotion.Materialisation` 只是集合；若某内部街的 streetId 被标记为已物化（Stage B 会读 `RoadNetwork.Segment.sync == BUILT`），晋升返回 `NOT_MATERIALISATION_ELIGIBLE`，计划不变。

### 1.1 晋升前置条件（`Promotion.check`）

| # | 条件 | 原型实现 | 不满足时状态 |
|---|---|---|---|
| 1 | 四个子单元空间连续、恰覆盖父格 | `unitAt(child)` 四个都存在且 `child.upTo(parent.level()) == parent` | `NOT_FOUR_CHILDREN` / `NOT_CONTIGUOUS` |
| 2 | 没有永久建筑占内部道路 | 任一子单元 parcel 与 `Promotion.interiorLines(parent)` 相交 | `INTERIOR_ROAD_OCCUPIED` |
| 3 | 无玩家保护区等冲突 | 留钩子（Stage B 查 `SpatialIndex.Role.PLAYER_PROTECTED`） | — |
| 4 | 内部道路未物化，或已具备合法再开发条件 | `Materialisation.isBuilt(streetId)` 任一内部线为真 | `NOT_MATERIALISATION_ELIGIBLE` |
| 5 | 晋升后外围道路与原有路网连通 | 父的四条外墙线都在 `plan.streets()` 中 | `DISCONNECTED` |

**2 的边界是重要实现定义**：子单元原有 parcel 在父格 clear area 内是允许的（它们成为更大单元里已建成的房屋，不挡晋升）；只有 parcel 压到“要取消的内部走廊”才拒绝。我最初写成“parcel 与父 clear area 相交即拒绝”，那会拒绝几乎一切晋升——已改为只查内部走廊。

## 2. 多尺度生长：如何让 36 格天花板消失

Stage A 的实测结论：L0 最后一圈净空只有 8×4/14×4，放不下 7 深地块，城市停在 36 格。Stage A.1 加了两件事：

1. **有界可达前沿（bounded reach）** `SettlementEngine.frontier(ring)`：先 ring 1（四邻），若 ring 1 有候选但全被拒/延后，则试 ring 2、3、4（Chebyshev 环，保持“邻接连通网络”的语义，最远 4 格 = 80 块）。不是全局搜索；仍按“共享边数降序、坐标”确定性排序。实测在 36 格后由 ring 2 的（14×8）可用格继续长到 100、200、400 格。
2. **尺度递升的自动晋升**：`SettlementEngine.promoteForDemand(demand)` 与级联 `promoteChildrenTo`：
   - 先看是否已有空的已晋升父单元可装下 demand（补生成地块）；
   - 否则找可晋升父格（`candidateParents(stackLevel)` 从更细单元上映射到等级）；
   - demand 需要 L2 时：先把 L1 子单元各自从 4 个 L0 晋升出来（丢弃中间单元的地块），再晋升 L2。
3. **尺度选择**：`HierarchicalGrid.fittingCells(anchor, demand)` 取最小可容层级。实测（clear 面积）：L0=14、L1=30、L2=66、L3=142。7→L0；16→L1；24→L1；36→L2；60→L2。

## 3. 回归测试结果

| 套件 | 运行 | 结果 |
|---|---|---|
| `HierarchyPrototypeTest`（Stage A 基线） | `java citysim.HierarchyPrototypeTest` | **112 / 112** |
| `HierarchyGrowthTest`（A.1 晋升前置/取消/继续扩张/存档） | `java citysim.HierarchyGrowthTest` | **47 / 47** |
| `HierarchyMultiScaleTest`（6×6、10×10、20×20 持续扩张、尺寸选级、统计） | `java citysim.HierarchyMultiScaleTest -Xmx768m` | **22 / 22** |
| 生产 `simTest`（Gradle，主源码集） | `gradlew simTest` | **289 / 289**（`compileJava` 也通过） |

### 3.1 `HierarchyGrowthTest` 覆盖（41 项）

- 0..3 个子单元 → `NOT_FOUR_CHILDREN`；4 个 → `PROMOTED`；
- 晋升后 **内部十字线（线 2 竖向 + 线 2 横向）不再覆盖被晋升块的 span**（`Promotion.interiorCancelled`）；外墙四条仍在；4 子单元→1 父单元；父 `level=1, rebuilt=true`、 parcels 空；`occupied` 仍覆盖其 4 个基础格；
- 子单元 parcel 压到内部线 → `INTERIOR_ROAD_OCCUPIED`，且 `promote` 不改单元表；
- 内部线标记为已物化 → `NOT_MATERIALISATION_ELIGIBLE`；清除标记后恢复 `PROMOTED`；
- 晋升后 24×24 需求能落到已晋升父单元，继续扩张；
- 晋升后的存档/读档：单元数、基础格、派生街道、地块、`rebuilt` 标志均一致（57 单元/70 地块/20 街）。

### 3.2 `HierarchyMultiScaleTest` 覆盖（22 项）

- 6×6（36 格，36 轮，38 ms）、10×10（100 格，100 轮，30 ms）、20×20（400 格，400 轮，211 ms）**均达到目标，无停滞**；两次独立运行结果逐格一致（确定性）。
  （耗时随机器负载浮动，此前一次为 44 / 30 / 235 ms。）
- 建筑尺寸 → 层级（7/16/24/36/60）5 项 + 引擎自动选级 5 项（7→L0，16→L1，24→L1，36→L2，60→L2；L2 用 4×4 L0 种子验证级联）。
- 统计：晋升次数、取消内部道路数、地块数、评估次数、地形查询数；可用面积 5520、地块面积 3430、残余 2090。

## 4. 实测数据（纯逻辑基准，非游戏内 MSPT）

`java -Xmx768m -cp build/tmp/v2proto-compile citysim.HierarchyPromotionBenchmark`

```
scenario,target_cells,base_cells,units,promotions,interior_roads_cancelled,parcels,cycles_ms_total,cycles_ms_avg,terrain_queries,evals,promote_ms
baseline(no demand),20,20,20,0,0,30,36,1.800,2288,20,0
baseline(no demand),36,36,36,0,0,48,7,0.194,3600,36,0
baseline(no demand),60,60,60,0,0,76,16,0.267,7984,957,0
baseline(no demand),100,100,100,0,0,120,22,0.220,11664,3870,0
baseline(no demand),200,200,200,0,0,228,55,0.275,24480,23729,0
baseline(no demand),400,400,400,0,0,440,173,0.433,44368,120243,0
demand24after60,60,60,57,1,2,70,6,6.000,13136,1151,6
demand24after100,100,100,97,1,2,114,4,4.000,18064,4198,4
seeded4x4,demand36,16,1,5,10,1,2,2.000,2.000,5404,88,2
seeded4x4,demand60,16,1,5,10,1,2,2.000,2.000,5404,88,2
```

读法：
- **平地持续生长**：无需求时 20→400 格全部可达；每轮候选评估随城市增大上升（20 格 1 次/轮 → 400 格 300 次/轮，绝大部分是命中拒绝记忆），地形查询 = 评估 × 净空列数；400 格总耗时约 0.17 s。
- **晋升**：24×24 需求在 60 格与 100 格城市各触发 1 次晋升、取消 2 条内部街（一竖一横），当前瞬时代价约 3–7 ms。
- **级联**：4×4 L0 种子深 36/60 → 一轮内 5 次晋升（4×L1 + 1×L2），取消 10 条内部街（每个 L1 四条边线内部 2+2…），约 2 ms。
- **晋升前后计算量对比**：晋升使 `promoteLevel` 走一次 `candidateParents` 扫描（O(units)）；晋升本身不做地形扫描（地形只在 `evaluate` 或 foundation 检查时读），所以晋升的瞬时成本只是几次 map 扫描 + 生成父地块；每轮随城市增大的成本主要是 `cycle()` 里对 frontier 的评估（其中大量命中拒绝记忆）。
- **未测**：真实地形、MSPT、chunk 加载、内存（只记堆耗）。

## 5. 实现决定与已知局限

1. **`PlanningUnit` 从“cells 列表”改为“cell + rebuilt 标志”**：`cells()` 的旧 API 由 `CityPlan.baseCells(u.cell())` 取代；`HierarchicalPrototypeTest` 112 项与 `simTest` 289 项仍全绿。
2. **`interiorLines` 只枚举 `step=1<<level` 的线**（即子单元墙线：偶数线）；奇数线不是任何 L0 单元的墙，不是道路。
3. **晋升不自动生成父地块**：`Promotion.promote` 丢弃子单元 parcel 并把父的 parcel 留给 `SettlementEngine` 的 `chooseParcelDrafts` 重新生成。直接调用 `promote()` 后的父单元无 parcel（测试已断言）。
4. **L2 晋升要求 4 个 L1 子单元已存在且各自满 4 个 L0**：在自然生长到 60 格时没有对齐的 4×4 L0 窗口，级联失败（这正说明“对齐”是硬约束）；用 4×4 种子可验证级联。
5. **bounded reach 只在 ring 1 全被拒/延后时扩到 ring 2..4**，`frontier(inputRing)` 保留按指定 ring 查询；它让 36 格之后仍然长，但 60 格时城市形状是断续的（因为 ring 2 的可用格分布），不是连续城市轮廓——见下。
6. **晋升之后城市“继续扩张”实测为“同一尺度继续长 + 需求驱动晋升”**：没有实现“晋升导致更高层级的 frontier 扩展”（例如 L1 边界的 L1 级新单元）；这是一个明确的后续工作。
7. **未实现**：工业拆迁、人口迁移、真实方块拆迁、Minecraft 地形整备、经济系统改造、玩家保护区索引接入、真实 `RoadNetwork` 物化同步。
8. `HierarchyPromotionBenchmark` 的 `demand24after60` 行中 60 格时城市长到 57 单元（晋升后 57 个单元 + 1 父 → 见数据），说明社区形状并非规整矩形。

## 6. 复现命令

```powershell
$env:JAVA_HOME='C:\Program Files\Zulu\zulu-17'
$out='build\tmp\v2proto-compile'
# 编译（全量原型集合）
javac -encoding UTF-8 --release 17 -sourcepath sim\src -d $out (Get-ChildItem sim\src\citysim\*.java | Where-Object { $_.Name -match '^(HierarchicalGrid|CityPlan|Street|Zone|Parcel|PlanningUnit|SpatialConfig|TerrainMap|TerrainSample|ParcelLayout|SettlementEngine|SteppedFoundation|PrototypeSave|Promotion|HierarchyPrototypeTest|HierarchyGrowthTest|HierarchyMultiScaleTest|HierarchyBenchmark|HierarchyPromotionBenchmark|HierarchyVisualizer|Decision)\.java$' }).FullName
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp $out citysim.HierarchyPrototypeTest     # 112/112
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp $out citysim.HierarchyGrowthTest        # 47/47
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Xmx768m -cp $out citysim.HierarchyMultiScaleTest  # 22/22
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Xmx768m -cp $out citysim.HierarchyPromotionBenchmark
```
