# URBAN SPATIAL PLANNING V2 — STAGE A 原型与审计报告

> 状态：**Stage A 离线原型完成，尚未接入生产**。分支 `prototype/v2-spatial-planning`，不进入 main。
> 日期：2026-12-16。所有数据均为无头 Java 实测；未做游戏内集成测试（Stage B）。

## 1. 当前实现审计（1.3.0-dev.7.12，HEAD `ab981be`）

仓库状态：`main` 比 `origin/main` 领先 6 个提交（dev.7.6–7.12），工作区仅 `tools/build-resource-pack.py` 未跟踪。
本轮基线 = `ab981be`；旧版本 dev.7.5 = `fc0b388`。

### 1.1 现有规划链路（调用关系）

```
CitySimTicker（服务器刻）
  └─ CityData.land.development (CityDevelopment)  ← 需求：活跃工程/账本未安置建筑
  └─ CityRegistry.gridPlanning() (CityGridPlanning)
        planCandidate → demand 判定 → search(Ground)
            ├─ intents()：新城市走 LayeredGridFrontier 严格网格；历史城市走 CityStreetFrontier + RoadGrowth 旧候选
            ├─ resolve() → RoadGrowth.rectangle / RoadGrowth.seed（包围圈生成）
            ├─ review()：领地、他城、空间冲突(SpatialIndex.check)、地块占用、地形(LandSuitability/RoadGrid.allowedGround)、连续高差
            └─ reserve()：事务提交（road graph 加边 → RoadFaces.detect 围合 → 陆地 → 区块 → 街区），失败按逆序 rollback
  └─ CityDevelopment.search()：在 committed block 的 interior 里按 street 边界、design 旋转、offset 逐格找 building 地块
  └─ CityRoadWorks（道路物化，异步）；CityConstructionQueue（施工队列）
CityRegistry.tickExpansion() → tryTimedExpansion()：每 20 回合被动扩张 1 个 chunk（与新网格是并行的两股力量）
TerrainWorkQueue / ConstructionTerrainCache / TerrainAtlas / CityMapTerrain：地形观测与缓存（与网页地图解耦的 ready/estimate 通道）
TerrainProfile(grade/roughness/局部起伏/四边高差) → LandSuitability.evaluate(...) → SUITABLE/ENGINEERING/PROHIBITED/WATER/UNKNOWN
```

### 1.2 指定组件逐一评估

| 组件 | 现职责 | 判定 | 说明 |
|---|---|---|---|
| `CityGridPlanning` | 统一网格规划：搜索、审阅、提交、回滚、查询、读档 | **简化/替换为 Stage B 主体** | 1479 行，承载 intent/patches/score/legacy 兼容。原型用 `SettlementEngine` 替代其决策部分；事务、回滚顺序（街区→土地→道路→空间声明）应保留。 |
| `CityDevelopment` | 需求 → 地块（蓝图旋转、入口、退界、offset） | **保留** | 需求 `Demand(buildings, sqm, minFrontage, minDepth)` 可被 v2 的 `HierarchicalGrid.Demand` 读取；`Site` 的蓝图/旋转/入口逻辑不受影响。 |
| `CityRegistry` | 城市注册表、领土 owner、事务落盘 | **保留** | v2 原型用 `SettlementEngine.Territory` 模型化同构的 chunk 归属；Stage B 直接调用 `planDevelopment/addDevelopmentCells`。 |
| `CityLand` | 领地 chunk 集合、survey、已有建筑占地 | **保留（不改）** | v2 只读 owner 与占用。 |
| `CityRoadWorks` | 道路物化、结算、升级 | **保留（不改）** | 原型完全在逻辑层，未物化。 |
| `CityTerrain` | 建筑级挖填/结构变更计划 | **保留（不改）** | v2 基础生成器只输出逻辑 `Operation`，物化由 Stage B 转交此处。 |
| `SpatialIndex` | 世界级 `Claim/Role/Rect/Corridor` 空间预约与冲突 | **保留（不改）** | 原型用其 `Rect`；冲突审阅在 Stage B 直接 `query/check`。 |
| `LayeredGridFrontier` | 严格网格下“已占格的未占邻格”派生前沿 | **替换** | 原型 `SettlementEngine.frontier()` 与之同构但按完整四邻/共享边/坐标排序并可配；保留 `LayeredGridFrontier` 作为 Stage B 之前的旧路径。 |
| `TerrainProfile` | 16×16 区块统计剖面（坡度/粗糙度/高差/四边） | **保留** | 仍是传感器输出格式；v2 原型只收列样本 `TerrainSample`。 |
| `LandSuitability` | 区块级开发适宜性分类 | **保留** | v2 原型 `TerrainMap` 的“未知=延后，不适宜=拒绝”语义与之相同，但粒度更细（列级）。 |
| `PlannerCycle` | 经济回合：选择项目、投资、交付 | **保留（但需求向外）** | v2 的“经济决定要什么，空间决定去哪”需由 `CityDevelopment.Demand` 传入；原型只做空间侧，不触碰经济。 |
| `MeansSelection` | 手段选择（三笔账 TCO） | **保留（不改）** | 与空间规划无耦合。 |
| 现有地形采样/缓存 | `TerrainWorkQueue`/`ConstructionTerrainCache`/`TerrainAtlas`/`CityMapTerrain`/`SavedMapTerrain` | **保留（不改）** | 地形观察通道、修订号、UNKNOWN 语义都不动；Stage B 的网格查询直接读 `CityMapTerrain.developmentLand`（或新的列级观察）。 |

