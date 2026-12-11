package citysim;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * City-local planning coordinates for orthogonal grid cities.
 *
 * <p>The base planning grid is an implicit mathematical coordinate system: grid lines are road
 * centrelines at {@code origin + k * spacing}, and a base cell is the rectangle between two
 * consecutive lines on each axis. Nothing is preallocated — cells and aggregated spans are derived
 * on demand from integer indices, so a city of any size costs the same to describe.
 *
 * <p>An urban block is a region enclosed by committed roads. A block may occupy one base cell or
 * several adjacent cells ({@link Span}); an aggregated span deliberately omits the interior grid
 * lines, so undeveloped land becomes a large block without building unnecessary internal roads.
 *
 * <p>Spacing is independent per axis, which makes rectangular blocks first-class rather than a
 * special case of square blocks. Alignment with Minecraft chunk boundaries is deliberately not
 * required.
 *
 * <p>This type is pure Java and holds no Minecraft types.
 */
public final class PlanningGrid {
    /** Smallest spacing that still leaves a usable block after the redline is deducted. */
    public static final int MIN_SPACING = 16;
    public static final int MAX_SPACING = 128;
    /** Largest aggregation per axis, bounding both search cost and block geometry. */
    public static final int MAX_SPAN_CELLS = 4;

    /**
     * An aggregated block expressed in base cells. {@code cellsX} and {@code cellsZ} are at least
     * one, so 1x1, 2x1, 1x2, 2x2, 3x2 and 3x3 are all the same shape of object.
     */
    public record Span(int i, int j, int cellsX, int cellsZ) {
        public Span {
            if (cellsX < 1 || cellsZ < 1 || cellsX > MAX_SPAN_CELLS || cellsZ > MAX_SPAN_CELLS) {
                throw new IllegalArgumentException("Invalid aggregated span");
            }
        }

        public boolean single() { return cellsX == 1 && cellsZ == 1; }

        /** Every base cell this span covers, in row-major order. */
        public List<Cell> cells() {
            var result = new ArrayList<Cell>(cellsX * cellsZ);
            for (int dj = 0; dj < cellsZ; dj++) for (int di = 0; di < cellsX; di++) result.add(new Cell(i + di, j + dj));
            return List.copyOf(result);
        }
    }

    /** One base planning cell. */
    public record Cell(int i, int j) {}

    /**
     * Geometry of a span in world block coordinates.
     *
     * @param ring       the four road centreline corners, clockwise from the north-west
     * @param interior   usable land after every enclosing redline is deducted
     * @param centreX    centreline X of the west and east walls
     * @param centreZ    centreline Z of the north and south walls
     */
    public record Geometry(List<RoadNetwork.Point> ring, SpatialIndex.Rect interior,
                           int westLine, int eastLine, int northLine, int southLine) {
        public Geometry {
            ring = List.copyOf(ring);
            Objects.requireNonNull(interior);
        }

        public int area() { return interior.width() * interior.depth(); }
    }

    private final int originX;
    private final int originZ;
    private final int spacingX;
    private final int spacingZ;
    private final int redlineX;
    private final int redlineZ;

    /**
     * @param originX  world X of grid line 0
     * @param originZ  world Z of grid line 0
     * @param spacingX distance between consecutive north-south roads
     * @param spacingZ distance between consecutive east-west roads
     * @param redlineX reserved corridor width of north-south roads
     * @param redlineZ reserved corridor width of east-west roads
     */
    public PlanningGrid(int originX, int originZ, int spacingX, int spacingZ, int redlineX, int redlineZ) {
        this.originX = originX;
        this.originZ = originZ;
        this.spacingX = requireSpacing(spacingX, redlineX);
        this.spacingZ = requireSpacing(spacingZ, redlineZ);
        this.redlineX = requireRedline(redlineX);
        this.redlineZ = requireRedline(redlineZ);
    }

