package com.livingcity.web;

import citysim.DevelopmentRegion;
import citysim.DevelopmentRegion.Cell;
import citysim.LandSuitability;
import citysim.LandSuitability.Evaluation;
import citysim.LandSuitability.Settings;
import citysim.LandSuitability.Source;
import citysim.LandSuitability.Usage;
import citysim.TerrainProfile;
import com.livingcity.data.CityMapSnapshot.Tile;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/** Stores ranking and development hints for a world's immutable terrain observations. */
public final class ConstructionTerrainCache {
    private static final int REGION_LIMIT = 32;
    private static final int REGION_SIDE = DevelopmentRegion.MAX_SIDE;
    private static final Set<String> GROUND = Set.of(
            "grass_block", "dirt", "coarse_dirt", "rooted_dirt", "podzol", "mycelium", "mud",
            "stone", "deepslate", "tuff", "granite", "andesite", "diorite", "calcite",
            "sand", "red_sand", "gravel", "clay", "terracotta", "snow_block", "packed_ice");

    /**
     * Man-made paving and built floors are known walkable ground: their height is the surface a
     * city actually stands on. Roofs, stairs and slabs are not — they sit above the natural grade
     * and would inflate the fitted plane. {@link #sample} therefore admits a paved column only
     * when its height agrees with the natural ground of the same chunk.
     */
    private static final Set<String> PAVED = Set.of(
            "dirt_path", "gravel", "cobblestone", "stone_bricks", "smooth_stone", "stone_slab",
            "andesite", "diorite", "granite", "bricks", "mossy_cobblestone", "mossy_stone_bricks",
            "polished_andesite", "polished_diorite", "polished_granite", "deepslate_tiles",
            "deepslate_bricks", "polished_deepslate", "tuff_bricks", "chiseled_stone_bricks",
            "oak_planks", "spruce_planks", "birch_planks", "jungle_planks", "acacia_planks",
            "dark_oak_planks", "mangrove_planks", "cherry_planks", "bamboo_planks", "crimson_planks",
            "warped_planks", "wooden_slab", "oak_slab", "spruce_slab", "birch_slab", "white_wool");

    /** A paved column may sit at most this far above the natural ground to still count as floor. */
    private static final int PAVED_TOLERANCE = 2;

    /** Below this many natural columns a chunk cannot define the reference plane for paving. */
    private static final int NATURAL_REFERENCE_MIN = 32;

    record Summary(TerrainProfile profile, boolean dry, boolean water) {
        double slopeCost() {
            return profile.hasGrade() ? profile.grade() + profile.roughness() / 16 : 0.5;
        }
    }

    record Metrics(long hits, long misses, long computations, long invalidations,
                   long evictions, long regionsHit, long regionRebuild) {}

    static final class Token {
        private final Cell cell;
        private final Entry entry;
        private final long ticket;
        private Token(Cell cell, Entry entry, long ticket) {
            this.cell = cell;
            this.entry = entry;
            this.ticket = ticket;
        }
    }

    private static final class Entry {
        WeakReference<TerrainAtlas.Observation> observation = new WeakReference<>(null);
        Summary summary;
        Analysis analysis;
        Evaluation persisted;
        long latestTicket;
    }

    private record Analysis(WeakReference<TerrainAtlas.Observation> observation, boolean seeded,
                            int seaLevel, String generatorIdentity, CompletableFuture<Evaluation> result) {
        boolean matches(TerrainAtlas.Observation candidate, int level, String identity) {
            return seaLevel == level && Objects.equals(generatorIdentity, identity) && (seeded ? candidate == null
                    : candidate != null && observation.get() == candidate);
        }
    }

    private record RegionKey(int x, int z, int width, int depth, int maxEdgeDifference) {
        boolean containsWithHalo(Cell cell) {
            return cell.x() >= (long) x - 1 && cell.x() <= (long) x + width
                    && cell.z() >= (long) z - 1 && cell.z() <= (long) z + depth;
        }
    }