### 1.3 发现的问题（审计结论）

1. **两套并行增长力量**：`CityGridPlanning` 的网格扩张 与 `CityRegistry.tickExpansion()` 的定时领土扩张（每 20 回合 1 chunk）同时存在；后者不受网格契约约束。
2. **全局重算仍存在**：`search()` 每次 `intents()` 重建候选；`LayeredGridFrontier.nextBatch` 只返回未占邻格，但 `CityStreetFrontier`/`legacyIn` 仍是环绕扫描。`Gardens/global` 搜索路径在 `CityGridPlanning.review()` 中对整块外围区块逐一采样。
3. **规划单位 ≠ 建筑**：现有 `PlanningGrid.Span` 仅支持 1×1…4×4 base cell 聚合，间距是 16–128 的任意值；无 20×20 的层级体系，也没有“规划单元可含多个街区/地块”的独立概念（目前一个 block=一个 interior=多个 parcel 靠 `CityDevelopment` 逐格）。
4. **道路等级与走廊宽度不一致**：`RoadGrid.Level` 预留 4/8/16/32/64，本轮要求的 v2 是 4/8/16/24/32；现有 `RoadGrid.Spec` 只接受 reserveWidth ≥ max(1,paveWidth) 且 ≤64，v2 的 L4/L5 走廊比旧值小。
5. **地形按区块而不是按需**：`CityMapTerrain.developmentLand` 是 16×16 区块粒度；v2 需要列级（或按列聚合）观察来支持局部坡度和基础生成。
6. **`GroundPreparation` 缓存上限 256 区块**，与 v2 的 frontier 候选独立；Stage B 复用即可，不需改。
7. **现有测试（simTest 289 项）全部通过**；`ledgerSaveTest`/离线经济等不在本轮重跑范围。

## 2. 提出的模块边界（v2）

| 模块 | 原型类 | 职责 | 生产去向（Stage B） |
|---|---|---|---|
| 层级网格 | `HierarchicalGrid` | 20/40/80/160/320 五层，L0..L4；格线索引定道路等级；`clearArea` 扣走廊 | 替换 `PlanningGrid`（保留旧类为读档兼容） |
| 持久配置 | `SpatialConfig` | seed/原点/策略/基础尺寸/道路宽度表/生成器版本 | 写入 `CityGridSave` 新段；旧档按行政锚点推导 |
| 单元/地块 | `PlanningUnit` `Parcel` `Zone` `Street` `Planter` | 规划单元=格子；地块=可建矩形+临街面；区域复用 `DevelopmentPolicy.Zone` | 替换 `CityGridPlanning.Block` 的解析角色 |
| 模型 | `CityPlan` | 已提交单元/地块的**唯一**逻辑所有者；街道/走廊按需派生（缓存按 revision 失效） | 接入 `CityRegistry` 替换 `CityGridPlanning` 的存储部分 |
| 决策 | `SettlementEngine` | frontier 派生、候选审阅、拒绝记忆（terrainEpoch/ownershipEpoch/rulesEpoch）、原子提交 | 替换 `CityGridPlanning.search/intents` |
| 地形 | `TerrainMap` `TerrainSample` | 列级观察只读；缺失=延后 | 由传感器/缓存喂入；不读网页地图 |
| 分区 | `Zone`（+ `DevelopmentPolicy.Zone`） | 复用既有五区 | 不改经济枚举 |
| 地块布局 | `ParcelLayout` | 面向某条街的条带切分；前排临街、退界、剩余窄条不开发 | 替换 `CityDevelopment.search` 的逐格 offset 扫描 |
| 基础 | `SteppedFoundation` | 矩形台阶基础（截头金字塔），上限可配，越界拒绝 | 输出 `Operation` 交 `CityTerrain` 物化 |
| 持久化 | `PrototypeSave` | 原型二进制（配置+单元+地块）；街道不存 | 改为 NBT 段（`CityGridSave` 版本 3） |
| 基准/可视 | `HierarchyBenchmark` `HierarchyVisualizer` | 对比与 SVG | 测试工具，不进生产 |

