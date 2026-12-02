package citysim;

import citysim.DevelopmentRegion.Cell;
import citysim.LandSuitability.Evaluation;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.IntBinaryOperator;

import static citysim.LandSuitability.Classification.ENGINEERING;
import static citysim.LandSuitability.Classification.SUITABLE;
import static citysim.LandSuitability.Reason.HIGH_ELEVATION;
import static citysim.LandSuitability.Reason.INSUFFICIENT_COVERAGE;
import static citysim.LandSuitability.Reason.LOCAL_RELIEF;
import static citysim.LandSuitability.Reason.ROUGH_GROUND;
import static citysim.LandSuitability.Reason.SNOW_MOUNTAIN;
import static citysim.LandSuitability.Reason.SPECIAL_USE;
import static citysim.LandSuitability.Reason.STEEP_GRADE;
import static citysim.LandSuitability.Source.OBSERVED;
import static citysim.LandSuitability.Source.SEED;
import static citysim.LandSuitability.Usage.MINE;
import static citysim.LandSuitability.Usage.ORDINARY;
import static citysim.LandSuitability.Usage.PORT;
import static citysim.LandSuitability.Usage.ROAD;
import static citysim.RegressionTests.check;
import static citysim.TerrainProfile.Surface.DRY;
import static citysim.TerrainProfile.Surface.LAVA;
import static citysim.TerrainProfile.Surface.WATER;

final class DevelopmentRegionRegression {
    private static final LandSuitability.Settings SETTINGS = LandSuitability.Settings.defaults();

    static void run() {
        testSuitability();
        testRegions();
    }

    private static void testSuitability() {
        var flat = ground((x, z) -> -30);
        var gentle = ground((x, z) -> -30 + x / 8);
        var hill = ground((x, z) -> -30 + x / 2);
        var flatEvaluation = observed(flat);
        check(flatEvaluation.classification() == SUITABLE && flatEvaluation.cost() == 0
                        && observed(gentle).classification() == SUITABLE
                        && observed(hill).classification() == ENGINEERING
                        && observed(hill).cost() > observed(gentle).cost(),
                "建设适宜性：平地、缓坡、丘陵按平整成本递增", "-");

        var step = ground((x, z) -> -31 + x / 8);
        var east = step.edge(TerrainProfile.Direction.EAST);
        check(step.meanDryHeight() == -30.5 && step.minDryHeight() == -31 && step.maxDryHeight() == -30
                        && step.localRelief() == 1 && east.samples() == 16 && east.meanHeight() == -30
                        && step.edge(TerrainProfile.Direction.WEST).maxHeight() == -31,
                "建设适宜性：负高程、单格台阶和两侧边缘摘要", step.toString());

        check(observed(ground((x, z) -> 190)).ordinary()
                        && observed(ground((x, z) -> 191)).reason() == HIGH_ELEVATION
                        && observed(ground((x, z) -> 64 + x)).reason() == STEEP_GRADE
                        && observed(ground((x, z) -> 64 + 8 * ((x + z) % 2))).reason() == ROUGH_GROUND
                        && observed(ground((x, z) -> x == 8 && z == 8 ? 71 : 64)).reason() == LOCAL_RELIEF,
                "建设适宜性：海平面上限、高坡、粗糙度和局部高差", "-");

        var seedSnow = LandSuitability.evaluate(flat, SEED, "minecraft:frozen_peaks", 1, 62, ORDINARY, SETTINGS);
        var builtSnow = LandSuitability.evaluate(flat, OBSERVED, "minecraft:frozen_peaks", 2, 62, ORDINARY, SETTINGS);
        check(seedSnow.reason() == SNOW_MOUNTAIN && builtSnow.ordinary() && builtSnow.revision() == 2,
                "建设适宜性：白雪山地种子预判允许实测改平覆盖", "-");

        var lava = TerrainProfile.calculate((x, z) -> new TerrainProfile.Sample(64, x == 0 && z == 0 ? LAVA : DRY));
        var shore = TerrainProfile.calculate((x, z) -> new TerrainProfile.Sample(64, (x + z) % 4 == 0 ? WATER : DRY));
        var water = TerrainProfile.calculate((x, z) -> new TerrainProfile.Sample(64, WATER));
        var sparse = TerrainProfile.calculate((x, z) -> x == 0 ? new TerrainProfile.Sample(64, DRY) : null);
        check(observed(lava).reason() == LandSuitability.Reason.LAVA && observed(shore).ordinary()
                        && observed(water).classification() == LandSuitability.Classification.WATER
                        && observed(sparse).classification() == LandSuitability.Classification.UNKNOWN,
                "建设适宜性：滨水、全水、单格岩浆和采样不足", "-");
        var scattered = TerrainProfile.calculate((x, z) -> (x + z) % 4 == 0 ? null : new TerrainProfile.Sample(64, DRY));
        var permissive = new LandSuitability.Settings(0.35, 128, 0.8, 3, 6, 6, 0.5);
        var defaultResult = observed(scattered);
        check(scattered.hasGrade() && scattered.validSamples() == 192
                        && defaultResult.classification() == LandSuitability.Classification.UNKNOWN
                        && defaultResult.reason() == INSUFFICIENT_COVERAGE
                        && LandSuitability.evaluate(scattered, OBSERVED, "plains", 1, 62, ORDINARY, permissive).ordinary(),
                "建设适宜性：缺失四分之一时默认未知，可用较低覆盖率门槛估算", "-");
        var port = LandSuitability.evaluate(water, OBSERVED, null, 1, 62, PORT, SETTINGS);
        check(port.reason() == SPECIAL_USE && !port.ordinary()
                        && LandSuitability.evaluate(seedSnow.profile(), SEED, "frozen_peaks", 1, 62, MINE, SETTINGS)
                        .reason() == SPECIAL_USE
                        && LandSuitability.evaluate(ground((x, z) -> 64 + x), OBSERVED, null, 1, 62, ROAD, SETTINGS)
                        .reason() == SPECIAL_USE,
                "建设适宜性：港口、矿场和道路使用各自的入口", "-");
    }

