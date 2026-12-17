package citysim;

import java.util.ArrayList;
import java.util.List;

/**
 * Hierarchical orthogonal planning grid (v2 urban spatial model, Stage A prototype).
 *
 * <p>Levels L0..L4 are 20, 40, 80, 160 and 320 blocks. Each higher cell is exactly four cells of
 * the level below: a level-n cell (i, j) covers the area between lattice lines
 * {@code i << (n+1)} and {@code (i+1) << (n+1)} on each axis (a 10-block lattice: line k is at
 * {@code origin + k * 10}). Its four children at level n-1 split it evenly.
 *
 * <p>The road level carried by a lattice line is a pure function of its index: the number of
 * trailing zero bits plus one, capped at 5. So the low edge of an L0 cell (an even line) is at
 * least level 2 — a boundary road — while odd lines are level 1; lines divisible by 4 are level
 * 3, by 8 level 4, by 16 level 5. Both cells sharing a boundary see the same line index and
 * hence the same level by construction. Nothing is generated or reserved ahead of development.
 */
public final class HierarchicalGrid {
    public static final int BASE = 20;
    public static final int UNIT = 10;
    public static final int LEVEL_COUNT = 5;
    public static final int MAX_LEVEL = LEVEL_COUNT - 1;
    public static final int MAX_ROAD_LEVEL = 5;

    /** A level-n cell. Its edges lie on lattice lines i<<(n+1) .. (i+1)<<(n+1). */
    public record Cell(int level, int i, int j) {
        public Cell {
            if (level < 0 || level > MAX_LEVEL) throw new IllegalArgumentException("level out of range: " + level);
        }

        public int size() { return blockSize(level); }

        /** The four cells at the level below, in row-major order; empty at L0. */
        public List<Cell> children() {
            if (level == 0) return List.of();
            var out = new ArrayList<Cell>(4);
            for (int dj = 0; dj < 2; dj++) for (int di = 0; di < 2; di++) out.add(new Cell(level - 1, i * 2 + di, j * 2 + dj));
            return List.copyOf(out);
        }

        /** The containing cell one level above, or null at the top level. */
        public Cell parent() { return level == MAX_LEVEL ? null : new Cell(level + 1, Math.floorDiv(i, 2), Math.floorDiv(j, 2)); }

        /** The containing cell at the given (>= this) level. */
        public Cell upTo(int target) {
            if (target < level || target > MAX_LEVEL) throw new IllegalArgumentException("target level out of range: " + target);
            return target == level ? this : new Cell(target, Math.floorDiv(i, 1 << (target - level)), Math.floorDiv(j, 1 << (target - level)));
        }

        public int lowLineX() { return i << (level + 1); }
        public int lowLineZ() { return j << (level + 1); }
        public int highLineX() { return (i + 1) << (level + 1); }
        public int highLineZ() { return (j + 1) << (level + 1); }
    }

    public static int blockSize(int level) {
        if (level < 0 || level > MAX_LEVEL) throw new IllegalArgumentException("level out of range: " + level);
        return BASE << level;
    }

    /** Road level of a lattice line: trailing zeros of |line| + 1, capped at 5. */
    public static int roadLevel(long line) {
        int level = 1;
        long v = Math.abs(line);
        while (v > 0 && (v & 1L) == 0L && level < MAX_ROAD_LEVEL) { level++; v >>= 1; }
        return level;
    }

    public static List<Cell> neighbors(Cell c) {
        return List.of(new Cell(c.level(), c.i() - 1, c.j()), new Cell(c.level(), c.i() + 1, c.j()),
                new Cell(c.level(), c.i(), c.j() - 1), new Cell(c.level(), c.i(), c.j() + 1));
    }

    private final int originX;
    private final int originZ;

    public HierarchicalGrid(int originX, int originZ) { this.originX = originX; this.originZ = originZ; }

    public int originX() { return originX; }
    public int originZ() { return originZ; }

    public int lineX(long line) { return Math.toIntExact((long) originX + line * UNIT); }
    public int lineZ(long line) { return Math.toIntExact((long) originZ + line * UNIT); }

    public Cell at(int x, int z) { return new Cell(0, Math.floorDiv(x - originX, BASE), Math.floorDiv(z - originZ, BASE)); }

    public Cell around(int level, int x, int z) {
        int size = blockSize(level);
        return new Cell(level, Math.floorDiv(x - originX, size), Math.floorDiv(z - originZ, size));
    }

    public int west(Cell c) { return lineX(c.lowLineX()); }
    public int east(Cell c) { return lineX(c.highLineX()); }
    public int north(Cell c) { return lineZ(c.lowLineZ()); }
    public int south(Cell c) { return lineZ(c.highLineZ()); }

    @Override
    public boolean equals(Object other) { return other instanceof HierarchicalGrid g && g.originX == originX && g.originZ == originZ; }

    @Override
    public int hashCode() { return java.util.Objects.hash(originX, originZ); }

    /**
     * Road specification table of the v2 hierarchy: reserves 4/8/16/24/32, agricultural built
     * widths 1/3/5/7/9, industrial ranges 3..4, 6..8, 12..16, 20..24, 28..32; grade, capacity,
     * cost and era follow the matching existing RoadGrid level so economy rules stay in one place.
     */
    public static final class Specs {
        private static final int[] RESERVED = {0, 4, 8, 16, 24, 32};
        private static final int[] AGRI = {0, 1, 3, 5, 7, 9};
        private static final int[] IND_LOW = {0, 3, 6, 12, 20, 28};
        private static final int[] IND_HIGH = {0, 4, 8, 16, 24, 32};

        private Specs() {}