## 3. 保留 / 简化 / 替换 一览

- **保留**：`CityDevelopment`（需求与蓝图选择）、`CityRegistry`（领土事务 `planDevelopment/addDevelopmentCells` 与回滚顺序）、`CityLand`、`CityRoadWorks`、`CityTerrain`、`SpatialIndex`（`Rect`/`check`/`reserve`）、`TerrainProfile`、`LandSuitability`、`PlannerCycle`、`MeansSelection`、`TerrainWorkQueue`/`ConstructionTerrainCache`/`TerrainAtlas`/`CityMapTerrain`/`SavedMapTerrain`、`CityGridSave`（加版本）。
- **简化**：`LayeredGridFrontier` → `SettlementEngine.frontier()`（同一派生思想，完整四邻+确定性排序）；`CityGridPlanning.review/score` 的评分公式被“先到先得 + 规则过滤”取代（P0 不做跨候选竞分）。
- **替换**：`PlanningGrid` → `HierarchicalGrid`；`CityGridPlanning.Block/intents/resolveGrid` → `CityPlan` + `SettlementEngine` + `ParcelLayout`；`CityDevelopment.SiteSearch` 的临街 offset 搜索 → 读取已生成的 `Parcel`。
- **不改**：`RoadNetwork`（图/节点/规格）、`RoadFaces`（围合校验）、`RoadGrowth` 仅作旧路径参考。

## 4. Stage A 原型（离线，纯 Java 17，无 MC 依赖）

源码目录 `sim/src/citysim/`（与生产同包但独立类名，不改任何生产调用）。全部 17 个新类：

`HierarchicalGrid` → `SpatialConfig` → `Zone`/`Street`/`Parcel`/`PlanningUnit`/`CityPlan` → `TerrainSample`/`TerrainMap` → `ParcelLayout` → `SteppedFoundation` → `SettlementEngine` → `PrototypeSave` → `HierarchyPrototypeTest` → `HierarchyBenchmark` → `HierarchyVisualizer`（+ `Decision` 辅助枚举）。

### 4.1 网格与道路等级约定

- 基础单位 **20 块**；L0..L4 = 20/40/80/160/320。更高单元恰为四个低层单元，共享固定原点。
- 格线在 **10 块格点**上（`origin + k*10`）；单元 (level n, i, j) 的低/高边线 = `i<<(n+1)` 与 `(i+1)<<(n+1)`。
- 道路等级由线索引单独决定：`roadLevel(k) = v2(k)+1`，上限 5（奇=1，2|k=2，4|k=3，8|k=4，16|k=5）。相邻单元共享同一条线 → 等级自动一致，无需协商。
- 走廊宽 4/8/16/24/32；农业建成宽 1/3/5/7/9；工业区间 3–4/6–8/12–16/20–24/28–32。偶数宽加在正方向一侧（`(w-1)/2` 在负侧）。
- `clearArea(cell)` 扣掉四壁走廊后的矩形才是开发区。**L0 原点格 = 14×14，L1 = 30×30，L2 = 66×66，L3 = 142×142**。
- 实测的可用田字格：中心 6×6 L0 区域（36 格）每格 8×8 或更大；再向外一格，每格净空只有 8×4/14×4，**放不下 7 深的地块**。

### 4.2 规则落实

- 前沿：`SettlementEngine.frontier()` 从已提交基础格派生未占四邻；按 ring → 共享边数降序 → i → j 排序。无全局搜索。
- 审阅顺序：领地/占用 → 全部净空列的地形（缺失→延后本候选，不阻塞全局；水/熔岩→拒绝）→ 相邻列高差 ≤ maxLocalSlope → 取第一个能产出**临街前排地块**的边 → 至少一个地块基础可生成。
- 拒绝记忆：`Memory(cell → terrainEpoch, ownershipEpoch, rulesEpoch, reason, deferrable)`。未变的确认拒绝下一次直接命中（`memoryHits++`），不重读地形；地形/所有权/规则任一 epoch 变化才重新评估。
- 提交：`CityPlan.commit` 单点插入单元+地块；失败（异常）不改变任何状态。
- 地块：`ParcelLayout` 沿选定街道切 `frontage × depth` 条带；只保留临街前排；每个地块在净空内且与全部街道走廊不相交；剩余窄条不开发。
- 基础：`SteppedFoundation.plan` 先取平台高程（=道路高程），平台内逐列进/退到目标；平台外逐环（k=1..maxExtension）向下并外扩，只在既有地面低于该环底时才填；越限/缺观测拒绝。

