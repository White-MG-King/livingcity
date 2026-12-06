package citysim;

import java.util.Objects;

/** Road hierarchy, corridor geometry, and terrain constraints shared by street planners. */
public final class RoadGrid {
    /** Preferred spacing range accepted by {@link Trait}. */
    public static final int MIN_SPACING = 24;
    public static final int MAX_SPACING = 64;
    private static final double[] GRADES = {0.50, 0.40, 0.30, 0.20, 0.12};
    private static final int[] RADII = {0, 2, 4, 8, 16};
    private static final int[] CAPACITIES = {12, 24, 48, 96, 192};
    private static final double[] BUILD_COSTS = {1.0, 2.0, 4.0, 8.0, 16.0};
    private static final double[] MAINTENANCE_COSTS = {0.05, 0.10, 0.20, 0.40, 0.80};
    private static final String[] ERAS = {"founding", "town", "city", "metropolis", "capital"};

    private RoadGrid() {}

    /** Supported plan families. Only {@link #ORTHOGONAL} is implemented today. */
    public enum Style { ORTHOGONAL, RADIAL, ORGANIC, AXIAL }

    /**
     * Stable description of a local grid. Percent fields are in the inclusive
     * range 0..100. {@code reserveBias} is 0..2. Fields not used by the simple
     * geometry are retained for external scoring.
     */
    public record Trait(Style style, int spacing, int regularity, int enclosure, int mainRatio,
                        int reserveBias, int compactness, int terrainAdaptation, int expansionReserve) {
        public Trait {
            Objects.requireNonNull(style, "style");
            if (spacing < MIN_SPACING || spacing > MAX_SPACING) {
                throw new IllegalArgumentException("spacing must be in " + MIN_SPACING + ".." + MAX_SPACING);
            }
            percent("regularity", regularity);
            percent("enclosure", enclosure);
            percent("mainRatio", mainRatio);
            percent("compactness", compactness);
            percent("terrainAdaptation", terrainAdaptation);
            percent("expansionReserve", expansionReserve);
            if (reserveBias < 0 || reserveBias > 2) {
                throw new IllegalArgumentException("reserveBias must be in 0..2");
            }
        }

        public static Trait standard() {
            return new Trait(Style.ORTHOGONAL, 32, 90, 80, 25, 0, 70, 70, 50);
        }

        private static int percent(String name, int value) {
            if (value < 0 || value > 100) {
                throw new IllegalArgumentException(name + " must be a percentage in 0..100");
            }
            return value;
        }
    }

    /**
     * Standard road hierarchy. The suggested redline is {@link #redlineWidth()}
     * and the default paving is {@link #pavingWidth()}.
     */
    public enum Level {
        ALLEY(4, 2),
        LOCAL(8, 4),
        COLLECTOR(16, 8),
        ARTERIAL(32, 16),
        STRATEGIC(64, 32);

        private final int redlineWidth;
        private final int pavingWidth;

        Level(int redlineWidth, int pavingWidth) {
            this.redlineWidth = redlineWidth;
            this.pavingWidth = pavingWidth;
        }

        public int redlineWidth() { return redlineWidth; }
        public int pavingWidth() { return pavingWidth; }
    }

    /** Returns the stable specification for a hierarchy level. */
    public static RoadNetwork.Spec spec(Level level) {
        Objects.requireNonNull(level, "level");
        int index = level.ordinal();
        return new RoadNetwork.Spec(level.name(), index + 1, level.pavingWidth(), level.redlineWidth(),
                GRADES[index], RADII[index], CAPACITIES[index], true,
                BUILD_COSTS[index], MAINTENANCE_COSTS[index], ERAS[index]);
    }

    /**
     * Aggregate cross-section widths. Every component is a total width in
     * blocks, not a per-side width. The four paved components sum to the
     * specification's paving width; adding {@code reserved} gives its reserve.
     */
    public record Section(int lanes, int sidewalks, int greenery, int median, int reserved) {
        public Section {
            if (lanes < 0 || sidewalks < 0 || greenery < 0 || median < 0 || reserved < 0) {
                throw new IllegalArgumentException("Section widths cannot be negative");
            }
        }

        public int pavedWidth() { return lanes + sidewalks + greenery + median; }

        public int totalWidth() { return pavedWidth() + reserved; }

        public static Section section(RoadNetwork.Spec spec) {
            return RoadGrid.section(spec);
        }
    }

    /**
     * Builds a deterministic, legal section for any valid specification,
     * including non-standard historical specifications with odd reserve widths.
     */
    public static Section section(RoadNetwork.Spec spec) {
        Objects.requireNonNull(spec, "spec");
        int paved = spec.paveWidth();
        int sidewalks = paved / 4;
        int greenery = paved / 8;
        int median = paved >= 8 ? Math.max(1, paved / 8) : 0;
        int lanes = paved - sidewalks - greenery - median;
        return new Section(lanes, sidewalks, greenery, median, spec.reserveWidth() - paved);
    }

    /**
     * Re-specifies an existing road at {@code target}, keeping the existing
     * reserve width. Returns {@code null} when the target's suggested redline
     * does not fit inside that reserve. Callers remain responsible for rejecting
     * duplicate or downgrade requests.
     */
    public static RoadNetwork.Spec upgraded(RoadNetwork.Spec existing, Level target) {
        Objects.requireNonNull(existing, "existing");
        Objects.requireNonNull(target, "target");
        RoadNetwork.Spec requested = spec(target);
        if (requested.reserveWidth() > existing.reserveWidth()) return null;
        return new RoadNetwork.Spec(requested.id(), requested.level(), requested.paveWidth(),
                existing.reserveWidth(), requested.maxGrade(), requested.minRadius(),
                requested.capacity(), requested.frontage(), requested.buildCost(),
                requested.maintenanceCost(), requested.era());
    }

