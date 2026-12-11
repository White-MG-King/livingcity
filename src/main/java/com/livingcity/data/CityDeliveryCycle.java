package com.livingcity.data;

import citysim.PlannerCycle;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayDeque;
import java.util.List;
import java.util.function.Predicate;

/** Prepares necessary plot decisions before the ledger's single server-thread commit. */
public final class CityDeliveryCycle {
    private static final int MAX_IDLE_TICKS = 12;
    private record Pending(CityData city, boolean primed) {}

    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private boolean open;
    private long lastProgress, rotation;

    public boolean prepare(List<CityData> cities, long tick, long deadline, Predicate<BlockPos> inside) {
        if (!open) {
            open = true;
            lastProgress = tick;
            if (!cities.isEmpty()) {
                int first = Math.floorMod(rotation++, cities.size());
                for (int i = 0; i < cities.size(); i++) {
                    var city = cities.get((first + i) % cities.size());
                    if (city.isFounded() && !city.harness().city.constructionProjects().isEmpty()) {
                        pending.add(new Pending(city, false));
                    }
                }
            }
        }
        while (!pending.isEmpty() && System.nanoTime() < deadline) {
            var entry = pending.removeFirst();
            var city = entry.city();
            if (!entry.primed()) {
                PlannerCycle.prepareConstruction(city.harness().city);
                if (!city.land.development.needsPlot(city, tick)) {
                    lastProgress = tick;
                    continue;
                }
            }
            long progress = city.land.development.searchProgress();
            var result = city.land.development.prepareProject(city, tick, deadline, inside);
            if (result != CityDevelopment.Preparation.IN_PROGRESS
                    || city.land.development.searchProgress() != progress) lastProgress = tick;
            if (result == CityDevelopment.Preparation.IN_PROGRESS
                    || result == CityDevelopment.Preparation.SUCCEEDED && city.land.development.needsPlot(city, tick)) {
                pending.addLast(new Pending(city, true));
            }
        }
        if (!pending.isEmpty() && tick - lastProgress < MAX_IDLE_TICKS) return false;
        while (!pending.isEmpty()) pending.removeFirst().city().land.development.deferProject();
        open = false;
        return true;
    }

    public void commit(CityData city) {
        PlannerCycle.step(city.harness().city, city.land.development::prepared);
        city.land.development.afterCycle(city);
        city.registry.roadWorks().settlePaid(city);
    }

    public void backfill(CityData city, long tick, long deadline, Predicate<BlockPos> inside) {
        city.land.development.backfill(city, tick, deadline, inside);
    }

    public String status(CityData city) {
        var development = city.land.development;
        return (open && pending.stream().anyMatch(entry -> entry.city() == city) ? "核心回合等待选址 · " : "")
                + development.decisionReason(city) + " · 待物化 " + development.materializationCount();
    }
}
