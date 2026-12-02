package com.livingcity.web;

import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.Set;

/** dev.2 cache reference from 9195dfd, used only by the optional benchmark. */
final class Dev2ConstructionTerrainCache {
    private static final Set<String> GROUND = Set.of(
            "grass_block", "dirt", "coarse_dirt", "rooted_dirt", "podzol", "mycelium", "mud",
            "stone", "deepslate", "tuff", "granite", "andesite", "diorite", "calcite",
            "sand", "red_sand", "gravel", "clay", "terracotta", "snow_block", "packed_ice");

    record Summary(Dev2TerrainProfile profile, boolean dry, boolean water) {
        double slopeCost() {
            return profile.hasGrade() ? profile.grade() + profile.roughness() / 16 : 0.5;
        }
    }

    private record Key(int x, int z) {}
    private record Entry(WeakReference<TerrainAtlas.Observation> observation, Summary summary) {
        boolean matches(TerrainAtlas.Observation candidate) {
            return observation.get() == candidate;
        }
    }

    private final int capacity;
    private final LinkedHashMap<Key, Entry> summaries = new LinkedHashMap<>(16, .75f, true);
    private long hits, misses;

    Dev2ConstructionTerrainCache(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("Capacity must be positive");
        this.capacity = capacity;
    }

    Summary summary(TerrainAtlas.Observation observation) {
        var key = new Key(observation.x(), observation.z());
        Entry previous;
        synchronized (summaries) {
            previous = summaries.get(key);
            if (previous != null && previous.matches(observation)) {
                hits++;
                return previous.summary();
            }
            misses++;
        }

        var summary = calculate(observation);
        synchronized (summaries) {
            var current = summaries.get(key);
            if (current != null && current.matches(observation)) return current.summary();
            // A different calculation won the race. Keep its entry and use our own result.
            if (current != previous) return summary;
            summaries.put(key, new Entry(new WeakReference<>(observation), summary));
            if (summaries.size() > capacity) summaries.remove(summaries.keySet().iterator().next());
        }
        return summary;
    }

    long hits() { return hits; }
    long misses() { return misses; }

    private static Summary calculate(TerrainAtlas.Observation observation) {
        var tiles = observation.tiles();
        var profile = Dev2TerrainProfile.calculate((x, z) -> {
            int index = z * 16 + x;
            if (index >= tiles.size()) return null;
            var tile = tiles.get(index);
            var surface = tile.lava() ? Dev2TerrainProfile.Surface.LAVA
                    : tile.water() ? Dev2TerrainProfile.Surface.WATER
                    : tile.material() != null && GROUND.contains(tile.material()) ? Dev2TerrainProfile.Surface.DRY
                    : Dev2TerrainProfile.Surface.UNKNOWN;
            return new Dev2TerrainProfile.Sample(tile.y(), surface);
        });
        boolean dry = tiles.stream().anyMatch(tile -> !tile.water() && !tile.lava());
        boolean water = tiles.stream().anyMatch(tile -> tile.water());
        return new Summary(profile, dry, water);
    }
}
