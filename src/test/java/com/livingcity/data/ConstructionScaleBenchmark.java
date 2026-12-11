package com.livingcity.data;

import citysim.BuildingKind;
import citysim.CityConfig;
import citysim.CityEconomy;
import citysim.CityLedger;
import citysim.PlannerCycle;
import citysim.Stockpile;
import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;

/** Fixed ledger fixture used with either dev.7.4 or the current core. */
public final class ConstructionScaleBenchmark {
    private static final int CYCLES = 60;
    private static final int REPEATS = 9;
    private static final ThreadMXBean ALLOCATIONS = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);

    private record Sample(long nanos, long bytes, int houses, long roads, double labor, double built, double farm,
                          double ops, double food, long p95Nanos) {}

    public static void main(String[] args) {
        if (ALLOCATIONS != null && ALLOCATIONS.isThreadAllocatedMemorySupported()) {
            ALLOCATIONS.setThreadAllocatedMemoryEnabled(true);
        }
        boolean typed = Arrays.asList(args).contains("typed");
        System.out.println("population,cycles,houses,roads,hours_produced,hours_build,hours_farm,hours_ops,food,cycles_per_second,allocated_bytes_per_cycle,p95_ms");
        for (int population : new int[]{50, 500, 2500, 10000}) {
            for (int i = 0; i < 5; i++) run(population, typed);
            var times = new long[REPEATS];
            var allocations = new long[REPEATS];
            var latencies = new long[REPEATS];
            Sample sample = null;
            for (int i = 0; i < REPEATS; i++) {
                sample = run(population, typed);
                times[i] = sample.nanos();
                allocations[i] = sample.bytes();
                latencies[i] = sample.p95Nanos();
            }
            Arrays.sort(times);
            Arrays.sort(allocations);
            Arrays.sort(latencies);
            System.out.printf(Locale.ROOT, "%d,%d,%d,%d,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%d,%.3f%n",
                    population, CYCLES, sample.houses(), sample.roads(), sample.labor(), sample.built(), sample.farm(),
                    sample.ops(), sample.food(), CYCLES * 1e9 / times[REPEATS / 2],
                    allocations[REPEATS / 2] < 0 ? -1 : allocations[REPEATS / 2] / CYCLES,
                    latencies[REPEATS / 2] / 1e6);
        }
    }

    private static Sample run(int population, boolean typed) {
        var config = new CityConfig();
        config.birthChance = config.immigrantChance = 0;
        config.requireBuildingMaterials = true;
        var city = new CityLedger(7195, config);
        city.population = population;
        city.foodPoints = population * 200.0;
        city.timber = city.stone = 100_000;
        if (typed) provisionStock(city, population);
        for (int i = 1; i <= 64; i++) city.requestRoad(i, 0, 8, 2, 1);

        var cycles = new long[CYCLES];
        long bytes = allocatedBytes(), start = System.nanoTime();
        for (int i = 0; i < CYCLES; i++) {
            long cycle = System.nanoTime();
            PlannerCycle.step(city);
            cycles[i] = System.nanoTime() - cycle;
        }
        long elapsed = System.nanoTime() - start;
        long used = bytes < 0 ? -1 : allocatedBytes() - bytes;
        Arrays.sort(cycles);
        return new Sample(elapsed, used, city.countActive(BuildingKind.HOUSE),
                city.roadOrders.values().stream().filter(order -> order.delivered).count(),
                city.totalLaborProduced, city.totalBuildHours, city.totalFarmHours, city.totalOpsHours, city.foodPoints,
                cycles[(int) Math.ceil(CYCLES * 0.95) - 1]);
    }

    private static void provisionStock(CityLedger city, int population) {
        int planks = (population * 7 + 63) / 64;
        int stone = (population * 4 + 63) / 64;
        for (int i = 0; i < (planks + stone + 63) / 54; i++) city.placeExisting(BuildingKind.WAREHOUSE, 0);
        city.timber = city.stone = 0;
        city.enableEconomy();
        for (int i = 0; i < planks; i++) {
            city.economy.stock.setPlayerSlot(i, new Stockpile.Goods("minecraft:oak_planks", 64, 64, ""));
        }
        for (int i = 0; i < stone; i++) {
            city.economy.stock.setPlayerSlot(planks + i, new Stockpile.Goods(CityEconomy.STONE, 64, 64, ""));
        }
        city.economy.refresh(city);
    }

    private static long allocatedBytes() {
        return ALLOCATIONS == null ? -1 : ALLOCATIONS.getCurrentThreadAllocatedBytes();
    }
}
