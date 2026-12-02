package com.livingcity.data;

import citysim.BuildingEntry;
import citysim.BuildingKind;
import com.livingcity.stage.CityBlueprint;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.math.BlockPos;

import java.util.*;
import java.util.function.BiFunction;

/** Provisional map positions, never physical anchors or evidence of real terrain validation. */
final class CityVirtualSites {
    private final Map<Integer, CityPlot> plots = new LinkedHashMap<>();
    private int cursor;
    private int terrainCursor;

    Map<Integer, CityPlot> plots() { return Collections.unmodifiableMap(plots); }
    CityPlot plot(int id) { return plots.get(id); }
    void remove(CityData city, int id) {
        if (plots.remove(id) != null && city.registry != null) city.registry.spaces().virtual(city, id, null);
    }

    private void place(CityData city, int id, CityPlot plot) {
        plots.put(id, plot);
        if (city.registry != null) city.registry.spaces().virtual(city, id, plot);
    }

    void update(CityData city, BiFunction<Integer, Integer, CityMapSnapshot.Tile> map) {
        update(city, map, ignored -> true, ignored -> false);
    }
    void update(CityData city, BiFunction<Integer, Integer, CityMapSnapshot.Tile> map,
                java.util.function.Predicate<CityPlot> ordinary, java.util.function.Predicate<CityPlot> rejected) {
        var ledger = city.harness().city;
        var pending = ledger.buildings.stream().filter(b -> city.land.awaitingSync(city, b)).toList();
        var ids = new HashSet<Integer>();
        for (var building : pending) ids.add(building.id);
        var retired = plots.entrySet().stream().filter(e -> !ids.contains(e.getKey())
                || city.land.mapPlots().containsKey(e.getKey())
                || city.land.overlapsParcel(e.getValue(), e.getValue().chunkKeys()))
                .map(Map.Entry::getKey).toList();
        for (int id : retired) remove(city, id);
        // Revisit one provisional building, retaining unknown forecasts until data is available.
        if (!pending.isEmpty()) {
            var building = pending.get(Math.floorMod(terrainCursor++, pending.size()));
            var plot = plots.get(building.id);
            if (plot != null && building.kind != BuildingKind.PORT && building.kind != BuildingKind.MINE
                    && rejected.test(plot)) remove(city, building.id);
        }
        var chunks = List.copyOf(city.land.chunks);
        if (chunks.isEmpty()) return;
        // Bounded map-only work. Missing hints remain provisional and never acquire tickets.
        int attempts = 0;
        for (BuildingEntry building : pending) {
            if (plots.containsKey(building.id) || city.land.mapPlots().containsKey(building.id)) continue;
            if (building.kind == BuildingKind.PORT && city.land.portSite() != null) {
                place(city, building.id, city.land.portSite().plot());
                continue;
            }
            var definition=citysim.BuildingDefinitions.get(building.kind);
            if (definition == null || building.kind == BuildingKind.PORT) continue;
            for (int n = 0; n < chunks.size() * 4 && attempts < 128; n++, attempts++) {
                int index = Math.floorMod(cursor++, chunks.size() * 4);
                long key = chunks.get(index / 4);
                int x = CityData.xOf(key) * 16 + 1 + (index % 2) * 7;
                int z = CityData.zOf(key) * 16 + 1 + (index % 4 / 2) * 7;
                CityPlot plot = new CityPlot(x, z, definition.width(), definition.depth());
                var hall = city.townHallPos();
                if (plot.intersects(new CityPlot(hall.getX() - 1, hall.getZ() - 1, 3, 3))
                        || plot.chunkKeys().stream().anyMatch(k -> !city.land.chunks.contains(k))
                        || city.land.overlapsParcel(plot, plot.chunkKeys())
                        || city.registry != null && !city.registry.spaces().buildingAvailable(city, building.id, plot)
                        || plots.values().stream().anyMatch(plot::intersects)
                        || city.land.portSite() != null && plot.intersects(city.land.portSite().plot())
                        || city.land.mapQuarry() != null && plot.contains(city.land.mapQuarry())
                        || city.anchors().stream().anyMatch(plot::contains)) continue;
                var tile = map.apply(x + definition.width() / 2, z + definition.depth() / 2);
                if (tile != null && (tile.water() || tile.lava())) continue;
                if (building.kind != BuildingKind.MINE && !ordinary.test(plot)) continue;
                place(city, building.id, plot);
                break;
            }
            if (attempts >= 128) break;
        }
    }

    BlockPos marker(CityData city, BuildingEntry building) {
        var plot = city.land.mapPlots().getOrDefault(building.id, plots.get(building.id));
        return plot == null ? city.townHallPos()
                : new BlockPos(plot.x() + plot.width() / 2, city.townHallPos().getY(), plot.z() + plot.depth() / 2);
    }

    void write(NbtCompound root) {
        var tag = new NbtCompound();
        plots.forEach((id, plot) -> tag.put(id.toString(), plot.write()));
        root.put("virtualSites", tag);
    }
    void read(NbtCompound root) {
        var tag = root.getCompound("virtualSites");
        for (String id : tag.getKeys()) plots.put(Integer.parseInt(id), CityPlot.read(tag.getCompound(id)));
    }
}