    private final Object lock = new Object();
    private final int capacity;
    private final MapDiagnostics diagnostics;
    private final LinkedHashMap<Cell, Entry> chunks = new LinkedHashMap<>(16, .75f, true);
    private final LinkedHashMap<RegionKey, CompletableFuture<DevelopmentRegion>> regions =
            new LinkedHashMap<>(16, .75f, true);
    private Settings settings = Settings.defaults();
    private long revision, nextTicket;
    private long hits, misses, computations, invalidations, evictions, regionsHit, regionRebuild;

    public ConstructionTerrainCache(int capacity) {
        this(capacity, new MapDiagnostics());
    }

    ConstructionTerrainCache(int capacity, MapDiagnostics diagnostics) {
        if (capacity < 1) throw new IllegalArgumentException("Capacity must be positive");
        this.capacity = capacity;
        this.diagnostics = diagnostics;
    }

    Token begin(int x, int z) {
        var cell = new Cell(x, z);
        synchronized (lock) {
            var entry = chunks.computeIfAbsent(cell, ignored -> new Entry());
            if (chunks.size() > capacity) {
                var iterator = chunks.keySet().iterator();
                Cell evicted = iterator.next();
                iterator.remove();
                clearRegions(evicted);
                evictions++;
            }
            return new Token(cell, entry, ++nextTicket);
        }
    }

    public void configure(Settings next) {
        Objects.requireNonNull(next);
        synchronized (lock) {
            if (settings.equals(next)) return;
            settings = next;
            invalidations += chunks.size();
            chunks.clear();
            regions.clear();
        }
    }

    void invalidate(int x, int z) {
        var cell = new Cell(x, z);
        synchronized (lock) {
            if (chunks.remove(cell) != null) invalidations++;
            clearRegions(cell);
        }
    }

    public Evaluation ready(int x, int z) {
        long started = diagnostics.start();
        try {
        synchronized (lock) {
            var entry = chunks.get(new Cell(x, z));
            var evaluation = ready(entry);
            if (evaluation == null) misses++;
            else hits++;
            return evaluation;
        }
        } finally { diagnostics.finish(MapDiagnostics.Stage.CACHE, started); }
    }

    private static Evaluation ready(Entry entry) {
        return entry == null || entry.analysis == null ? null : entry.analysis.result().getNow(null);
    }

    Evaluation readyLand(int x, int z, int seaLevel, Settings requestedSettings, String generatorIdentity) {
        long started = diagnostics.start();
        try {
            synchronized (lock) {
                var entry = chunks.get(new Cell(x, z));
                if (!settings.equals(requestedSettings) || entry == null || entry.analysis == null
                        || entry.analysis.seaLevel() != seaLevel
                        || !Objects.equals(entry.analysis.generatorIdentity(), generatorIdentity)) return null;
                var value = ready(entry);
                if (value == null || entry.persisted != value) return null;
                hits++;
                return value;
            }
        } finally {
            diagnostics.finish(MapDiagnostics.Stage.CACHE, started);
        }
    }

    boolean isCurrent(Token token, Evaluation result, Settings requestedSettings) {
        synchronized (lock) {
            return valid(token, requestedSettings) && ready(token.entry) == result;
        }
    }

    boolean markPersisted(Token token, Evaluation result, Settings requestedSettings) {
        synchronized (lock) {
            if (!valid(token, requestedSettings) || ready(token.entry) != result) return false;
            token.entry.persisted = result;
            return true;
        }
    }

    Metrics metrics() {
        synchronized (lock) {
            return new Metrics(hits, misses, computations, invalidations, evictions, regionsHit, regionRebuild);
        }
    }

