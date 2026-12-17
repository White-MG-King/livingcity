# Stage A.3 / A3-4 — 性能分析（Performance Analysis）

> 状态：完成（纯逻辑无头 Java；非游戏内 MSPT）。分支 `prototype/v2-spatial-planning`（A3-3/A3-6/A3-8 后续提交）。
> 复现：`java -Xmx1g -cp build/tmp/v2proto-a3 citysim.PerformanceStudy`（本报告数字为 2026-12-17 实测，机器负载有波动，取重跑最小一致值）。

## 1. 为什么规模 4× 用时 ~18×

`PerformanceStudy`：到目标规模后在同实例再跑 300 轮测每轮耗时；`timeFor` 整城市从 0 生长计时（JIT 预热：先跑两次 60×60）。

| 规模 | 到规模总耗时 | 300 轮平均/轮 | 候选评估/轮 | 地形查询/轮 | 记忆命中/轮 |
|---|---:|---:|---:|---:|---:|
| 20×20 | 136 ms | 0.44 ms | 67.8 | 35.9 | 66.7 |
| 36×36 | 412 ms | 0.58 ms | 113.9 | 35.3 | 112.8 |
| 50×50 | 1069 ms | 1.02 ms | 150.9 | 34.9 | 149.8 |
| 70×70 | 4337 ms | 2.01 ms | 212.5 | 34.2 | 211.4 |
| 100×100 | 18390 ms | 4.28 ms | 297.1 | 33.6 | 296.1 |

JIT 预热后：`50×50=~1100 ms`，`100×100=~18.5 s`，比值 16.7–17.1，规模 4× → 耗时 ~17×，**平方级（拟合指数 2.03–2.05）**。

## 2. 根因（代码定位，非猜测）

1. **每轮 `cycle()` 对 frontier 逐个 `evaluate`**：`SettlementEngine.cycle()` 从 `frontier(1)` 按分数排序依次 `evaluate`，直到一个通过。已提交区越大，前沿候选数越多（297 个/轮 @100×100）；每次 `evaluate` 把净空最多 14×14 列全扫两遍（第一遍水/熔岩，第二遍坡度），`terrainQueries` 才 ~34/轮是因为大多候选在第一次就撞到水/坡或已记忆拒绝。**地形查询少了，但候选评估数随前沿线性增长。**
2. **`evaluate` 每次新建结果对象、异常路径走 `defer(cell, reason)` 写 `memory` 并做结果判定**；记忆命中率 ≈ 评估数（100×100 时 296/297），却仍然每轮枚举全部前沿再逐个查 `memory`（`HashMap<String, Memory>` 键构造 `key(cell)` 字符串 + `Integer` 装箱等）。
3. **`frontier(1)` 每轮重建**：对全部已占 base cells 四邻展开 + `HashSet` 去重、对每个候选做 `score()`（`Math.sqrt`、`upTo(1).children()` 等）。100×100 时有 ~2000 个 frontier 候选（`evals 297` 是“直到通过为止”的评估数，不只是排序的候选数），每轮都要全量排序。
4. **晋升需求路径** `promoteForDemand` 对 `plan.units()` 全量遍历（线性）等——在 100×100 无需求时为 0 次。

## 3. 增量计算结论（回应 A3-5 要求）

- 单次 `cycle()` 是“一个候选被接受 + 至多前置候选评估”的增量提交：不会每轮重算整座城市；**但 `frontier(1)` 与对全部前沿的评分/排序是每轮 O(已占边界) 的重算**，所以总成本是 O(城市周长 × 城市规模) ~ 平方级。
- 若要“每座城市定期不执行全城扫描”，需要：**维护增量前沿（新提交只更新受影响邻居）**、**按分数增量堆**、**地块可用性缓存**；本轮只完成测量与归因，**未改算法**（按用户要求：“先弄清土地去了哪里，再决定调什么”）。
- 内存：JFR 不可用（`FlightRecorder=false`）；未做 heap dump；`PerformanceStudy` 用 `totalMemory-freeMemory` 估算的 `alloc` 因 GC 不稳定，报告不引用该列作为结论。

## 4. 建议（未执行）

1. 不改变“增量”性质的前提下，把每轮的全量 `frontier(1)`/排序改成增量更新（已提交格四邻中未提交者入堆，分数变化才重排）；
2. `evaluate` 对同一格、同一 `terrainEpoch/rulesEpoch/ownershipEpoch` 的结果已缓存；但 `cycle()` 仍会反复评估被拒绝的 frontier 候选——可按“上轮已拒绝且 world 未变”跳过整轮评估；
3. 每个候选的地形扫描是 196 列 ×2 次 `terrain.at()`：`TerrainMap` 为 `HashMap<Long, TerrainSample>` 单列查；若真实实现用分块采样可预期下降；
4. 晋升路径的单位全表查找（`unitAt`、`candidateParents`）是 O(U)；对 10000 单元可加 id 索引。

## 5. 复现

```
javac -encoding UTF-8 -d build/tmp/v2proto-a3 ... PerformanceStudy  (同 A.2 编译列表 + 本轮类)
java -Xmx1g -cp build/tmp/v2proto-a3 citysim.PerformanceStudy
```
