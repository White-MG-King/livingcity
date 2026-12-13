package com.livingcity.data;

import net.minecraft.world.chunk.WorldChunk;

import java.util.LinkedHashMap;
import java.util.Map;

/** Server-thread cache of the expensive part of foundation surveys. */
public final class GroundPreparation {
    private static final int CACHE_LIMIT = 256;
    private final Map<Long, Prepared> ready = new LinkedHashMap<>(32, .75f, true);
    private volatile Prepared active;

    /** Read-only diagnostics for the sampling pipeline. Not used for scheduling. */
    public record Diag(int cacheSize, long completions, long evictions, long invalidations,
                       long activeSwaps, long activeObjectResets, long invalidatedActive,
                       int activeCursor, long activeChunk, long lastProgressAgoNanos) {}

    private long completions, evictions, invalidations, activeSwaps, activeObjectResets, invalidatedActive;
    private volatile int activeCursor = -1;
    private volatile long lastProgressNanos;

    private static final class Prepared {
        final WorldChunk chunk;
        final CitySurface.Column[] ground = new CitySurface.Column[256];
        int cursor;

        Prepared(WorldChunk chunk) { this.chunk = chunk; }
    }

    public boolean advance(WorldChunk chunk, long deadline) {
        long key = chunk.getPos().toLong();
        // A prepared surface is position-keyed: it survives the chunk object being unloaded and
        // recreated, and is only dropped when the chunk's blocks actually change (invalidate).
        if (ready.containsKey(key)) return true;
        if (active == null || active.chunk != chunk) {
            if (active != null) {
                // The scheduler finished another chunk first: any partial columns of the previous
                // active chunk are discarded. Counted so diagnostics can tell starvation causes apart.
                if (active.chunk.getPos().toLong() == key) activeObjectResets++;
                else activeSwaps++;
            }
            active = new Prepared(chunk);
            activeCursor = 0;
        }
        int startX = chunk.getPos().getStartX(), startZ = chunk.getPos().getStartZ();
        while (active.cursor < 256 && System.nanoTime() < deadline) {
            int i = active.cursor++;
            active.ground[i] = CitySurface.constructionColumn(chunk, startX + (i & 15), startZ + (i >> 4));
            activeCursor = active.cursor;
            lastProgressNanos = System.nanoTime();
        }
        if (active.cursor < 256) return false;
        ready.put(key, active);
        completions++;
        if (ready.size() > CACHE_LIMIT) {
            ready.remove(ready.keySet().iterator().next());
            evictions++;
        }
        active = null;
        activeCursor = -1;
        return true;
    }

    public void invalidate(long key) {
        invalidations++;
        ready.remove(key);
        if (active != null && active.chunk.getPos().toLong() == key) {
            invalidatedActive++;
            active = null;
            activeCursor = -1;
        }
    }

    /** Copies an already prepared height surface. No column search is performed here. */
    public java.util.List<CityMapSnapshot.Tile> snapshot(WorldChunk chunk) {
        var entry = ready.get(chunk.getPos().toLong());
        if (entry == null) return java.util.List.of();
        var result = new java.util.ArrayList<CityMapSnapshot.Tile>(256);
        for (int i = 0; i < 256; i++) {
            int x = chunk.getPos().getStartX() + (i & 15);
            int z = chunk.getPos().getStartZ() + (i >> 4);
            int y = entry.ground[i].groundY();
            var state = chunk.getBlockState(new net.minecraft.util.math.BlockPos(x, y, z));
            var biome = chunk.getBiomeForNoiseGen(x >> 2, y >> 2, z >> 2);
            result.add(CityMapSnapshot.surfaceTile(y,
                    biome.getKey().map(key -> key.getValue().getPath()).orElse("unknown"), state));
        }
        return java.util.List.copyOf(result);
    }

    public boolean isReady(WorldChunk chunk) {
        return ready.containsKey(chunk.getPos().toLong());
    }

    CitySurface.Column column(WorldChunk chunk, int x, int z) {
        Prepared entry = ready.get(chunk.getPos().toLong());
        return entry != null ? entry.ground[(z & 15) * 16 + (x & 15)]
                : CitySurface.constructionColumn(chunk, x, z);
    }

    /** Read-only snapshot; safe to call from the map HTTP thread. */
    public Diag diag() {
        var now = active;
        long last = lastProgressNanos;
        return new Diag(ready.size(), completions, evictions, invalidations, activeSwaps,
                activeObjectResets, invalidatedActive, activeCursor,
                now == null ? Long.MIN_VALUE : now.chunk.getPos().toLong(),
                last == 0 ? -1 : (System.nanoTime() - last) / 1_000_000L);
    }
}