    Summary summary(TerrainAtlas.Observation observation) {
        var token = begin(observation.x(), observation.z());
        Summary previous;
        synchronized (lock) {
            previous = token.entry.summary;
            if (previous != null && token.entry.observation.get() == observation) return previous;
        }

        var summary = calculate(observation);
        synchronized (lock) {
            if (chunks.get(token.cell) != token.entry) return summary;
            if (token.entry.observation.get() == observation && token.entry.summary != null) return token.entry.summary;
            if (token.entry.summary == previous) remember(token.entry, observation, summary);
        }
        return summary;
    }

    Evaluation analyze(int x, int z, TerrainAtlas.Observation observation, BiFunction<Integer, Integer, Tile> seed,
                       int seaLevel, Settings requestedSettings) {
        return analyze(begin(x, z), observation, seed, seaLevel, requestedSettings);
    }

    /** Offline adapters share the same bounded feature cache as the live map. */
    public Evaluation estimate(int x, int z, BiFunction<Integer, Integer, Tile> seed, int seaLevel) {
        var cached = ready(x, z);
        return cached == null ? analyze(x, z, null, seed, seaLevel, settings) : cached;
    }

    Evaluation analyze(Token token, TerrainAtlas.Observation observation, BiFunction<Integer, Integer, Tile> seed,
                       int seaLevel, Settings requestedSettings) {
        return analyze(token, observation, seed, seaLevel, requestedSettings, null, null);
    }

    Evaluation analyze(Token token, TerrainAtlas.Observation observation, BiFunction<Integer, Integer, Tile> seed,
                       int seaLevel, Settings requestedSettings, String generatorIdentity, Evaluation stored) {
        if (observation != null && (observation.x() != token.cell.x() || observation.z() != token.cell.z())) {
            throw new IllegalArgumentException("Observation belongs to a different chunk");
        }
        Analysis analysis;
        Summary observedSummary = null;
        long evaluationRevision = 0;
        synchronized (lock) {
            if (!valid(token, requestedSettings)) return null;
            analysis = token.entry.analysis;
            boolean matching = analysis != null && analysis.matches(observation, seaLevel, generatorIdentity);
            if (!matching && token.ticket < token.entry.latestTicket) return null;
            token.entry.latestTicket = Math.max(token.entry.latestTicket, token.ticket);
            if (matching) {
                hits++;
            } else {
                if (ready(token.entry) != null) clearRegions(token.cell);
                analysis = new Analysis(new WeakReference<>(observation), observation == null, seaLevel, generatorIdentity,
                        new CompletableFuture<>());
                token.entry.analysis = analysis;
                token.entry.persisted = null;
                if (observation != null && token.entry.observation.get() == observation) {
                    observedSummary = token.entry.summary;
                }
                evaluationRevision = ++revision;
                misses++;
                if (stored == null) computations++;
            }
        }
        if (evaluationRevision == 0) {
            var result = analysis.result().join();
            synchronized (lock) {
                return valid(token, requestedSettings) && token.entry.analysis == analysis ? result : null;
            }
        }

        try {
            Evaluation evaluation;
            if (stored != null) {
                evaluation = new Evaluation(stored.profile(), stored.source(), stored.biome(), evaluationRevision,
                        stored.classification(), stored.reason(), stored.cost());
            } else if (observation == null) {
                evaluation = seedEvaluation(token.cell, seed, seaLevel, requestedSettings, evaluationRevision);
            } else {
                if (observedSummary == null) {
                    try (var timing = diagnostics.measure(MapDiagnostics.Stage.FEATURE)) { observedSummary = calculate(observation); }
                }
                evaluation = evaluate(observedSummary.profile(), Source.OBSERVED, ground(observation), seaLevel,
                        requestedSettings, evaluationRevision);
            }
            synchronized (lock) {
                if (!valid(token, requestedSettings) || token.entry.analysis != analysis) evaluation = null;
                else if (evaluation != null) {
                    if (observation != null && observedSummary != null) remember(token.entry, observation, observedSummary);
                    clearRegions(token.cell);
                } else {
                    token.entry.analysis = null;
                }
                analysis.result().complete(evaluation);
            }
            return evaluation;
        } catch (RuntimeException | Error failure) {
            synchronized (lock) {
                if (token.entry.analysis == analysis) token.entry.analysis = null;
                analysis.result().completeExceptionally(failure);
            }
            throw failure;
        }
    }