    private static int requireSpacing(int spacing, int redline) {
        if (spacing < MIN_SPACING || spacing > MAX_SPACING) {
            throw new IllegalArgumentException("Grid spacing out of range: " + spacing);
        }
        if (spacing - redline < 8) {
            throw new IllegalArgumentException("Grid spacing leaves no usable block: " + spacing);
        }
        return spacing;
    }

    private static int requireRedline(int redline) {
        if (redline < 1 || redline > 64) throw new IllegalArgumentException("Invalid redline width");
        return redline;
    }

    /**
     * Creates a rectangular grid whose proportions and orientation are derived from a city seed.
     *
     * <p>The aspect ratio is drawn from a configurable list, so different cities show visibly
     * different rectangular proportions instead of sharing a square default. The long axis
     * orientation is drawn from the same seed. Only the resulting X/Z spacing is persisted, which
     * keeps the layout stable for the whole life of the city.
     *
     * <p>The geometric mean of the two sides stays at the requested spacing, so a district keeps
     * the intended block size while gaining a rectangular proportion. Both sides stay inside the
     * road geometry limits, so a seeded grid can always be committed as an ordinary block.
     *
     * @param aspectRatios candidate long/short ratios, each strictly above one
     */
    public static PlanningGrid seeded(int x, int z, int spacing, int redline, double[] aspectRatios, long seed) {
        if (aspectRatios == null || aspectRatios.length == 0) {
            throw new IllegalArgumentException("Missing grid aspect ratios");
        }
        var random = new java.util.SplittableRandom(seed);
        double ratio = aspectRatios[Math.floorMod(random.nextInt(), aspectRatios.length)];
        if (!Double.isFinite(ratio) || ratio <= 1) throw new IllegalArgumentException("Expected a rectangular grid");
        int minSide = Math.max(RoadGrowth.MIN_SIDE, redline + 10);
        if (minSide > RoadGrowth.MAX_SIDE - 4) throw new IllegalArgumentException("Redline too wide for street blocks");
        int shortSide = clamp((int) Math.round(spacing / Math.sqrt(ratio)), minSide, RoadGrowth.MAX_SIDE - 4);
        int longSide = clamp((int) Math.round(shortSide * ratio), shortSide + 2, RoadGrowth.MAX_SIDE);
        boolean longX = random.nextBoolean();
        return centeredOn(x, z, longX ? longSide : shortSide, longX ? shortSide : longSide, redline, redline);
    }

    private static int clamp(int value, int low, int high) {
        return Math.max(low, Math.min(high, value));
    }

    /** The Chebyshev distance from the administrative cell. */
    public static int layer(Cell cell) { return Math.max(Math.abs(cell.i()), Math.abs(cell.j())); }

    /** The four side-adjacent cells of a base cell, in a stable order. */
    public static List<Cell> neighbors(Cell cell) {
        return List.of(new Cell(cell.i() - 1, cell.j()), new Cell(cell.i() + 1, cell.j()),
                new Cell(cell.i(), cell.j() - 1), new Cell(cell.i(), cell.j() + 1));
    }

    public int originX() { return originX; }
    public int originZ() { return originZ; }
    public int spacingX() { return spacingX; }
    public int spacingZ() { return spacingZ; }
    public int redlineX() { return redlineX; }
    public int redlineZ() { return redlineZ; }

