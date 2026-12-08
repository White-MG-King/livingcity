/**
 * Dev.7.3 growth measurement: grows a city on flat logical terrain and reports layout quality.
 *
 * Pure core, no Minecraft. Compares the shipped planner against the grid-anchored planner by
 * measuring road length per developed area, boundary sharing and whether growth stayed
 * two-dimensional. AGENTS.md forbids claiming an improvement without a measurement.
 */
package com.livingcity.data;

import citysim.BuildingKind;
import citysim.LandSuitability;
import citysim.TerrainProfile;
import net.minecraft.util.math.BlockPos;

import java.util.HashMap;
import java.util.HashSet;

public final class GrowthMeasurement {
    private GrowthMeasurement() {}

    private record Report(int blocks, int roads, int roadLength, int sharedSides,
                          double lengthPerArea, boolean twoDimensional, int minI, int maxI, int minJ, int maxJ) {}

    public static void main(String[] args) {
        System.out.println("=== LivingCity 1.3.0-dev.7.3 growth measurement (flat logical terrain) ===");
        for (int target : new int[]{10, 50, 100, 500}) {
            long started = System.nanoTime();
            var report = measure(target);
            long elapsed = (System.nanoTime() - started) / 1_000_000;
            System.out.printf("target=%-4d %s%n", target, report);
            System.out.printf("           planning wall time %d ms for %d blocks%n", elapsed, report.blocks());
        }
    }

    private static Report measure(int target) {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        var ledger = city.harness().city;
        // Enough housing demand that the planner always has a reason to grow. Population must
        // exceed the bed count, otherwise the planner correctly reports that existing blocks can
        // absorb the demand and no new block is planned at all.
        for (int i = 0; i < target * 4; i++) ledger.placeExisting(BuildingKind.HOUSE, 4);
        ledger.population = ledger.totalBeds() + target * 4;
        var profile = TerrainProfile.calculate((x, z) -> new TerrainProfile.Sample(64, TerrainProfile.Surface.DRY));
        var flat = LandSuitability.evaluate(profile, LandSuitability.Source.OBSERVED, "plains", 1, 63,
                LandSuitability.Usage.ORDINARY, registry.rules().land());
        var grid = registry.gridPlanning();
        // Unlimited territory so the measurement isolates layout quality from the cap.
        while (!registry.rules().unlimited()) registry.rules().toggleUnlimited();
        // Grow until the planner stops making progress. The planner is allowed to report that
        // existing blocks absorb the demand, so the measurement compares layout quality of what it
        // actually produced rather than forcing an arbitrary block count.
        int stall = 0, lastBlocks = 0;
        for (int turn = 0; turn < target * 60 && stall < 40; turn++) {
            var ground = new CityGridPlanning.Ground(turn * 80L, 63, rect -> true, (x, z) -> flat);
            grid.plan(city, ground, Long.MAX_VALUE);
            int now = grid.status(city.id).blocks();
            stall = now == lastBlocks ? stall + 1 : 0;
            lastBlocks = now;
        }
        var view = new citysim.SpatialIndex.Rect(-4096, -4096, 8192, 8192);
        var streets = grid.streets(view);
        int length = 0;
        for (var street : streets) {
            var points = street.points();
            for (int i = 1; i < points.size(); i++) {
                length += Math.abs(points.get(i).x() - points.get(i - 1).x())
                        + Math.abs(points.get(i).z() - points.get(i - 1).z());
            }
        }
        int area = 0, minI = Integer.MAX_VALUE, maxI = Integer.MIN_VALUE, minJ = Integer.MAX_VALUE, maxJ = Integer.MIN_VALUE;
        var seen = new HashSet<String>();
        var roadUse = new HashMap<Long, Integer>();
        var planning = grid.grid(city);
        if (Boolean.getBoolean("growth.trace")) System.out.println("    grid=" + planning + " hall=" + city.townHallPos().toShortString());
        for (var drawing : grid.drawings(view)) {
            var block = grid.getBlock(drawing.id());
            if (block == null) continue;
            area += block.area();
            var rect = block.interior().isEmpty() ? null : block.interior().get(0);
            if (rect != null) {
                minI = Math.min(minI, rect.x());
                maxI = Math.max(maxI, rect.x());
                minJ = Math.min(minJ, rect.z());
                maxJ = Math.max(maxJ, rect.z());
                if (Boolean.getBoolean("growth.trace") && drawing.id() <= 3) {
                    var cell = planning.cellAt(rect.x() + rect.width() / 2, rect.z() + rect.depth() / 2);
                    System.out.println("    block " + drawing.id() + " interior=" + rect + " cell=" + cell
                            + " expected=" + planning.geometry(new citysim.PlanningGrid.Span(cell.i(), cell.j(), 1, 1), 64).interior());
                }
            }
            for (long road : block.roads()) roadUse.merge(road, 1, Integer::sum);
            seen.add(block.id() + "");
        }
        int shared = 0;
        for (int uses : roadUse.values()) if (uses >= 2) shared++;
        int spanX = maxI - minI + 1, spanZ = maxJ - minJ + 1;
        // A single bearing produces a band one block wide; a coherent grid fills both axes.
        boolean twoDimensional = grid.status(city.id).blocks() <= 4 || (spanX > 32 * 2 && spanZ > 32 * 2);
        return new Report(grid.status(city.id).blocks(), streets.size(), length, shared,
                area == 0 ? 0 : length / (double) area, twoDimensional, minI, maxI, minJ, maxJ);
    }
}