### 4.3 测试

`java -cp build/tmp/v2proto-compile citysim.HierarchyPrototypeTest` → **112 项断言全绿**，覆盖：
层级嵌套(20/40/80/160/320、子格精确铺满父格)、线级=v2+1 定级、共享边界同一条线同一级、偶数宽走廊、净空扣走廊、地块临街/frontage/剩余窄条、前沿四邻与二维扩展及确定性、平地连续提交(12 轮 12 单元)、悬崖候选被拒且其他方向继续、缺观测只延后该格且补观测后挽回、被拒候选不泄漏、存档/读档确定性(单元/地块/派生街道一致)、超尺码需求选上级(L0 14→L1 30→L2 66)、台阶基础在净空内且守上限、拒因记忆命中。

### 4.4 基准（纯逻辑，无 Minecraft；**不是**游戏内 MSPT）

命令 `java -Xmx512m -cp build/tmp/v2proto-compile citysim.HierarchyBenchmark`

```
scenario,planner,cells,streets,parcels,cycles_ms_avg,cycles_ms_max,terrain_queries,evals_per_commit,index_queries,heap_used_kb
flat target=36,v2,36,14,48,0.283,0.574,3600,1.00,36,189440
flat target=36,old-model,36,73,36,0.041,0.090,1084160,0.97,35,189440
hill target=36,v2,36,14,48,0.170,1.239,3600,1.00,36,254976
cliff target=36,v2,36,14,48,0.329,1.585,3600,1.00,36,222688
```

- v2：36 格 = 36 个 L0 单元，14 条合并街（其中 L2+ 若干）、48 个地块；每轮恰好 1 次候选评估；地形查询 **3600 次**（=36 单元 × 100 列，见 5.1）。
- 旧模型（按 dev.7.5 `CityGridPlanning` 的代价结构建模，不是实跑）：36 轮共 **1,084,160** 次区块级地形读（每 patch 扫 `(32+144)²/256` 个区块 × 4/轮…），每轮重建 frontier（O(n²) 邻接查）。
- **v2 地形查询少约 300×**（3,600 列级查询 vs 1.08M 区块列读），但每轮耗时 0.28ms vs 0.04ms —— 旧模型是估算的纯内存循环，**不能**直接比速度；只说明查询量级。
- 悬崖场景：steep 区域外的候选仍被提交，`rejections>0`；城市仍达 36 格（悬崖在 140 外）。
- 丘陵场景：起伏 ±3 的标准差内全程通过局部坡度检查（<=4），36 格准时完成。
- **未测**：游戏内 MSPT、真实 chunk load、内存占用（只记 heap used）、吞吐 vs 人口规模、异步队列等待——都属 Stage B。

### 4.5 可视化

`HierarchyVisualizer.export` 生成独立 SVG（`build/tmp/v2proto-out/flat-36.svg`，10.8 KB）：地块绿、走廊按等级着色、农业建成宽黑色、单元虚线。是原型导出，不是线上地图。

## 5. 存档兼容性评估

- **原型侧**：`PrototypeSave` v1 二进制只存 `SpatialConfig` + 单元(单元格集合、zone、地块) ；街道、走廊、净空全部**派生**，读档重建后逐字段等于存档前（测试已断言）。`GENERATOR_VERSION=1`；生成器版本改变需迁移。
- **生产侧**：现有 `CityGridSave`（version 2）含 `nextBlock/roads/blocks/settings/roadTests/grids`。v2 需新增一个可选段（建议 `v2spatial`）保存 `seed/origin/strategy/baseSize/roadSpec/generatorVersion` 与单元列表；缺段时按行政锚点推导新配置。**旧档读入后不得修改已有 Block/Road 的坐标和 ID**——v2 的 20 块网格与旧 32 块网格不同，历史城市应继续走旧网格（`grids` 保留），新城才用 v2。
- 风险：`SpatialIndex` 的 `Claim/Key` 以城市+ref 命名，v2 street id（线×2+方向）需映射到既有 `roadKey` 形式，避免与旧 road id 冲突；`RoadFaces.MAX_SPAN=160` 小于 L4 边长 320，高层单元的围合校验需要 Stage B 放宽或分段。

## 6. 已识别局限（必须让评审看到）

