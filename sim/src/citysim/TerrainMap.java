package citysim;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Soil-grid view for the v2 planner: the planner asks only for the columns it needs. A column
 * with no entry is "missing observation" (null); a column with a sample is an observation
 * whatever its surface. The planner never writes this data, never flattens it.
 */
public final class TerrainMap {
    private static final class Cell {
        TerrainSample sample;
    }

    private final java.util.HashMap<Long, TerrainSample> columns = new java.util.HashMap<>();
    private final int minX, minZ, maxX, maxZ;
    private final int infiniteElevation; // != Integer.MIN_VALUE: an implicit flat plain at this elevation

    public TerrainMap(int minX, int minZ, int width, int depth) {
        this.minX = minX; this.minZ = minZ; this.maxX = minX + width - 1; this.maxZ = minZ + depth - 1;
        this.infiniteElevation = Integer.MIN_VALUE;
    }

    private TerrainMap(int elevation) {
        this.minX = -1_000_000; this.minZ = -1_000_000; this.maxX = 1_000_000; this.maxZ = 1_000_000;
        this.infiniteElevation = elevation;
    }

    /** An unbounded flat observed plain: no dense storage, for large-scale stress tests only. */
    public static TerrainMap infiniteFlat(int y) { return new TerrainMap(y); }

    /** A fully observed flat plain at elevation y. */
    public static TerrainMap flat(int minX, int minZ, int width, int depth, int y) {
        var map = new TerrainMap(minX, minZ, width, depth);
        for (int z = minZ; z <= minZ + depth - 1; z++) for (int x = minX; x <= minX + width - 1; x++) map.put(x, z, TerrainSample.dry(y));
        return map;
    }

    /** A fully observed map, values set by the caller. */
    public TerrainMap fill(int y) {
        for (int z = minZ; z <= maxZ; z++) for (int x = minX; x <= maxX; x++) columns.put(key(x, z), TerrainSample.dry(y));
        return this;
    }

    public void put(int x, int z, TerrainSample sample) {
        if (x < minX || x > maxX || z < minZ || z > maxZ) throw new IllegalArgumentException("outside terrain map: " + x + "," + z);
        if (sample == null || sample.surface() == TerrainSample.Surface.UNKNOWN || sample.y() == null) columns.remove(key(x, z));
        else columns.put(key(x, z), sample);
    }

    public void remove(int x, int z) { columns.remove(key(x, z)); }

    /** Observed soil at a column, or null when the observation is missing. */
    public TerrainSample at(int x, int z) {
        if (infiniteElevation != Integer.MIN_VALUE) {
            TerrainSample s = columns.get(key(x, z));
            return s != null ? s : TerrainSample.dry(infiniteElevation);
        }
        return columns.get(key(x, z));
    }

    public boolean observed(int x, int z) {
        if (infiniteElevation != Integer.MIN_VALUE) return true;
        return columns.containsKey(key(x, z));
    }

    public int observedColumns() { return columns.size(); }

    public int minX() { return minX; }
    public int minZ() { return minZ; }
    public int maxX() { return maxX; }
    public int maxZ() { return maxZ; }

    private static long key(int x, int z) { return ((long) x << 32) | (z & 0xffffffffL); }
}