    private boolean valid(Token token, Settings expected) {
        return settings.equals(expected) && chunks.get(token.cell) == token.entry;
    }

    DevelopmentRegion readyRegion(int minX, int minZ, int width, int depth, int maxEdgeDifference) {
        var key = new RegionKey(minX, minZ, width, depth, maxEdgeDifference);
        synchronized (lock) {
            var job = regions.get(key);
            var result = job == null ? null : job.getNow(null);
            if (result != null) regionsHit++;
            return result;
        }
    }

    DevelopmentRegion regions(int minX, int minZ, int width, int depth, int maxEdgeDifference) {
        if (width < 1 || width > REGION_SIDE || depth < 1 || depth > REGION_SIDE) {
            throw new IllegalArgumentException("Region dimensions must be between 1 and " + REGION_SIDE);
        }
        var key = new RegionKey(minX, minZ, width, depth, maxEdgeDifference);
        CompletableFuture<DevelopmentRegion> job;
        Map<Cell, Evaluation> snapshot = null;
        synchronized (lock) {
            job = regions.get(key);
            if (job != null) {
                regionsHit++;
            } else {
                job = new CompletableFuture<>();
                regions.put(key, job);
                if (regions.size() > REGION_LIMIT) regions.remove(regions.keySet().iterator().next());
                snapshot = new HashMap<>();
                long fromX = Math.max(Integer.MIN_VALUE, (long) minX - 1);
                long toX = Math.min(Integer.MAX_VALUE, (long) minX + width);
                long fromZ = Math.max(Integer.MIN_VALUE, (long) minZ - 1);
                long toZ = Math.min(Integer.MAX_VALUE, (long) minZ + depth);
                for (long z = fromZ; z <= toZ; z++) {
                    for (long x = fromX; x <= toX; x++) {
                        var cell = new Cell((int) x, (int) z);
                        var evaluation = ready(chunks.get(cell));
                        if (evaluation != null) snapshot.put(cell, evaluation);
                    }
                }
                regionRebuild++;
            }
        }
        if (snapshot == null) {
            var result = job.join();
            synchronized (lock) {
                return regions.get(key) == job ? result : null;
            }
        }
        try {
            DevelopmentRegion result;
            try (var timing = diagnostics.measure(MapDiagnostics.Stage.REGION, width * depth)) {
                result = DevelopmentRegion.analyze(minX, minZ, width, depth, snapshot, maxEdgeDifference);
            }
            synchronized (lock) {
                if (regions.get(key) != job) result = null;
                job.complete(result);
            }
            return result;
        } catch (RuntimeException | Error failure) {
            synchronized (lock) {
                if (regions.get(key) == job) regions.remove(key);
                job.completeExceptionally(failure);
            }
            throw failure;
        }
    }

    private void clearRegions(Cell cell) {
        regions.keySet().removeIf(key -> key.containsWithHalo(cell));
    }

    private static void remember(Entry entry, TerrainAtlas.Observation observation, Summary summary) {
        entry.observation = new WeakReference<>(observation);
        entry.summary = summary;
    }

    private static List<Tile> ground(TerrainAtlas.Observation observation) {
        return observation.ground().isEmpty() ? observation.tiles() : observation.ground();
    }