1. **36 格天花板**：在严格“每个 L0 单元自己产地块”的规则下，净空 8×4 的外圈放不下 7 深地块，城市停在 6×6 L0（36 单元）。要越过它必须：把窄地留给聚合/绿地，或允许跨单元聚合（planning unit 含多个地块与街道块，v2 已建模但未启用），或把 L3/L4 走廊宽相对 20 格再调小。**这是 P0 最需要拍板的设计点。**
2. **全列扫描**：每个候选把净空（最多 14×14=196 列）全部读一遍以判定水/坡；36 轮 3600 次查询（≈100 列/格）。真实地形应改为按需/分块采样；原型的 `TerrainMap` 是 dense 合成，不代表实测成本分布。
3. **没有真实经济对接**：原型 zone 恒为 RESIDENTIAL、需求不驱动选格；`HierarchicalGrid.Demand` 与 `CityDevelopment.Demand` 未连接。
4. **台阶基础只到“逻辑操作”**：没有方块物化、没有材料/人工成本、没有“受保护结构/相邻地块保护”检查（只验证包络内）。
5. **未处理**：高层单元占用（`occupied` 仅按 L0 单元比较，`fittingCells` 不做修复性重划）、重新开发、聚合（Span 化）与道路拓宽；也没有 `RoadFaces` 围合验证（原型直接信任单元边界）。
6. **旧模型数字是代价建模**，非实测；不能作为“旧实现实测”引用。
7. 未实现 `RoadHierarchy` 的工业宽升级、未接网页地图、未做气味/噪声等 P0 外项。

## 7. Stage B 生产集成计划（一次一子系统，可回滚）

1. `SpatialConfig` + `HierarchicalGrid` 进 `CityGridSave` 新段（v3），默认关闭：只有 `v2spatial` 存在的城市走新路径。旧城继续 `PlanningGrid`，旧开关保证回滚。
2. `TerrainMap` 适配器：读 `CityMapTerrain.developmentLand` 的 chunk 评估，按需列级采样（先复用 `ConstructionTerrainCache`，不做新 GIS）。
3. `SettlementEngine` 替换 `CityGridPlanning` 的 `search/intents/resolveGrid`；`reserve()` 事务与滚回顺序原样复用（Stage B 必须用 `registry.planDevelopment` + `SpatialIndex.reserve/commit`）。
4. `ParcelLayout` 接入 `CityDevelopment`：先读已生成 `Parcel`，找不到再回退旧 `SiteSearch`；`CityDevelopment.Site` 字段不变。
5. `SteppedFoundation` 输出 → `CityTerrain` 的逻辑 `Operation`；先不做物化，用 `acceptance-dev7x.cjs` 在暂停实体写入时验证（逻辑进度不受影响）。
6. 关闭 `tickExpansion` 对 v2 城市的定时领土扩张（或让其只在 v2 前沿内选格），避免两个发展权威。
7. 基准：在 `growthMeasurement` 风格的无头夹具上对比 v2/旧网格同目标格数；再上真实存档副本和游戏内 MSPT。
8. 验证清单：`simTest` 289、`ledgerSaveTest`、`offlineEconomyTest` 全绿 + 新增 v2 套件（把 `HierarchyPrototypeTest` 移植到生产版）。
9. 回滚：删 `v2spatial` 段即退回旧 `PlanningGrid`；单元/地块不写进旧路网结构，`gridPlanning.restore` 忽略未知段。

## 8. 复现

```powershell
# 编译原型（fresh）
$env:JAVA_HOME='C:\Program Files\Zulu\zulu-17'
$src='sim\src'; $out='build\tmp\v2proto-compile'
javac -encoding UTF-8 --release 17 -sourcepath $src -d $out sim\src\citysim\HierarchicalGrid.java sim\src\citysim\CityPlan.java sim\src\citysim\Street.java sim\src\citysim\Zone.java sim\src\citysim\Parcel.java sim\src\citysim\PlanningUnit.java sim\src\citysim\SpatialConfig.java sim\src\citysim\TerrainMap.java sim\src\citysim\TerrainSample.java sim\src\citysim\ParcelLayout.java sim\src\citysim\SettlementEngine.java sim\src\citysim\SteppedFoundation.java sim\src\citysim\PrototypeSave.java sim\src\citysim\HierarchyPrototypeTest.java sim\src\citysim\HierarchyBenchmark.java sim\src\citysim\HierarchyVisualizer.java sim\src\citysim\Decision.java
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp $out citysim.HierarchyPrototypeTest    # 112/112
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Xmx512m -cp $out citysim.HierarchyBenchmark
```

（决策辅助类 `Decision` 当前未被原型引用，留作 Stage B 的公共返回类型。）
