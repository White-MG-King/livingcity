/**
 * Grows logical cities on a fixed flat terrain sample and optionally exports their layouts.
 * Run the same fixture against the baseline and current planner.
 */
package com.livingcity.data;

import citysim.BuildingKind;
import citysim.LandSuitability;
import citysim.TerrainProfile;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;

public final class GrowthMeasurement {
    private GrowthMeasurement() {}

    private record Report(int blocks, int roads, int roadLength, int sharedSides,
                          double lengthPerArea, boolean twoDimensional, int minI, int maxI, int minJ, int maxJ) {}

    public static void main(String[] args) throws IOException {
        Path output = args.length == 0 ? null : Files.createDirectories(Path.of(args[0]));
        System.out.println("=== Growth measurement (fixed flat logical terrain) ===");
        for (int target : new int[]{10, 50, 100, 500}) {
            long started = System.nanoTime();
            var report = measure(target, output);
            long elapsed = (System.nanoTime() - started) / 1_000_000;
            System.out.printf("target=%-4d %s%n", target, report);
            System.out.printf("           planning wall time %d ms for %d blocks%n", elapsed, report.blocks());
        }
    }

    private static Report measure(int target, Path output) throws IOException {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        var ledger = city.harness().city;
        // Enough housing demand that the planner always has a reason to grow. Population must
        // exceed the bed count, otherwise the planner correctly reports that existing blocks can
        // absorb the demand and no new block is planned at all.
        for (int i = 0; i < target * 24; i++) ledger.placeExisting(BuildingKind.HOUSE, 4);
        ledger.population = ledger.totalBeds() + target * 4;
        var profile = TerrainProfile.calculate((x, z) -> new TerrainProfile.Sample(64, TerrainProfile.Surface.DRY));
        var flat = LandSuitability.evaluate(profile, LandSuitability.Source.OBSERVED, "plains", 1, 63,
                LandSuitability.Usage.ORDINARY, registry.rules().land());
        var grid = registry.gridPlanning();
        // Unlimited territory so the measurement isolates layout quality from the cap.
        while (!registry.rules().unlimited()) registry.rules().toggleUnlimited();
        int stall = 0, lastBlocks = 0;
        for (int turn = 0; turn < target * 60 && stall < 48 && lastBlocks < target; turn++) {
            var ground = new CityGridPlanning.Ground(turn * 80L, 63, rect -> true, (x, z) -> flat);
            grid.plan(city, ground, Long.MAX_VALUE);
            int now = grid.status(city.id).blocks();
            stall = now == lastBlocks ? stall + 1 : 0;
            lastBlocks = now;
        }
        var roads = grid.roadIds(city.id).stream().sorted().map(registry.roadNetwork().graph()::segment)
                .filter(java.util.Objects::nonNull).toList();
        var blocks = grid.snapshot().blocks();
        if (output != null) {
            writeLayout(output.resolve("layout-" + target + ".svg"), city.townHallPos(), roads, blocks);
        }
        int length = 0;
        for (var road : roads) {
            var points = road.points();
            for (int i = 1; i < points.size(); i++) {
                length += Math.abs(points.get(i).x() - points.get(i - 1).x())
                        + Math.abs(points.get(i).z() - points.get(i - 1).z());
            }
        }
        int area = 0, minI = Integer.MAX_VALUE, maxI = Integer.MIN_VALUE, minJ = Integer.MAX_VALUE, maxJ = Integer.MIN_VALUE;
        var roadUse = new HashMap<Long, Integer>();
        var planning = grid.grid(city);
        if (Boolean.getBoolean("growth.trace")) System.out.println("    grid=" + planning + " hall=" + city.townHallPos().toShortString());
        for (var drawing : blocks) {
            var block = drawing;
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
        }
        int shared = 0;
        for (int uses : roadUse.values()) if (uses >= 2) shared++;
        int spanX = maxI - minI + 1, spanZ = maxJ - minJ + 1;
        // A single bearing produces a band one block wide; a coherent grid fills both axes.
        boolean twoDimensional = grid.status(city.id).blocks() <= 4 || (spanX > 32 * 2 && spanZ > 32 * 2);
        return new Report(grid.status(city.id).blocks(), roads.size(), length, shared,
                area == 0 ? 0 : length / (double) area, twoDimensional, minI, maxI, minJ, maxJ);
    }

    private static void writeLayout(Path file, BlockPos hall, java.util.List<citysim.RoadNetwork.Segment> roads,
                                    java.util.List<CityGridPlanning.Block> blocks) throws IOException {
        int minX = hall.getX(), maxX = hall.getX(), minZ = hall.getZ(), maxZ = hall.getZ();
        for (var block : blocks) for (var point : block.ring()) {
            minX = Math.min(minX, point.x());
            maxX = Math.max(maxX, point.x());
            minZ = Math.min(minZ, point.z());
            maxZ = Math.max(maxZ, point.z());
        }
        int width = maxX - minX + 32, height = maxZ - minZ + 32;
        var svg = new StringBuilder();
        svg.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"900\" height=\"760\" viewBox=\"")
                .append(minX - 16).append(' ').append(minZ - 16).append(' ').append(width).append(' ')
                .append(height).append("\"><title>LivingCity logical streets and blocks</title>");
        rectangle(svg, minX - 16, minZ - 16, width, height, "#f4f2e8");
        for (var block : blocks) for (var lot : block.interior()) {
            rectangle(svg, lot.x(), lot.z(), lot.width(), lot.depth(), "#b5cc9e");
        }
        for (var road : roads) {
            svg.append("<polyline fill=\"none\" stroke=\"#405b4a\" stroke-width=\"")
                    .append(road.spec().reserveWidth()).append("\" points=\"");
            for (var point : road.points()) svg.append(point.x()).append(',').append(point.z()).append(' ');
            svg.append("\"/>");
        }
        rectangle(svg, hall.getX() - 2, hall.getZ() - 2, 5, 5, "#a04d32");
        Files.writeString(file, svg.append("</svg>\n").toString());
    }

    private static void rectangle(StringBuilder svg, int x, int z, int width, int height, String color) {
        svg.append("<rect x=\"").append(x).append("\" y=\"").append(z).append("\" width=\"").append(width)
                .append("\" height=\"").append(height).append("\" fill=\"").append(color).append("\"/>");
    }
}