    private static void testRegions() {
        var flat = observed(ground((x, z) -> 64));
        var similar = observed(ground((x, z) -> 70));
        var cliff = observed(ground((x, z) -> 71));
        var water = observed(TerrainProfile.calculate((x, z) -> new TerrainProfile.Sample(63, WATER)));
        var a = new Cell(-1, -1);
        var b = new Cell(0, -1);
        var c = new Cell(0, 0);
        var d = new Cell(-1, 0);
        var split = DevelopmentRegion.analyze(-1, -1, 2, 2, Map.of(a, flat, b, similar, d, water, c, cliff), 6);
        check(split.regions().size() == 1 && split.regionAt(a).area() == 3 && split.regionAt(a).boundary().size() == 3
                        && split.obstacles().equals(Set.of(d)) && split.unknown().isEmpty()
                        && split.fits(2, 1) && split.fits(1, 2) && !split.fits(2, 2)
                        && split.connectedRegions(Set.of(a, d)).equals(Set.of(split.regionAt(a))),
                "开发区域：L 形可以容纳边长矩形并区分障碍，不凑成正方形", "-");

        var separated = DevelopmentRegion.analyze(-1, -1, 2, 2, Map.of(a, flat, b, cliff, c, flat, d, cliff), 6);
        check(separated.regions().size() == 4 && !separated.fits(2, 1) && !separated.fits(2, 2),
                "开发区域：高差和对角接触均不连通，分片不能合并面积", "-");

        var full = DevelopmentRegion.analyze(-1, -1, 2, 2, Map.of(a, flat, b, flat, c, flat, d, flat), 6);
        var missing = DevelopmentRegion.analyze(-1, -1, 2, 2, Map.of(a, flat, c, flat), 6);
        check(full.fits(2, 2) && !full.fits(3, 1) && missing.unknown().equals(Set.of(b, d))
                        && missing.obstacles().isEmpty() && missing.regions().size() == 2,
                "开发区域：精确对齐矩形，缺失格单列且不能跨越", "-");

        var rising = observed(ground((x, z) -> 64 + z / 2));
        var falling = observed(ground((x, z) -> 71 - z / 2));
        var mismatched = DevelopmentRegion.analyze(-1, -1, 2, 1, Map.of(a, rising, b, falling), 6);
        check(rising.ordinary() && falling.ordinary() && mismatched.regions().size() == 2,
                "开发区域：跨边使用相同位置的高度，边缘均值相同仍能识别悬崖", "-");

        var grid = new HashMap<Cell, Evaluation>();
        for (int z = 0; z < 33; z++) {
            for (int x = 0; x < 33; x++) grid.put(new Cell(x, z), flat);
        }
        var largest = DevelopmentRegion.analyze(0, 0, 33, 33, grid, 6);
        check(largest.fits(33, 33) && largest.regions().get(0).area() == 1089
                        && largest.regions().get(0).boundary().size() == 128,
                "开发区域：33×33 连片面积和边缘数量", "-");
    }

    private static TerrainProfile ground(IntBinaryOperator height) {
        return TerrainProfile.calculate((x, z) -> new TerrainProfile.Sample(height.applyAsInt(x, z), DRY));
    }

    private static Evaluation observed(TerrainProfile profile) {
        return LandSuitability.evaluate(profile, OBSERVED, "plains", 1, 62, ORDINARY, SETTINGS);
    }
}