    private static Summary calculate(TerrainAtlas.Observation observation) {
        var tiles = ground(observation);
        // The natural ground of this chunk is the reference that separates a walkable paved floor
        // from a roof or an overhang. Without enough natural columns the filter stays disabled.
        int reference = naturalGroundReference(tiles);
        var profile = TerrainProfile.calculate((x, z) -> {
            int index = z * 16 + x;
            return index >= tiles.size() ? null : sample(tiles.get(index), false, reference);
        });
        boolean dry = observation.tiles().stream().anyMatch(tile -> !tile.water() && !tile.lava());
        boolean water = observation.tiles().stream().anyMatch(Tile::water);
        return new Summary(profile, dry, water);
    }

    /**
     * Median height of the natural ground columns in a chunk. Trees, leaves and liquids are
     * excluded. Returns {@link Integer#MIN_VALUE} when the chunk has too few natural columns to
     * define a reference, which disables paved-floor recognition for that chunk.
     */
    private static int naturalGroundReference(List<Tile> tiles) {
        var heights = new java.util.ArrayList<Integer>(tiles.size());
        for (var tile : tiles) {
            if (tile.water() || tile.lava()) continue;
            if (tile.material() == null || !GROUND.contains(tile.material())) continue;
            heights.add(tile.y());
        }
        if (heights.size() < NATURAL_REFERENCE_MIN) return Integer.MIN_VALUE;
        heights.sort(null);
        return heights.get(heights.size() / 2);
    }

    private static TerrainProfile.Sample sample(Tile tile, boolean seeded) {
        return sample(tile, seeded, Integer.MIN_VALUE);
    }

    private static TerrainProfile.Sample sample(Tile tile, boolean seeded, int reference) {
        var surface = tile.lava() ? TerrainProfile.Surface.LAVA
                : tile.water() ? TerrainProfile.Surface.WATER
                : seeded || tile.material() != null && GROUND.contains(tile.material()) ? TerrainProfile.Surface.DRY
                : walkable(tile, reference) ? TerrainProfile.Surface.DRY
                : TerrainProfile.Surface.UNKNOWN;
        return new TerrainProfile.Sample(tile.y(), surface);
    }

    /** Paved floors count as known ground only when they lie on the natural grade, not on a roof. */
    private static boolean walkable(Tile tile, int reference) {
        if (reference == Integer.MIN_VALUE || tile.material() == null) return false;
        if (!PAVED.contains(tile.material())) return false;
        return Math.abs(tile.y() - reference) <= PAVED_TOLERANCE;
    }

    private Evaluation seedEvaluation(Cell cell, BiFunction<Integer, Integer, Tile> seed,
                                             int seaLevel, Settings settings, long revision) {
        var tiles = new java.util.ArrayList<Tile>(16);
        var samples = new TerrainProfile.Sample[16];
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                var tile = seed.apply(cell.x() * 4 + x, cell.z() * 4 + z);
                if (tile == null) return null;
                samples[z * 4 + x] = sample(tile, true);
                tiles.add(tile);
            }
        }
        TerrainProfile profile;
        try (var timing = diagnostics.measure(MapDiagnostics.Stage.FEATURE)) {
            profile = TerrainProfile.calculate((x, z) -> samples[(z / 4) * 4 + x / 4]);
        }
        return evaluate(profile, Source.SEED, tiles, seaLevel, settings, revision);
    }

    private Evaluation evaluate(TerrainProfile profile, Source source, List<Tile> tiles,
                                       int seaLevel, Settings settings, long revision) {
        var counts = new TreeMap<String, Integer>();
        for (var tile : tiles) {
            if (tile.biome() != null) counts.merge(tile.biome(), 1, Integer::sum);
        }
        String biome = "unknown";
        int count = 0;
        for (var entry : counts.entrySet()) {
            if (entry.getValue() <= count) continue;
            biome = entry.getKey();
            count = entry.getValue();
        }
        try (var timing = diagnostics.measure(MapDiagnostics.Stage.CLASSIFY)) {
            return LandSuitability.evaluate(profile, source, biome, revision, seaLevel, Usage.ORDINARY, settings);
        }
    }
}
