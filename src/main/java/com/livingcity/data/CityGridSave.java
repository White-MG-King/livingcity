package com.livingcity.data;

import citysim.RoadGrid;
import citysim.RoadNetwork.Point;
import citysim.SpatialIndex.Rect;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

/** Optional extension. Roads and spatial claims keep using their existing save sections. */
final class CityGridSave {
    private CityGridSave() {}

    static NbtCompound write(CityGridPlanning.Save save) {
        var tag = new NbtCompound();
        tag.putInt("version", 2);
        tag.putLong("nextBlock", save.nextBlock());
        tag.putLongArray("roads", save.roads().stream().mapToLong(Long::longValue).toArray());
        var blocks = new NbtList();
        for (var block : save.blocks()) {
            var row = new NbtCompound();
            row.putLong("id", block.id());
            row.putInt("city", block.city());
            row.putInt("area", block.area());
            row.putString("state", block.state());
            row.putLongArray("roads", block.roads().stream().mapToLong(Long::longValue).toArray());
            int[] points = new int[block.ring().size() * 3];
            int i = 0;
            for (var p : block.ring()) {
                points[i++] = p.x(); points[i++] = p.y(); points[i++] = p.z();
            }
            row.putIntArray("ring", points);
            int[] cells = new int[block.interior().size() * 4];
            i = 0;
            for (var r : block.interior()) {
                cells[i++] = r.x(); cells[i++] = r.z(); cells[i++] = r.width(); cells[i++] = r.depth();
            }
            row.putIntArray("interior", cells);
            var ground = block.terrain();
            row.putInt("minY", ground.minY()); row.putInt("maxY", ground.maxY());
            row.putDouble("meanCost", ground.meanCost());
            row.putInt("observed", ground.observed()); row.putInt("estimated", ground.estimated());
            blocks.add(row);
        }
        tag.put("blocks", blocks);
        var settings = new NbtList();
        for (var item : save.settings()) {
            var row = new NbtCompound();
            var trait = item.trait();
            row.putInt("city", item.city());
            row.putString("style", trait.style().name());
            row.putIntArray("trait", new int[]{trait.spacing(), trait.regularity(), trait.enclosure(), trait.mainRatio(),
                    trait.reserveBias(), trait.compactness(), trait.terrainAdaptation(), trait.expansionReserve()});
            settings.add(row);
        }
        tag.put("settings", settings);
        // Only the authoritative planning parameters are stored; base grid cells are implicit and
        // are never written, so a large city costs no extra save space.
        var grids = new NbtList();
        for (var grid : save.grids()) {
            var row = new NbtCompound();
            row.putInt("city", grid.city());
            row.putIntArray("grid", new int[]{grid.originX(), grid.originZ(), grid.spacingX(), grid.spacingZ(),
                    grid.redlineX(), grid.redlineZ()});
            if (grid.strict()) row.putBoolean("strict", true);
            grids.add(row);
        }
        tag.put("grids", grids);
        tag.putIntArray("roadTests", save.testCities().stream().mapToInt(Integer::intValue).toArray());
        return tag;
    }

    static CityGridPlanning.Save read(NbtCompound tag) {
        if (tag.isEmpty()) return null;
        int version = tag.getInt("version");
        if (version < 1 || version > 2) throw new IllegalArgumentException("Unknown street planning version");
        long next = tag.getLong("nextBlock");
        if (next < 1) throw new IllegalArgumentException("Invalid street block ID sequence");
        var roads = ids(tag.getLongArray("roads"));
        var blocks = new ArrayList<CityGridPlanning.Block>();
        var unique = new HashSet<Long>();
        var savedBlocks = tag.getList("blocks", NbtElement.COMPOUND_TYPE);
        for (int at = 0; at < savedBlocks.size(); at++) {
            var row = savedBlocks.getCompound(at);
            long id = row.getLong("id");
            int city = row.getInt("city"), area = row.getInt("area");
            String state = row.getString("state");
            int[] points = row.getIntArray("ring"), cells = row.getIntArray("interior");
            if (id <= 0 || id >= next || !unique.add(id) || city <= 0 || area < 64
                    || !state.equals("AWAITING_PREPARATION") || points.length < 12 || points.length % 3 != 0
                    || points.length > 768 || cells.length == 0 || cells.length % 4 != 0 || cells.length > 102400)
                throw new IllegalArgumentException("Invalid saved street block");
            var ring = new ArrayList<Point>();
            for (int i = 0; i < points.length; i += 3) ring.add(new Point(points[i], points[i + 1], points[i + 2]));
            var interior = new ArrayList<Rect>();
            long sum = 0;
            for (int i = 0; i < cells.length; i += 4) {
                var rect = new Rect(cells[i], cells[i + 1], cells[i + 2], cells[i + 3]);
                if (rect.width() > 160 || rect.depth() > 160) throw new IllegalArgumentException("Invalid street block extent");
                sum += (long) rect.width() * rect.depth();
                interior.add(rect);
            }
            int minY = row.getInt("minY"), maxY = row.getInt("maxY");
            int observed = row.getInt("observed"), estimated = row.getInt("estimated");
            double cost = row.getDouble("meanCost");
            if (area != sum || area > 25600 || maxY < minY || !Double.isFinite(cost) || cost < 0 || observed < 0 || estimated < 0)
                throw new IllegalArgumentException("Invalid street block summary");
            blocks.add(new CityGridPlanning.Block(id, city, ring, ids(row.getLongArray("roads")), interior, area,
                    new CityGridPlanning.Terrain(minY, maxY, cost, observed, estimated), state));
        }

        var settings = new ArrayList<CityGridPlanning.Settings>();
        var cities = new HashSet<Integer>();
        var savedSettings = tag.getList("settings", NbtElement.COMPOUND_TYPE);
        for (int i = 0; i < savedSettings.size(); i++) {
            var row = savedSettings.getCompound(i);
            int city = row.getInt("city");
            int[] v = row.getIntArray("trait");
            if (v.length != 8 || city < 1 || !cities.add(city)) throw new IllegalArgumentException("Invalid city planning traits");
            settings.add(new CityGridPlanning.Settings(city, new RoadGrid.Trait(RoadGrid.Style.valueOf(row.getString("style")),
                    v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7])));
        }
        List<Integer> tests = version == 1 ? List.of()
                : Arrays.stream(tag.getIntArray("roadTests")).filter(id -> id > 0).distinct().boxed().toList();
        // The grid section is optional: saves written before unified planning derive a grid from the
        // administrative anchor on first use, which keeps historical layouts untouched.
        var grids = new ArrayList<CityGridPlanning.GridSetting>();
        var gridRows = tag.getList("grids", NbtElement.COMPOUND_TYPE);
        var gridCities = new HashSet<Integer>();
        for (int i = 0; i < gridRows.size(); i++) {
            var row = gridRows.getCompound(i);
            int city = row.getInt("city");
            int[] v = row.getIntArray("grid");
            if (v.length != 6 || city < 1 || !gridCities.add(city)) {
                throw new IllegalArgumentException("Invalid city planning grid");
            }
            grids.add(new CityGridPlanning.GridSetting(city, v[0], v[1], v[2], v[3], v[4], v[5], row.getBoolean("strict")));
        }
        return new CityGridPlanning.Save(next, roads, List.copyOf(blocks), List.copyOf(settings), tests, List.copyOf(grids));
    }

    private static List<Long> ids(long[] array) {
        var unique = new HashSet<Long>();
        for (long id : array) if (id <= 0 || !unique.add(id)) throw new IllegalArgumentException("Invalid road ID");
        return Arrays.stream(array).boxed().toList();
    }
}
