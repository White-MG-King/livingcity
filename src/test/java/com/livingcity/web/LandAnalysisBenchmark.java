package com.livingcity.web;

import citysim.LandSuitability;
import com.livingcity.data.CityMapSnapshot.Tile;
import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/** Optional dev.2/dev.3 comparison on fixed synthetic observations. */
public final class LandAnalysisBenchmark {
    private static final int SEED = 268628;
    private static final int SIDE = 8;
    private static final int CAMPAIGNS = 32;
    private static final int HOT_REPEATS = 8;
    private static final int ROUNDS = 3;
    private static final int SEA_LEVEL = 63;
    private static final LandSuitability.Settings SETTINGS = LandSuitability.Settings.defaults();
    private static volatile Object sink;

    private LandAnalysisBenchmark() {}

    public static void main(String[] args) {
        ThreadMXBean allocations = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!allocations.isThreadAllocatedMemoryEnabled()) allocations.setThreadAllocatedMemoryEnabled(true);
        List<TerrainAtlas.Observation> samples = observations();
        verifyComparableProfiles(samples);
        System.out.printf("Seed %d, %dx%d observed chunks, %d independent caches per round.%n", SEED, SIDE, SIDE, CAMPAIGNS);
        System.out.println("Region measurements use ready chunk profiles. dev.2 has no development-region stage.");
        for (int round = 0; round <= ROUNDS; round++) {
            boolean report = round > 0;
            if (report) System.out.println("Round " + round);
            if (round % 2 == 0) {
                dev2(samples, allocations, report);
                dev3(samples, allocations, report);
            } else {
                dev3(samples, allocations, true);
                dev2(samples, allocations, true);
            }
        }
    }

    private static void dev2(List<TerrainAtlas.Observation> samples, ThreadMXBean allocations, boolean report) {
        var caches = new Dev2ConstructionTerrainCache[CAMPAIGNS];
        for (int i = 0; i < caches.length; i++) caches[i] = new Dev2ConstructionTerrainCache(samples.size());
        int count = CAMPAIGNS * samples.size();
        measure("dev.2 feature cold", count, allocations, report, () -> legacyFeatures(caches, samples, 1));
        measure("dev.2 feature hot", count * HOT_REPEATS, allocations, report,
                () -> legacyFeatures(caches, samples, HOT_REPEATS));
        if (report) {
            long hits = 0, misses = 0;
            for (var cache : caches) {
                hits += cache.hits();
                misses += cache.misses();
            }
            printHits("dev.2 feature", hits, misses);
        }
    }

    private static void dev3(List<TerrainAtlas.Observation> samples, ThreadMXBean allocations, boolean report) {
        var caches = new ConstructionTerrainCache[CAMPAIGNS];
        for (int i = 0; i < caches.length; i++) caches[i] = new ConstructionTerrainCache(samples.size());
        int count = CAMPAIGNS * samples.size();
        measure("dev.3 feature cold", count, allocations, report, () -> currentFeatures(caches, samples, 1));
        measure("dev.3 feature hot", count * HOT_REPEATS, allocations, report,
                () -> currentFeatures(caches, samples, HOT_REPEATS));
        measure("dev.3 region cold", CAMPAIGNS, allocations, report, () -> regions(caches, 1));
        measure("dev.3 region hot", CAMPAIGNS * HOT_REPEATS, allocations, report, () -> regions(caches, HOT_REPEATS));
        if (report) {
            long chunkHits = 0, chunkMisses = 0, regionHits = 0, regionRebuilds = 0;
            for (var cache : caches) {
                var metrics = cache.metrics();
                chunkHits += metrics.hits();
                chunkMisses += metrics.misses();
                regionHits += metrics.regionsHit();
                regionRebuilds += metrics.regionRebuild();
            }
            printHits("dev.3 feature", chunkHits, chunkMisses);
            printHits("dev.3 region", regionHits, regionRebuilds);
        }
    }

    private static void legacyFeatures(Dev2ConstructionTerrainCache[] caches, List<TerrainAtlas.Observation> samples,
                                       int repeats) {
        for (int repeat = 0; repeat < repeats; repeat++) {
            for (var cache : caches) {
                for (var observation : samples) sink = cache.summary(observation);
            }
        }
    }

    private static void currentFeatures(ConstructionTerrainCache[] caches, List<TerrainAtlas.Observation> samples,
                                        int repeats) {
        for (int repeat = 0; repeat < repeats; repeat++) {
            for (var cache : caches) {
                for (var observation : samples) {
                    sink = cache.analyze(observation.x(), observation.z(), observation, null, SEA_LEVEL, SETTINGS);
                }
            }
        }
    }

    private static void regions(ConstructionTerrainCache[] caches, int repeats) {
        for (int repeat = 0; repeat < repeats; repeat++) {
            for (var cache : caches) sink = cache.regions(0, 0, SIDE, SIDE, SETTINGS.maxEdgeDifference());
        }
    }

    private static void measure(String label, int count, ThreadMXBean allocations, boolean report, Runnable work) {
        long id = Thread.currentThread().getId();
        long allocatedBefore = allocations.getThreadAllocatedBytes(id);
        long started = System.nanoTime();
        work.run();
        long elapsed = System.nanoTime() - started;
        long allocated = allocations.getThreadAllocatedBytes(id) - allocatedBefore;
        if (report) {
            System.out.printf(Locale.ROOT, "%s: %.2f us/op, %.0f ops/s, %d bytes/op%n",
                    label, elapsed / 1000.0 / count, count * 1_000_000_000.0 / elapsed, allocated / count);
        }
    }

    private static void printHits(String label, long hits, long misses) {
        System.out.printf(Locale.ROOT, "%s combined hit rate: %.1f%% (%d hits, %d misses)%n",
                label, hits * 100.0 / (hits + misses), hits, misses);
    }

    private static List<TerrainAtlas.Observation> observations() {
        Random random = new Random(SEED);
        var observations = new ArrayList<TerrainAtlas.Observation>();
        for (int z = 0; z < SIDE; z++) {
            for (int x = 0; x < SIDE; x++) {
                var tiles = new ArrayList<Tile>(256);
                for (int i = 0; i < 256; i++) {
                    boolean water = x == SIDE - 1 && random.nextInt(4) < 3;
                    boolean lava = x == 0 && z == 0 && i == 25;
                    int height = SEA_LEVEL + (x + z) / 4 + (i % 16 + i / 16) / 8 + random.nextInt(3);
                    tiles.add(new Tile(height, "plains", water, lava ? "lava" : water ? "water" : "grass_block", lava));
                }
                observations.add(new TerrainAtlas.Observation(x, z, 1, true, tiles));
            }
        }
        return observations;
    }

    private static void verifyComparableProfiles(List<TerrainAtlas.Observation> samples) {
        var oldCache = new Dev2ConstructionTerrainCache(samples.size());
        var newCache = new ConstructionTerrainCache(samples.size());
        for (var observation : samples) {
            var before = oldCache.summary(observation).profile();
            var after = newCache.analyze(observation.x(), observation.z(), observation, null, SEA_LEVEL, SETTINGS).profile();
            if (before.drySamples() != after.drySamples() || before.waterSamples() != after.waterSamples()
                    || before.lavaSamples() != after.lavaSamples() || before.unknownSamples() != after.unknownSamples()
                    || !close(before.grade(), after.grade()) || !close(before.roughness(), after.roughness())) {
                throw new AssertionError("Shared profile results differ for " + observation.x() + "," + observation.z());
            }
        }
    }

    private static boolean close(double a, double b) {
        return Double.isNaN(a) && Double.isNaN(b) || Math.abs(a - b) < 1e-6;
    }
}
