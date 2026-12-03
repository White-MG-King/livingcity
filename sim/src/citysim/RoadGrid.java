package citysim;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure logical road-grid planning for dev.5.
 *
 * <p>This class only produces immutable plans. It does not read or mutate a
 * {@link RoadNetwork}, does not inspect terrain, and does not occupy spatial
 * claims. The caller is responsible for terrain, world-boundary, existing-road
 * and {@link SpatialIndex} admission checks, and for applying traffic only to
 * {@link RoadNetwork.State#DELIVERED} segments.</p>
 */
public final class RoadGrid {
    /** Inclusive range accepted by {@link Trait} and by the orthogonal draft. */
    public static final int MIN_SPACING = 24;
    public static final int MAX_SPACING = 64;
    /** A developable lot must retain at least this many blocks in both axes. */
    public static final int MIN_LOT_SIDE = 8;
    /** Hard bound for the whole local draft, in blocks. */
    public static final int MAX_SPAN = 160;

    /** Short stub from the anchor to the midpoint of the first row. */
    private static final int ACCESS_STEM = 8;
    /** Short continuation from the midpoint of the second row. */
    private static final int OUTLET_STEM = 8;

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
     * orthogonal template are retained for external scoring.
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

    public static boolean allowedGround(LandSuitability.Evaluation value, Edge edge, int seaLevel,
                                        LandSuitability.Settings thresholds) {
        if (value == null || !value.ordinary() || value.profile() == null) return false;
        var profile = value.profile();
        if (profile.unknownSamples() != 0 || profile.waterSamples() != 0 || profile.lavaSamples() != 0) return false;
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
     * A local plan. {@code outlet} is the outward end of the exit stub and is
     * {@code null} for an unsupported (future) style.
     */
    public record Draft(List<Edge> edges, List<SpatialIndex.Rect> lots, RoadNetwork.Point outlet) {
        public Draft {
            edges = List.copyOf(edges);
            lots = List.copyOf(lots);
        }

        public boolean isEmpty() { return edges.isEmpty() && lots.isEmpty() && outlet == null; }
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

    /**
     * Builds the orthogonal two-lot local template.
     *
     * <p>The anchor is joined by one entrance stub to the midpoint of the first
     * row. Seven segmented edges then outline two side-by-side blocks and their
     * central divider. One exit stub leaves the midpoint of the second row.
     * Nothing else is connected. For future styles the method returns an empty
     * draft. A spacing outside 24..64, or a spacing that leaves less than an
     * 8x8 developable rectangle after redlines, returns {@code null}.</p>
     *
     * <p>{@code legacyAccess} makes only the entrance stub use
     * {@link RoadNetwork.Spec#basic()}, under the assumption that the anchor is
     * the sole contact with an already delivered legacy road.</p>
     */
    public static Draft draft(RoadNetwork.Point anchor, RoadNetwork.Direction direction, Trait trait,
                              int spacing, boolean legacyAccess) {
        Objects.requireNonNull(anchor, "anchor");
        Objects.requireNonNull(direction, "direction");
        Objects.requireNonNull(trait, "trait");
        if (trait.style() != Style.ORTHOGONAL) return new Draft(List.of(), List.of(), null);
        if (spacing < MIN_SPACING || spacing > MAX_SPACING) return null;
        if (!coordinatesSafe(anchor)) return null;

        Level baseLevel = Level.ALLEY;
        Level mainLevel = advance(baseLevel, 1);
        int mainGroups = mainGroups(trait.mainRatio());
        Level centerLevel = mainGroups >= 1 ? mainLevel : baseLevel;
        Level sideLevel = mainGroups >= 2 ? mainLevel : baseLevel;
        Level rowLevel = mainGroups >= 3 ? mainLevel : baseLevel;
        Level rightLevel = sideLevel;
        if (trait.regularity() < 60) {
            // Lower regularity permits one side to be one step wider; higher
            // regularity keeps the two sides balanced.
            rightLevel = advance(rightLevel, 1);
        }

        RoadNetwork.Spec baseSpec = reserve(baseLevel, trait.reserveBias());
        RoadNetwork.Spec entrySpec = legacyAccess ? RoadNetwork.Spec.basic() : baseSpec;
        RoadNetwork.Spec exitSpec = baseSpec;
        RoadNetwork.Spec centerSpec = reserve(centerLevel, trait.reserveBias());
        RoadNetwork.Spec leftSpec = reserve(sideLevel, trait.reserveBias());
        RoadNetwork.Spec rightSpec = reserve(rightLevel, trait.reserveBias());
        RoadNetwork.Spec rowSpec = reserve(rowLevel, trait.reserveBias());

        int stem = Math.max(ACCESS_STEM, rowSpec.reserveWidth() / 2 + 4);
        int top = stem + spacing;
        RoadNetwork.Point bl = local(anchor, direction, stem, -spacing);
        RoadNetwork.Point bm = local(anchor, direction, stem, 0);
        RoadNetwork.Point br = local(anchor, direction, stem, spacing);
        RoadNetwork.Point tl = local(anchor, direction, top, -spacing);
        RoadNetwork.Point tm = local(anchor, direction, top, 0);
        RoadNetwork.Point tr = local(anchor, direction, top, spacing);
        RoadNetwork.Point outlet = local(anchor, direction, top + OUTLET_STEM, 0);

        var edges = new ArrayList<Edge>(9);
        // Seven core segments: two split row segments on each row, two sides,
        // and the central divider. No non-existent shortcut is added.
        edges.add(new Edge(bl, bm, rowSpec));
        edges.add(new Edge(bm, br, rowSpec));
        edges.add(new Edge(tl, tm, rowSpec));
        edges.add(new Edge(tm, tr, rowSpec));
        edges.add(new Edge(bl, tl, leftSpec));
        edges.add(new Edge(br, tr, rightSpec));
        edges.add(new Edge(bm, tm, centerSpec));
        // One entrance stub at the anchor and one exit stub at the far midpoint.
        edges.add(new Edge(anchor, bm, entrySpec));
        edges.add(new Edge(tm, outlet, exitSpec));

        SpatialIndex.Rect west = lot(edges, anchor, direction, -spacing, 0, stem, top);
        SpatialIndex.Rect east = lot(edges, anchor, direction, 0, spacing, stem, top);
        if (west == null || east == null) return null;
        if (west.width() < MIN_LOT_SIDE || west.depth() < MIN_LOT_SIDE
                || east.width() < MIN_LOT_SIDE || east.depth() < MIN_LOT_SIDE) {
            return null;
        }
        for (SpatialIndex.Rect lot : List.of(west, east)) {
            for (Edge edge : edges) {
                if (lot.intersects(edge.footprint())) return null;
            }
        }
        if (!withinSpan(anchor, outlet, edges, List.of(west, east))) return null;

        return new Draft(edges, List.of(west, east), outlet);
    }

    private static int mainGroups(int mainRatio) {
        if (mainRatio <= 0) return 0;
        if (mainRatio < 50) return 1;
        if (mainRatio < 85) return 2;
        return 3;
    }

    private static Level advance(Level level, int steps) {
        int index = Math.min(Level.values().length - 1, level.ordinal() + steps);
        return Level.values()[index];
    }

    private static RoadNetwork.Spec reserve(Level level, int bias) {
        var road = spec(level);
        return new RoadNetwork.Spec(road.id(), road.level(), road.paveWidth(), advance(level, bias).redlineWidth(),
                road.maxGrade(), road.minRadius(), road.capacity(), road.frontage(), road.buildCost(), road.maintenanceCost(), road.era());
    }

    private static boolean coordinatesSafe(RoadNetwork.Point anchor) {
        long x = anchor.x();
        long z = anchor.z();
        return x - MAX_SPAN >= Integer.MIN_VALUE && x + MAX_SPAN <= Integer.MAX_VALUE
                && z - MAX_SPAN >= Integer.MIN_VALUE && z + MAX_SPAN <= Integer.MAX_VALUE;
    }

    private static RoadNetwork.Point local(RoadNetwork.Point anchor, RoadNetwork.Direction direction, int u, int v) {
        int perpX = -direction.dz;
        int perpZ = direction.dx;
        long x = (long) anchor.x() + (long) direction.dx * u + (long) perpX * v;
        long z = (long) anchor.z() + (long) direction.dz * u + (long) perpZ * v;
        if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Local grid coordinate overflow");
        }
        return new RoadNetwork.Point((int) x, anchor.y(), (int) z);
    }

    /**
     * Computes one developable rectangle from the redlines that actually bound
     * it. The calculation is done in local (u,v) coordinates so that mirroring
     * and the world-axis asymmetry of {@link #redline} are handled consistently.
     */
    private static SpatialIndex.Rect lot(List<Edge> edges, RoadNetwork.Point anchor,
                                         RoadNetwork.Direction direction,
                                         int v0, int v1, int u0, int u1) {
        int uSign = direction.dx != 0 ? direction.dx : direction.dz;
        int perpX = -direction.dz;
        int perpZ = direction.dx;
        int vSign = perpX != 0 ? perpX : perpZ;

        int uLow = u0;
        int uHigh = u1;
        int vLow = v0;
        int vHigh = v1;
        for (Edge edge : edges) {
            int au = localU(edge.a(), anchor, direction);
            int bu = localU(edge.b(), anchor, direction);
            int av = localV(edge.a(), anchor, direction);
            int bv = localV(edge.b(), anchor, direction);
            int width = edge.spec().reserveWidth();
            if (au == bu) {
                // A row road. It constrains the u axis if its v span can reach
                // this block; the grid only ever produces full-width rows.
                if (Math.max(av, bv) < v0 || Math.min(av, bv) > v1) continue;
                int low = au - lowerExtent(width, uSign);
                int high = au + upperExtent(width, uSign);
                if (au <= u0) {
                    uLow = Math.max(uLow, high + 1);
                } else if (au >= u1) {
                    uHigh = Math.min(uHigh, low - 1);
                } else {
                    return null; // A road through the middle cannot leave one rectangle.
                }
            } else if (av == bv) {
                // A longitudinal road. It constrains the v axis when its u span
                // reaches this block.
                if (Math.max(au, bu) < u0 || Math.min(au, bu) > u1) continue;
                int low = av - lowerExtent(width, vSign);
                int high = av + upperExtent(width, vSign);
                if (av <= v0) {
                    vLow = Math.max(vLow, high + 1);
                } else if (av >= v1) {
                    vHigh = Math.min(vHigh, low - 1);
                } else {
                    return null;
                }
            } else {
                return null; // The orthogonal template never produces diagonals.
            }
        }
        if (uLow > uHigh || vLow > vHigh) return null;

        RoadNetwork.Point first = local(anchor, direction, uLow, vLow);
        RoadNetwork.Point second = local(anchor, direction, uHigh, vHigh);
        int minX = Math.min(first.x(), second.x());
        int maxX = Math.max(first.x(), second.x());
        int minZ = Math.min(first.z(), second.z());
        int maxZ = Math.max(first.z(), second.z());
        return new SpatialIndex.Rect(minX, minZ, maxX - minX + 1, maxZ - minZ + 1);
    }

    private static int lowerExtent(int width, int sign) {
        return sign > 0 ? (width - 1) / 2 : width / 2;
    }

    private static int upperExtent(int width, int sign) {
        return sign > 0 ? width / 2 : (width - 1) / 2;
    }

    private static int localU(RoadNetwork.Point point, RoadNetwork.Point anchor,
                              RoadNetwork.Direction direction) {
        int dx = point.x() - anchor.x();
        int dz = point.z() - anchor.z();
        return dx * direction.dx + dz * direction.dz;
    }

    private static int localV(RoadNetwork.Point point, RoadNetwork.Point anchor,
                              RoadNetwork.Direction direction) {
        int perpX = -direction.dz;
        int perpZ = direction.dx;
        int dx = point.x() - anchor.x();
        int dz = point.z() - anchor.z();
        return dx * perpX + dz * perpZ;
    }

    private static boolean withinSpan(RoadNetwork.Point anchor, RoadNetwork.Point outlet,
                                      List<Edge> edges, List<SpatialIndex.Rect> lots) {
        long minX = Math.min(anchor.x(), outlet.x());
        long maxX = Math.max(anchor.x(), outlet.x());
        long minZ = Math.min(anchor.z(), outlet.z());
        long maxZ = Math.max(anchor.z(), outlet.z());
        for (Edge edge : edges) {
            for (RoadNetwork.Point point : List.of(edge.a(), edge.b())) {
                minX = Math.min(minX, point.x());
                maxX = Math.max(maxX, point.x());
                minZ = Math.min(minZ, point.z());
                maxZ = Math.max(maxZ, point.z());
            }
        }
        for (SpatialIndex.Rect lot : lots) {
            minX = Math.min(minX, lot.x());
            maxX = Math.max(maxX, lot.maxX());
            minZ = Math.min(minZ, lot.z());
            maxZ = Math.max(maxZ, lot.maxZ());
        }
        return maxX - minX <= MAX_SPAN && maxZ - minZ <= MAX_SPAN;
    }
}
