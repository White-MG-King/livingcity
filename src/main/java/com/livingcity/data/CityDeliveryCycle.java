package com.livingcity.data;

import citysim.DevelopmentPolicy;
import citysim.PlannerCycle;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayDeque;
import java.util.List;
import java.util.function.Predicate;

/** Prepares necessary plot decisions before the ledger's single server-thread commit. */
public final class CityDeliveryCycle {
    private static final int MAX_WAIT_TICKS = 12;
    private static final int CITY_SLICES = 4;
    private final ArrayDeque<CityData> pending = new ArrayDeque<>();
    private boolean open;
    private long started, rotation;

    public boolean prepare(List<CityData> cities, long tick, long deadline, Predicate<BlockPos> inside) {
        if (!open) {
            open = true;
            started = tick;
            if (!cities.isEmpty()) {
                int first = Math.floorMod(rotation++, cities.size());
                for (int i = 0; i < cities.size(); i++) {
                    var city = cities.get((first + i) % cities.size());
                    if (needsPlot(city)) pending.add(city);
                }
            }
        }
        int slices = Math.min(CITY_SLICES, pending.size());
        for (int i = 0; i < slices && System.nanoTime() < deadline; i++) {
            var city = pending.removeFirst();
            var result = city.land.development.prepareProject(city, tick, deadline, inside);
            if (result == CityDevelopment.Preparation.IN_PROGRESS) pending.addLast(city);
        }
        if (!pending.isEmpty() && tick - started < MAX_WAIT_TICKS) return false;
        while (!pending.isEmpty()) pending.removeFirst().land.development.deferProject();
        open = false;
        return true;
    }

    private static boolean needsPlot(CityData city) {
        var project = city.harness().city.activeProject;
        return city.isFounded() && !city.land.hallMissing && project != null && !project.paused
                && project.targetId < 0 && DevelopmentPolicy.ordinary(project.kind)
                && !city.land.development.prepared(project.reservedBuildingId);
    }

    public void commit(CityData city) {
        PlannerCycle.step(city.harness().city, city.land.development::prepared);
        city.land.development.afterCycle(city);
    }

    public void backfill(CityData city, long tick, long deadline, Predicate<BlockPos> inside) {
        city.land.development.backfill(city, tick, deadline, inside);
    }

    public String status(CityData city) {
        var development = city.land.development;
        return (open && pending.contains(city) ? "核心回合等待选址 · " : "")
                + development.decisionReason(city) + " · 待物化 " + development.materializationCount();
    }
}
