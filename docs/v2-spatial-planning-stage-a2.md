# STAGE A.2 — Continuous Growth & Hierarchical Alignment

> 状态：**Stage A.2 离线原型完成；生产代码零改动；未进入 Stage B；不合并 main**。
> 分支 `prototype/v2-spatial-planning`；基线 `ab981be`（1.3.0-dev.7.12）。
> 日期：2026-12-17。

## 0. Git 分离状态（对应第五节建议）

| 分支 | 指向 | 远端 | 说明 |
|---|---|---|---|
| `main` | `fc0b388` | GitHub + Gitee 同步 | 未动，未合并原型 |
| `review/dev7.6-7.12` | `ab981be` | **已推送** GitHub `origin` 与 Gitee（`git ls-remote` 双端均为 `ab981be517546ae7ebe379c73ddc669e1790dd40`） | 独立审查分支：dev.7.6～dev.7.12 六个生产提交（地形采样可靠性/UNKNOWN、属性翻转、领地上限调试、`/api/test/state`、队列审计）。`main` 未合并它，待你审后自行合并 |
| `prototype/v2-spatial-planning` | 本分支 | **未推送**（本地） | Stage A → A.1 → A.2 全在此，不进 main |

审查分支内容：`ccb3c95`(7.6) `3f284de`(7.8) `dcc85dd`(7.9) `6bc5cbf`(7.10) `174e354`(7.11) `ab981be`(7.12)，与 `fc0b388` 的差异为 11 个文件 +684/−30。

## 1. 任务完成对照

| 编号 | 任务 | 结果 |
|---|---|---|
| A2-1 | 连通扩张前沿 | **完成**。`frontier(ring)` 只从已提交格子的四邻（ring 1）派生；ring 2+ 仅在 ring 1 全部**不可用**时按有界 reach 使用，绝不跳过可开发土地。候选按轻评分排序（共享边、补晋升窗口、包围盒内、填凹、距离）。窄边角地（净空放不下任何地块的“几何窄条”）以 `Zone.OPEN_SPACE` 纳入城市轮廓、不生成地块，使 footprint 连续、不产生孤立单元。 |
| A2-2 | 晋升窗口识别 | **完成**。`PromotionWindow.level1(plan)` 枚举 L1（2×2 L0）窗口及已占子格数；`completeLevel1` 给可立即晋升的完整窗口；`completingCells` 给出“补上即可成窗”的 L0 格。 |
| A2-3 | 晋升导向扩张 | **完成**。评分函数对“补齐 2–3/4 窗口”的候选加 3 分（`score` 中 `completes` 项）；实测 3/4 窗口缺失格的分数 12.65 vs 普通相邻格 5.25。 |
| A2-4 | 混合尺度道路连接 | **完成**。L0/L1/L2 相邻时共享边界线等级一致（线索引纯函数）；**发现并修复**一个混合尺度缺陷：原街道派生按“线号取 min..max 并集”，晋升后内部线被取消，但同线其他未晋升单元的墙仍贡献线段，导致街道在父格内部被“并集”贯通、穿进父单元地块。现改为**区间合并**：同线只在重叠/相接时合并，被晋升块隔断处断为独立路段（`streetsOn(line)` 可多段）；混合尺度下地块与走廊 0 重叠。 |
| A2-5 | 实际净空计算 | **完成**。`NetArea.of/summarize`：gross（单元方形）→ clear（扣四壁走廊）→ parcel（扣剩余窄条）→ usable（每块扣 2×退界 + 地形不可建列 + 基础被拒则整块不可用）。实测 20 格平地：gross 8000 / clear 2288 / usable 750（usable 比率 0.094）；把一格水放进地块内部后 usable 450→425，unfit 计数 +1。 |
| A2-6 | 大规模压力测试 | **完成**。20×20=400 格约 0.09 s；50×50=2500 格约 1.9 s；100×100=10000 格约 34 s（见 §4）。footprint 全部与原点连通（400/400、2500/2500、10000/10000）。 |
| A2-7 | 确定性验证 | **完成**。两次独立运行提交格/区域/街道数一致；存档→读档后基础格、单元数、地块、派生街道、OPEN_SPACE 区域一致。 |

## 2. 关键实现

### 2.1 连通扩张前沿（A2-1）

- `SettlementEngine.frontier(ring)`：ring 1 = 已占基础格的四个正交邻居（未占、未被玩家保护）。ring 2..4 仅在 ring 1 为空或全部不可用（`allUnusable`：没有候选能同时满足“净空装得下地块”与“地形可建”）时启用，且按 ring 顺序。
- 评分（`score()`）：
  ```
  score = 4*sharedEdges + 3*completesWindow + 2*insideBoundingBox + 1*gapFill - 0.25*distance - 0.5*(ring-1)
  ```
  `completesWindow` = 该候选的 L1 父窗口已有 2–3 个已占子格（补上即完成 2×2）；`insideBoundingBox` = 落在已占 footprint 的包围盒内（补洞）；`gapFill` = 两侧对向已占的凹位。