    /** World X of the north-south road centreline with the given index. */
    public int lineX(int index) {
        long value = (long) originX + (long) index * spacingX;
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Grid line outside world coordinates");
        }
        return (int) value;
    }

    /** World Z of the east-west road centreline with the given index. */
    public int lineZ(int index) {
        long value = (long) originZ + (long) index * spacingZ;
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Grid line outside world coordinates");
        }
        return (int) value;
    }

    /** Index of the grid line nearest to a world X, used to place an existing anchor on the grid. */
    public int nearestLineX(int x) { return (int) Math.round((x - (double) originX) / spacingX); }

    /** Index of the grid line nearest to a world Z. */
    public int nearestLineZ(int z) { return (int) Math.round((z - (double) originZ) / spacingZ); }

    /** The base cell containing a world position, or the nearest cell when it sits on a line. */
    public Cell cellAt(int x, int z) {
        return new Cell(Math.floorDiv(x - originX, spacingX), Math.floorDiv(z - originZ, spacingZ));
    }

    /**
     * Geometry of an aggregated span at the given design elevation.
     *
     * <p>Walls are placed on grid lines, so adjacent blocks share their boundary road exactly and
     * every intersection lands on a grid node. The interior deducts each enclosing redline using
     * the same inset rule as {@link RoadGrowth#rectangle}: the north and west walls inset by half
     * the reserve width, the south and east walls by one less than half.
     */
    public Geometry geometry(Span span, int y) {
        int west = lineX(span.i());
        int east = lineX(span.i() + span.cellsX());
        int north = lineZ(span.j());
        int south = lineZ(span.j() + span.cellsZ());
        int insetLowX = redlineX / 2;
        int insetHighX = (redlineX - 1) / 2;
        int insetLowZ = redlineZ / 2;
        int insetHighZ = (redlineZ - 1) / 2;
        int x = west + insetLowX + 1;
        int z = north + insetLowZ + 1;
        int width = east - insetHighX - x;
        int depth = south - insetHighZ - z;
        var interior = new SpatialIndex.Rect(x, z, width, depth);
        var ring = List.of(
                new RoadNetwork.Point(west, y, north),
                new RoadNetwork.Point(east, y, north),
                new RoadNetwork.Point(east, y, south),
                new RoadNetwork.Point(west, y, south));
        return new Geometry(ring, interior, west, east, north, south);
    }

    /**
     * Spans of every supported aggregation shape whose footprint still fits the requested building.
     * Returned smallest-first so a caller prefers the most compact block that works.
     *
     * <p>No exhaustive city-wide search is performed: only shapes around the given cell are derived.
     */
    public List<Span> fittingSpans(Cell anchor, int footprintX, int footprintZ, int setback) {
        var result = new ArrayList<Span>();
        for (int cellsX = 1; cellsX <= MAX_SPAN_CELLS; cellsX++) {
            for (int cellsZ = 1; cellsZ <= MAX_SPAN_CELLS; cellsZ++) {
                // A span of n cells offers (n * spacing - redline) of clear land on that axis.
                int clearX = cellsX * spacingX - redlineX - 2 * setback;
                int clearZ = cellsZ * spacingZ - redlineZ - 2 * setback;
                if (clearX < footprintX || clearZ < footprintZ) continue;
                result.add(new Span(anchor.i(), anchor.j(), cellsX, cellsZ));
            }
        }
        result.sort(java.util.Comparator.comparingInt((Span s) -> s.cellsX() * s.cellsZ())
                .thenComparingInt(Span::cellsX));
        return List.copyOf(result);
    }

    /**
     * The administrative block for a city founded at the given hall position.
     *
     * <p>The hall is the initial planning anchor, so the origin is shifted by half a cell and the
     * block centred on the hall. A centred block keeps the hall inside the usable interior with
     * road access on all four sides, instead of leaving it outside the first block.
     */
    public static PlanningGrid centeredOn(int hallX, int hallZ, int spacingX, int spacingZ,
                                          int redlineX, int redlineZ) {
        return new PlanningGrid(hallX - spacingX / 2, hallZ - spacingZ / 2, spacingX, spacingZ, redlineX, redlineZ);
    }

    /** The span of the initial administrative block, centred on the hall. */
    public Span administrativeSpan() { return new Span(0, 0, 1, 1); }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof PlanningGrid grid)) return false;
        return originX == grid.originX && originZ == grid.originZ && spacingX == grid.spacingX
                && spacingZ == grid.spacingZ && redlineX == grid.redlineX && redlineZ == grid.redlineZ;
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hash(originX, originZ, spacingX, spacingZ, redlineX, redlineZ);
    }

    @Override
    public String toString() {
        return "PlanningGrid[origin=" + originX + "," + originZ + " spacing=" + spacingX + "x" + spacingZ
                + " redline=" + redlineX + "x" + redlineZ + "]";
    }
}