    /**
     * Logical delivery cost in work hours. It grows with length, hierarchy and
     * the reserved corridor, so a wide strategic corridor is never paid like a
     * four-block alley. Physical block work is not charged a second time.
     */
    public static double buildHours(RoadNetwork.Spec spec, int length) {
        Objects.requireNonNull(spec, "spec");
        if (length < 1) throw new IllegalArgumentException("Road length must be positive");
        return length * (0.35 * spec.buildCost() + 0.04 * spec.reserveWidth() + 0.01 * spec.paveWidth());
    }

    /** Minimal material claim paid once when a road's logical work completes. */
    public static int buildTimber(RoadNetwork.Spec spec, int length) {
        Objects.requireNonNull(spec, "spec");
        return Math.max(1, (length + 7) / 8);
    }

    public static int buildStone(RoadNetwork.Spec spec, int length) {
        Objects.requireNonNull(spec, "spec");
        return Math.max(1, (length + 15) / 16);
    }

    /** Additional hours for widening a section inside the existing redline. */
    public static double upgradeHours(RoadNetwork.Spec existing, RoadNetwork.Spec target, int length) {
        Objects.requireNonNull(existing, "existing");
        Objects.requireNonNull(target, "target");
        if (length < 1) throw new IllegalArgumentException("Road length must be positive");
        int widened = Math.max(0, target.paveWidth() - existing.paveWidth());
        int stepped = Math.max(0, target.level() - existing.level());
        return length * (0.4 + 0.15 * widened + 0.1 * stepped);
    }

    public static int upgradeTimber(RoadNetwork.Spec existing, RoadNetwork.Spec target, int length) {
        return Math.max(1, (int) Math.ceil(length * Math.max(1, target.paveWidth() - existing.paveWidth()) / 16.0));
    }

    public static int upgradeStone(RoadNetwork.Spec existing, RoadNetwork.Spec target, int length) {
        return Math.max(1, (int) Math.ceil(length * Math.max(1, target.paveWidth() - existing.paveWidth()) / 32.0));
    }

    public static boolean allowedGround(LandSuitability.Evaluation value, Edge edge, int seaLevel,
                                        LandSuitability.Settings thresholds) {
        if (value == null || !value.ordinary() || value.profile() == null) return false;
        var profile = value.profile();
        // Coverage is the classifier's business; liquids are not. Requiring zero unknown columns
        // here would reject every chunk that already carries the city's own roads and buildings.
        if (profile.waterSamples() != 0 || profile.lavaSamples() != 0) return false;
        if (edge == null) return true;
        var road = LandSuitability.evaluate(profile, value.source(), value.biome(), value.revision(), seaLevel,
                LandSuitability.Usage.ROAD, thresholds);
        return road.reason() == LandSuitability.Reason.SPECIAL_USE && profile.grade() <= edge.spec().maxGrade()
                && Math.abs(profile.meanDryHeight() - edge.a().y()) <= 5 && profile.localRelief() <= 5;
    }

    /** One planned road segment; y is constant in the local template. */
    public record Edge(RoadNetwork.Point a, RoadNetwork.Point b, RoadNetwork.Spec spec) {
        public Edge {
            Objects.requireNonNull(a, "a");
            Objects.requireNonNull(b, "b");
            Objects.requireNonNull(spec, "spec");
        }

        /** Occupied redline footprint of this edge. */
        public SpatialIndex.Rect footprint() {
            return redline(a, b, spec.reserveWidth());
        }
    }

    /**
     * Inclusive integer redline rectangle. Each axis spans
     * {@code [min-(width-1)/2, max+width/2]}, so an even width is one block
     * wider on the positive side. Works for points, axis-aligned roads and
     * negative coordinates since the extent is computed in the world axes.
     */
    public static SpatialIndex.Rect redline(RoadNetwork.Point a, RoadNetwork.Point b, int width) {
        Objects.requireNonNull(a, "a");
        Objects.requireNonNull(b, "b");
        if (width < 1) throw new IllegalArgumentException("width must be positive");
        long before = (width - 1L) / 2L;
        long after = width / 2L;
        long minX = Math.min(a.x(), b.x());
        long maxX = Math.max(a.x(), b.x());
        long minZ = Math.min(a.z(), b.z());
        long maxZ = Math.max(a.z(), b.z());
        long lowX = minX - before;
        long highX = maxX + after;
        long lowZ = minZ - before;
        long highZ = maxZ + after;
        long rectWidth = highX - lowX + 1L;
        long rectDepth = highZ - lowZ + 1L;
        if (lowX < Integer.MIN_VALUE || highX > Integer.MAX_VALUE
                || lowZ < Integer.MIN_VALUE || highZ > Integer.MAX_VALUE
                || rectWidth > Integer.MAX_VALUE || rectDepth > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Redline footprint is outside integer geometry");
        }
        return new SpatialIndex.Rect((int) lowX, (int) lowZ, (int) rectWidth, (int) rectDepth);
    }

    private static Level advance(Level level, int steps) {
        int index = Math.min(Level.values().length - 1, level.ordinal() + steps);
        return Level.values()[index];
    }

    public static RoadNetwork.Spec growthStreet(Trait trait, boolean backbone) {
        return reserve(backbone && trait.mainRatio() > 0 ? Level.LOCAL : Level.ALLEY, trait.reserveBias());
    }

    private static RoadNetwork.Spec reserve(Level level, int bias) {
        var road = spec(level);
        return new RoadNetwork.Spec(road.id(), road.level(), road.paveWidth(), advance(level, bias).redlineWidth(),
                road.maxGrade(), road.minRadius(), road.capacity(), road.frontage(), road.buildCost(), road.maintenanceCost(), road.era());
    }

}