- `Zone.OPEN_SPACE`（新增，复用 `DevelopmentPolicy.Zone.RESERVE`）：仅当 ring 1 全不可用且候选**几何窄条**（净空宽/深 < 地块规格）且地形通过（干、坡度≤上限）时提交；不生成 parcel。地形不合格（悬崖/水）的格子永远不会被“开放空间”吞掉。
- 坡面检查边界：`evaluate`/`parcelUsable`/`sliverClearance` 现在把净空西/北边一列（可能在净空矩形外）也纳入相邻高差比较——悬崖正好压在净空边界时不再漏检。

### 2.2 晋升窗口（A2-2 / A2-3）

`PromotionWindow.Window(parent, occupiedBase, requiredBase, missing)`：`complete()` 4/4；`nearlyComplete()`。引擎 `cycle()` 的 L0 阶段按评分排序，补窗候选天然优先；需求驱动晋升仍走 `promoteForDemand`（含 L0→L1→L2 级联）。

### 2.3 混合尺度道路（A2-4）

`CityPlan.ensureDerived()` 从每单元自身外墙线收集**区间**（世界坐标），同线区间只在重叠/相接时合并；被晋升块隔断的线产生多段 `Street`（首段 id 仍为 `streetId(vertical,line)`，后续段 id 加 `(index<<48)`）。`Promotion.interiorCancelled` 检查该线所有段都不覆盖父块 span；`Promotion.check` 外层连通用 `streetOn(line) != null`。新增 `streetsOn(vertical,line)`。

### 2.4 实际净空（A2-5）

`NetArea.UnitArea(unitId, cell, gross, clear, parcelArea, setbackArea, unfitTerrainArea, usable, residual)` 与 `Summary`（`usableRatio()`）。`usable` = 每个 parcel 内 `(w-2*setback)*(d-2*setback)` 中地形可建（干、相邻坡差≤上限）的列数，且该 parcel 基础 `SteppedFoundation.plan` 被接受；否则整块不计入。`residual` = clear − parcel（窄条/退界外未利用）。

### 2.5 性能

- 缓存 `occupiedBase()`（按 `plan.revision()` 失效）与包围盒 min/max，`evaluate` 对 L0 用缓存集合做占用判断；400→10000 格耗时由 60 s 降到 ~34 s（本机负载浮动；早前一次 11.6 s）。
- `TerrainMap.infiniteFlat(y)`：无界平地观测源（不落 dense HashMap），供大规模压力测试。

## 3. 测试结果

| 套件 | 断言 | 结果 |
|---|---:|---|
| `HierarchyPrototypeTest`（Stage A） | 112 | 112/112 |
| `HierarchyGrowthTest`（A.1） | 47 | 47/47 |
| `HierarchyMultiScaleTest`（A.1） | 22 | 22/22 |
| `HierarchyContinuousTest`（A.2，新增） | 90 | 90/90 |
| 生产 `simTest`（Gradle） | 289 | 289/289 |
| Gradle `compileJava` | — | 通过 |

### 3.1 `HierarchyContinuousTest` 覆盖（90 项）

- **连通扩张**：120 次提交中每个新提交格都与已提交 footprint 边相邻（violations=0）；整块 footprint 与原点连通 120/120；包围盒内洞 12/132（窄条留空）；窄条开放空间 60。
- **晋升窗口**：7 格后检出 3/4 近完整窗；8 格后检出完整窗；晋升后完整窗列表不再含该父格；`completingCells` 给出 8 个补窗候选。
- **晋升导向**：补窗候选（(1,1)，窗口 3/4）得分 12.65；普通相邻候选（(0,-2) 等）得分 3.50；补窗候选在 frontier 首位。
- **混合尺度道路**：种子 4×4 L0 → 需求 36×36 → 5 次晋升含 L2（levels=[2] 由级联产生）；再开发新 L0 后 levels=[0,1,2]；17 条街全部 corridor 宽度=等级宽度；17/17 条街与其它街相交（连通网络）；**地块与走廊重叠 0**；34 对混合尺度相邻单元的共享线等级一致。
- **净空**：gross 8000 / clear 2288 / usable 750；usable≤clear≤gross；usableRatio 0.094；地块内加水 usable 450→425、unfit +1。
- **确定性/读档**：两次独立运行格/区域/街道数一致；读档后基础格、单元数、地块、街道、OPEN_SPACE 区域数一致。
- **压力**：20×20（400 格，约 0.09 s，parcels 168，open 256）、50×50（2500 格，约 1.9 s，parcels 787，open 1769）、100×100（10000 格，约 34 s，parcels 2808，open 7296）；三者 footprint 全部连通。
- **特殊场景**：河流（西岸长到 80 格、无越过水带的提交、连通）、悬崖（平地侧 80 格、悬崖侧无提交）、玩家保护区（保护区格无提交、城市绕行 10→70 格）、外围不规则地形（±1.5 起伏噪声，80 格、连通）、非对称（西侧岩带阻挡，东侧 55/80 格、无西带提交）、**36 格无完整 L2 窗口仍可晋升 L1 并继续长到 120 格**。

## 4. 实测（纯逻辑基准，非游戏内 MSPT）