        public static int reservedWidth(int level) {
            if (level < 1 || level > MAX_ROAD_LEVEL) throw new IllegalArgumentException("road level out of range: " + level);
            return RESERVED[level];
        }

        public static int agriculturalWidth(int level) { reservedWidth(level); return AGRI[level]; }
        public static int industrialWidthLow(int level) { reservedWidth(level); return IND_LOW[level]; }
        public static int industrialWidthHigh(int level) { reservedWidth(level); return IND_HIGH[level]; }

        public static RoadNetwork.Spec spec(int level, boolean industrial, int builtWidth) {
            var base = switch (level) {
                case 1 -> RoadGrid.Level.ALLEY;
                case 2 -> RoadGrid.Level.LOCAL;
                case 3 -> RoadGrid.Level.COLLECTOR;
                case 4 -> RoadGrid.Level.ARTERIAL;
                case 5 -> RoadGrid.Level.STRATEGIC;
                default -> throw new IllegalArgumentException("road level out of range: " + level);
            };
            int reserve = RESERVED[level];
            int low = industrial ? IND_LOW[level] : AGRI[level];
            int high = industrial ? IND_HIGH[level] : AGRI[level];
            int built = builtWidth > 0 ? builtWidth : AGRI[level];
            if (built < low || built > high || built > reserve) throw new IllegalArgumentException("built width outside the level range");
            var template = RoadGrid.spec(base);
            return new RoadNetwork.Spec("L" + level, level, built, reserve, template.maxGrade(), template.minRadius(),
                    template.capacity(), template.frontage(), template.buildCost(), template.maintenanceCost(), template.era());
        }

        public static RoadNetwork.Spec spec(int level) { return spec(level, false, 0); }
    }

    public static int reservedWidth(int level) { return Specs.reservedWidth(level); }
    public static int builtWidth(int level) { return Specs.agriculturalWidth(level); }
    public static RoadNetwork.Spec spec(int level) { return Specs.spec(level); }

    public SpatialIndex.Rect verticalCorridor(long line, int fromZ, int toZ) {
        int width = reservedWidth(roadLevel(line));
        int before = (width - 1) / 2;
        return new SpatialIndex.Rect(lineX(line) - before, fromZ, width, toZ - fromZ);
    }

    /** Vertical corridor with a caller-supplied reserved width (e.g. a non-default RoadSpec). */
    public SpatialIndex.Rect verticalCorridor(long line, int fromZ, int toZ, int reservedWidth) {
        int before = (reservedWidth - 1) / 2;
        return new SpatialIndex.Rect(lineX(line) - before, fromZ, reservedWidth, toZ - fromZ);
    }

    public SpatialIndex.Rect horizontalCorridor(long line, int fromX, int toX) {
        int width = reservedWidth(roadLevel(line));
        int before = (width - 1) / 2;
        return new SpatialIndex.Rect(fromX, lineZ(line) - before, toX - fromX, width);
    }

    /** Horizontal corridor with a caller-supplied reserved width (e.g. a non-default RoadSpec). */
    public SpatialIndex.Rect horizontalCorridor(long line, int fromX, int toX, int reservedWidth) {
        int before = (reservedWidth - 1) / 2;
        return new SpatialIndex.Rect(fromX, lineZ(line) - before, toX - fromX, reservedWidth);
    }

    public List<Wall> walls(Cell c) {
        return List.of(
                new Wall(true, c.lowLineX(), roadLevel(c.lowLineX())),
                new Wall(true, c.highLineX(), roadLevel(c.highLineX())),
                new Wall(false, c.lowLineZ(), roadLevel(c.lowLineZ())),
                new Wall(false, c.highLineZ(), roadLevel(c.highLineZ())));
    }

    public record Wall(boolean vertical, long line, int level) {}

    public SpatialIndex.Rect wallCorridor(Cell c, boolean vertical, boolean low) {
        long line = vertical ? (low ? c.lowLineX() : c.highLineX()) : (low ? c.lowLineZ() : c.highLineZ());
        return vertical ? verticalCorridor(line, north(c), south(c)) : horizontalCorridor(line, west(c), east(c));
    }

    /** Clear buildable rectangle of a cell: strictly between the inner edges of its four corridors. */
    public SpatialIndex.Rect clearArea(Cell c) {
        var westC = wallCorridor(c, true, true);
        var eastC = wallCorridor(c, true, false);
        var northC = wallCorridor(c, false, true);
        var southC = wallCorridor(c, false, false);
        int x = westC.maxX() + 1, z = northC.maxZ() + 1;
        int w = eastC.x() - x, d = southC.z() - z;
        if (w < 1 || d < 1) return new SpatialIndex.Rect(x, z, 1, 1); // empty clear area: guarded by width/depth checks via empty()
        return new SpatialIndex.Rect(x, z, w, d);
    }

    /** True when the cell has any positive clear area at all. */
    public boolean hasClearArea(Cell c) {
        var westC = wallCorridor(c, true, true);
        var eastC = wallCorridor(c, true, false);
        return eastC.x() > westC.maxX() + 1 && wallCorridor(c, false, false).z() > wallCorridor(c, false, true).maxZ() + 1;
    }

    public record Demand(int width, int depth) {
        public Demand { if (width < 1 || depth < 1) throw new IllegalArgumentException("demand must be positive"); }
    }

    /** Smallest level at or above the anchor's own level whose clear area can hold the demand. */
    public List<Cell> fittingCells(Cell anchor, Demand demand) {
        var out = new ArrayList<Cell>();
        for (int level = anchor.level(); level <= MAX_LEVEL; level++) {
            Cell c = anchor.upTo(level);
            var area = clearArea(c);
            if (area.width() >= demand.width() && area.depth() >= demand.depth()) { out.add(c); break; }
        }
        return List.copyOf(out);
    }
}
