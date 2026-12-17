# Stage A.3 / A3-6 — 真实地形数据验证（Real Terrain Sample）

> 状态：A3-6 完成（真实样本来自本机实际生成的 Minecraft 1.20.1 世界）。未改生产代码/默认参数。
> 数据：`build/tmp/actual-land-wFHfsr/world`（Anvil region，43 个 `.mca`，含临时世界生成物）。
> 样本范围：以原点为中心 256×256 列（-128..127），见 `.a3-tmp/terrain-256.csv`（未入库）。

## 1. 样本提取方法（诚实说明）

- 用自写 Anvil 读取器逐区块解析 `sections[].block_states`，取每列最高非空气方块：水→WATER、熔岩→LAVA、其他→DRY，Y 取顶面高度。
- 局限：**顶层方块不是裸地**——树冠、草、沼泽植被等都会成为“顶面”，会把植被处判成高差；这是“top-block terrain”而非地表裸土；无洞穴/落差修正。未做植被/树过滤（需 1.20.1 注册表与标签，本轮不做）。
- 样本 65536 列：dry 39662、water 25851、lava 23、unknown 0；dry Y 2..112。**该世界约 39% 是水**（出生点附近大片水域）。

## 2. 关键实测：严格坡度规则在真实地形上“全拒”

`SettlementEngine.evaluate` 的规则：候选净空矩形（14×14 列）内每一列必须观测为干、与西/北邻列高差 ≤ `maxLocalSlope`（默认 **4**，`Rules.defaults()` → `SteppedFoundation.Limits.maxLocalSlope=4`）。

| 指标 | 实测值 |
|---|---:|
| 干相邻边（东西/南北） | 76999 |
| 高差 > 4 的边 | 12339（**16.0%**） |
| 原点 (0,0) 单元的净空 14×14 | y 64..79（高差 15），**60/196 列违反坡度** |
| 144 个 20 格对齐的 L0 候选格，净空全部满足干+缓坡的 | **0 / 144** |
| 默认引擎在真实地形从原点长出的单元数 | **0**（5 轮后停，`rejected=5`，不是 deferred） |

**结论：以当前默认 `maxLocalSlope=4` 与 14×14 整块净空全列检查，真实世界里原点附近的 256×256 内没有任何一个 L0 候选能通过——城市完全无法起步。** 合成地形（平地/±1.5 noise/阶跃悬崖）太“平滑”了：±1.5 噪声从不产生 >4 的相邻高差，而真实 MC 地表（尤其带植被）逐列高差普遍超过 4。

## 3. 这意味着什么（对 A3-2 的复核）

- A3-2 说“地形 0 损失”只在合成平地/缓坡成立；真实地形下**地形闸门是第一位的**：道路宽度、退界、地块规格都轮不到生效。
- 两类可行的后续方向（本轮只报告，不改规则）：
  1. 把 `maxLocalSlope`（局部坡度上限）按“可接受地形工程”放宽，或改成“逐块挖填预算内可接受”而不是每列立即拒绝整块（`SteppedFoundation.Limits` 有 maxHeight/maxDepth 4/3，但 `evaluate` 在进入 foundation 前就用每列坡度拒绝）；
  2. 允许在真实地形上对地块做**整平预算**（填/挖几格）、忽略植被（使用裸土而非 top block）。
- 这是 Stage B 之前必须先决策的参数；A.3 不擅自改默认值。

## 4. 复现

```
# 1) 从真实世界抽 256x256 顶面列到 CSV（只读）
python .a3-tmp/extract_terrain.py build/tmp/actual-land-wFHfsr/world .a3-tmp/terrain-256.csv -128 -128 256
# 2) 统计与默认引擎尝试
java -Xmx2g -cp build/tmp/v2proto-a3 citysim.A3RealTerrainProbe   # 本报告数字
```
（脚本在 `.a3-tmp/`，未入库；提取器与 `TerrainMap` 加载器在工作区已验证。）
