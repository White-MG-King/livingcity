# Stage A.3 / A3-3 — 真实建筑蓝图尺寸匹配（Real Blueprint Fit）

> 状态：A3-3 完成。解析仓库内 13 个 `.bp` 蓝图，与 A3-2 各方案的地块可建包络（地块矩形扣退界）匹配。
> 测试 `BlueprintSizesTest` 16/16 ALL GREEN；`ProtectionIndexTest` 9/9 ALL GREEN（A3-7）。数据为无头 Java 实测。

## 1. 真实蓝图清单（`src/main/resources/data/livingcity/blueprints/*.bp`）

| id | kind | 占地 W×D | 高 | 入口边 | 说明 |
|---|---|---:|---:|---|---|
| chapel | PLAZA | 16×16 | 13 | EAST | |
| house_4bed_combo | HOUSE | 16×16 | 8 | EAST | |
| house_4bed_compact | HOUSE | 7×9 | 8 | SOUTH | |
| house_small_test | HOUSE | 7×9 | 7 | SOUTH | 7×7 测试建筑实际 7×9 |
| large_industrial_test | CASTLE | 24×24 | 12 | SOUTH | 工业测试 |
| market_test | TRADE_POST | 9×9 | 7 | SOUTH | |
| plaza_well_test | WELL | 16×16 | 6 | SOUTH | |
| port | PORT | 20×16 | 18 | EAST | |
| quarry | QUARRY | 16×16 | 1 | 无 | **仅账本占位**：无方块、无入口，16×16 只是占位尺寸 |
| town_hall_test | PLAZA | 16×16 | 12 | SOUTH | |
| warehouse_test | WAREHOUSE | 9×9 | 8 | SOUTH | |
| well | WELL | 16×16 | 7 | SOUTH | |
| workshop_test | SAWMILL | 9×9 | 7 | SOUTH | |

解析由 `BlueprintSizes` 独立完成（读 UTF-8 文本，不依赖 Minecraft；`@size WxHxD`、`@entrance x,y,z`、`@floor_y`、`@kind`；`facing` 与生产 `CityBlueprint.read` 规则一致：x=W-1→EAST、x=0→WEST、z=D-1→SOUTH、z=0→NORTH）。全部允许 4 个 90° 旋转（W×D 可当 D×W），故匹配条件是 `(W≤envW && D≤envD) || (D≤envW && W≤envD)`。

## 2. 地块可建包络匹配（退界 1；可建包络 = 地块矩形每边内缩 1）

| 地块 → 可建包络 | 能放下的蓝图 |
|---|---|
| 7×7 → 5×5（**当前默认**） | **0 个** |
| 9×7 → 7×5 | 0 |
| 9×9 → 7×7 | 0 |
| 16×16 → 14×14 | 5：house_4bed_compact, house_small_test, market_test, warehouse_test, workshop_test |
| 20×16 → 18×14 | 5（同 16×16 档） |
| 24×24 → 22×22 | 12（除 large_industrial_test 外的全部真实建筑） |
| 30×30 → 28×28 | 13（含 24×24 工业测试） |

**关键发现：仓库里没有任何一栋真实建筑能放进默认 7×7 地块（5×5 可建包络）。** 之前所有测试用的 7×7 建筑只是“理论地块规格”，真实最小值是 7×9（house_small_test/house_4bed_compact）、9×9（market/warehouse/workshop），且各自还要各自退界。**地块规格 7×7（`ParcelLayout.Spec` frontage 7, depth 7, setback 1）与实际蓝图不匹配——这是 A3-3 最重要的结论。**

## 3. 在 A3-2 五套道路方案 × 真实引擎下的匹配

用真正的 `SettlementEngine`（A3-2 给引擎加了接收自定义 `SpatialConfig` 的构造函数）跑各方案：无需求长到 60 格，然后 demand 24×24 再跑最多 60 轮。

| 方案 | 长到 60 后晋升 | 最终 levels | 单元/地块 | usable 前→后 | 最大可建包络列 | 含可放蓝图的单元/地块 |
|---|---|---|---:|---:|---:|---:|
| N1 | 0 | 0:60,1:15 | 75 / 135 | 3000→10260 | 484（22×22） | 15 / 15 |
| B | 0 | 0:60,1:15 | 75 / 121 | 2650→9910 | 484 | 15 / 15 |
| C | 0 | 0:60,1:15 | 75 / 91 | 1900→9160 | 484 | 15 / 15 |
| A | 20 | 0:1,1:14,2:4 | 19 / 22 | 1200→9108 | 484 | 18 / 22 |
| W1 | 20 | 0:1,1:14,2:4 | 19 / 22 | 1200→7260 | 484 | 18 / 22 |

- 无需求（默认 7×7 地块）时**所有方案 0 个地块能容纳任何真实蓝图**（100% 不匹配）。
- 只有在 demand 24×24 触发晋升、生成 24×24 级别大块后，才有 15（N1/B/C）~18（A/W1）个单元含可放蓝图的地块；最大可建包络 22×22（= 24×24 地块扣退界）→ 能放 12 种真实建筑。
- 由 A3-2/A3-3 结论：**当前“可建设地块规格”与真实蓝图系统性错位**：7×7 地块 0 契合；必须在 9×9/16×16 及以上地块（house=7×9 需 9×9 地块、plaza 类 16×16 需 18×18 地块）才能落实真实建筑。这与道路宽度是叠加问题：宽路把净空压到 8×8 以下，连 9×9 地块都生成不了。

## 4. 建议（未改参数）

1. `ParcelLayout.Spec` 默认 7×7/退界 1 应重新标定：至少支持 9×9（市场/仓库/工坊）、16×16（披萨/大厅/教堂）、24×24（工业）三档；建筑类别决定地块档位而非单一规格。
2. 入口方向（EAST/SOUTH 等）与临街面：当前 `ParcelLayout.generate` 只按 4 个 `Parcel.Side` 生成矩形，没有把蓝图 entrance 所在边绑定到临街面；A3-3 只能判断“矩形能否放下”，**未验证入口朝向与街道对齐**——这需要 A3-4 之后或 Stage B 的施工层。
3. `quarry` 无入口无方块，只是账本占位，不能作为“可放置建筑”计数。
4. 本次只做匹配合计，没有改生产代码/默认参数。

## 5. 复现

```
java -cp build/tmp/v2proto-a3 citysim.BlueprintFitProbe     # 逐方案蓝图匹配
java -cp build/tmp/v2proto-a3 citysim.RoadWidthUpgradeProbe   # 真实引擎晋升能力
java -cp build/tmp/v2proto-a3 citysim.BlueprintSizesTest      # pass 16 / fail 0
```
