package citysim;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Persistent spatial configuration of one city for the v2 model. Everything needed to rebuild the
 * same hierarchy, road levels, corridors and conventions is here; generated geometry (cells,
 * streets, parcels) is derived and never stored.
 *
 * <p>A {@code SpatialConfig} belongs to a city, not to the world: two cities founded at different
 * places have different origins, and a reload reconstructs the identical grid from the stored
 * numbers alone.
 */
public final class SpatialConfig {
    public enum Strategy { ORTHOGONAL, RADIAL, ORGANIC, AXIAL }

    /** Generator version. A different value means generated geometry may differ; saves are migrated. */
    public static final int GENERATOR_VERSION = 1;

    private final long seed;
    private final int originX;
    private final int originZ;
    private final Strategy strategy;
    private final int baseSize;
    private final int generatorVersion;
    private final RoadSpec roadSpec;

    /** Road hierarchy: reserved corridor and built width per road level (index 1..5). */
    public record RoadSpec(int[] reserved, int[] built) {
        public RoadSpec {
            if (reserved == null || built == null || reserved.length != 6 || built.length != 6)
                throw new IllegalArgumentException("exactly five road levels expected");
            for (int level = 1; level <= 5; level++) {
                if (reserved[level] < 1 || built[level] < 1 || built[level] > reserved[level])
                    throw new IllegalArgumentException("invalid widths for road level " + level);
            }
        }

        public static RoadSpec defaults() {
            return new RoadSpec(new int[]{0, 4, 8, 16, 24, 32}, new int[]{0, 1, 3, 5, 7, 9});
        }

        public int reserved(int level) { return reserved[level]; }
        public int built(int level) { return built[level]; }
    }

    public SpatialConfig(long seed, int originX, int originZ, Strategy strategy, int baseSize,
                         int generatorVersion, RoadSpec roadSpec) {
        this.seed = seed;
        this.originX = originX;
        this.originZ = originZ;
        this.strategy = Objects.requireNonNull(strategy);
        this.baseSize = baseSize;
        if (generatorVersion < 1) throw new IllegalArgumentException("invalid generator version");
        this.generatorVersion = generatorVersion;
        this.roadSpec = Objects.requireNonNull(roadSpec);
    }

    public static SpatialConfig founding(long seed, int originX, int originZ) {
        return new SpatialConfig(seed, originX, originZ, Strategy.ORTHOGONAL, HierarchicalGrid.BASE, GENERATOR_VERSION,
                RoadSpec.defaults());
    }

    public long seed() { return seed; }
    public int originX() { return originX; }
    public int originZ() { return originZ; }
    public Strategy strategy() { return strategy; }
    public int baseSize() { return baseSize; }
    public int generatorVersion() { return generatorVersion; }
    public RoadSpec roadSpec() { return roadSpec; }
}