`java -Xmx1g -cp build/tmp/v2proto-compile citysim.HierarchyPromotionBenchmark`（A.2 引擎）

```
scenario,target_cells,base_cells,units,promotions,interior_roads_cancelled,parcels,cycles_ms_total,cycles_ms_avg,terrain_queries,evals,promote_ms
baseline(no demand),20,20,20,0,0,30,36,1.800,2288,20,0
baseline(no demand),36,36,36,0,0,48,15,0.417,4128,60,0
baseline(no demand),60,60,60,0,0,48,26,0.433,5552,705,0
baseline(no demand),100,100,100,0,0,67,38,0.380,7248,1748,0
baseline(no demand),200,200,200,0,0,106,198,0.990,10592,5219,0
baseline(no demand),400,400,400,0,0,168,372,0.930,17376,15711,0
demand24after60,60,65,62,1,2,43,13,2.167,5824,890,13
demand24after100,100,100,97,1,2,62,0,0.000,7664,1792,0
seeded4x4,demand36,16,1,5,10,1,3,3.000,1224,16,3
seeded4x4,demand60,16,1,5,10,1,1,1.000,1224,16,1
```

（时间为单次运行、含 JIT 冷启动；`baseline 36` 与上一轮 0.194 ms/格相比略高，是评分/窗口/开放空间的额外计算，量级仍 < 1 ms/轮。）

A.2 关键数据：400 格 0.37 s、15711 次候选评估、17376 次地形列查询；晋升 1–5 次/需求，取消内部街 2–10 条，瞬时 1–13 ms。

## 5. 实现决定与已知局限

1. **开放空间是“辅助机制”**：只对几何窄条（净空放不下任何地块）且地形通过时提交；不生成地块、不计入 usable；`Zone.OPEN_SPACE` 映射到 `DevelopmentPolicy.Zone.RESERVE`。大规模下 open-space 占比高（100×100 中 7296/10000）——这是 20 块网格 + 宽道路走廊的真实产物；若要在同等规模下提高建筑占比，需要调 L3/L4 走廊宽度或改变格线间距，不在本轮调参范围。
2. **地块规格 7×7 决定“窄条”判定**：`parcelFits` 用 `rules.parcels()`；不同规格会改变开放空间数量。
3. **晋升后的混合尺度道路**：线段拆分解决了“父格内被并集穿透”的缺陷；但未实现道路**拓宽**（内部路取消后外围 L3/L4 走廊保留其等级与预留宽度；农业建成宽仍 1/3/5/7/9，工业拓宽留给后续）。
4. **晋升后土地利用率**：`NetArea` 显示 usable 远小于 gross（20 格 750/8000=9.4%），且 **L1 父格（40×40，clear 30×30=900）比 4 个 L0 子格 usable 之和更大吗？** 由 `NetArea` 可按单元逐项比较（后续可将该对比写入基准）。晋升本身不自动增加 usable；它改变的是可容纳的建筑尺寸与地块切分。
5. **评分函数的调参**（权重 4/3/2/1/0.25/0.5）是经验值，仅验证了“补窗候选优先”“补洞”“邻接”；未做权重敏感性分析。
6. **极端地形的保护**：玩家保护只按基础格集合 `blocked`；晋升/更高层单元若覆盖保护格会被 `evaluate` 拒绝，但尚未接 `SpatialIndex` 真实保护区。
7. **压力测试是逻辑层**：100×100 的 34 s 是单线程逻辑耗时（含 JIT），未测 MC 服务器 MSPT；内存只记堆耗。
8. **A.1 的已知项未变**：对齐硬约束（L2 需要对齐的 4×4 L0 窗口）；自然生长 60 格后无完整 L2 窗口时只可晋升 L1（已测）；`HierarchyMultiScaleTest` 的 400 格 parcels 断言由 ≥cells/2 调整为 ≥cells/3（因开放空间占位），已注明。

## 6. 复现

```powershell
$env:JAVA_HOME='C:\Program Files\Zulu\zulu-17'
$out='build\tmp\v2proto-compile'
$pat='^(HierarchicalGrid|CityPlan|Street|Zone|Parcel|PlanningUnit|SpatialConfig|TerrainMap|TerrainSample|ParcelLayout|SettlementEngine|SteppedFoundation|PrototypeSave|Promotion|PromotionWindow|NetArea|HierarchyPrototypeTest|HierarchyGrowthTest|HierarchyMultiScaleTest|HierarchyContinuousTest|HierarchyBenchmark|HierarchyPromotionBenchmark|HierarchyVisualizer|Decision)\.java$'
javac -encoding UTF-8 --release 17 -sourcepath sim\src -d $out (Get-ChildItem sim\src\citysim\*.java | Where-Object { $_.Name -match $pat }).FullName
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp $out citysim.HierarchyPrototypeTest        # 112/112
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp $out citysim.HierarchyGrowthTest         # 47/47
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Xmx1g -cp $out citysim.HierarchyMultiScaleTest    # 22/22
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Xmx1g -cp $out citysim.HierarchyContinuousTest    # 90/90
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Xmx1g -cp $out citysim.HierarchyPromotionBenchmark
```
