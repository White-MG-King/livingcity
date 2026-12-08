package citysim;

import java.util.List;

/**
 * Checks the planning grid geometry: independent spacing per axis, shared boundaries between
 * adjacent blocks, on-demand cell derivation, and aggregated spans for larger footprints.
 */
public final class PlanningGridTest {
    private PlanningGridTest() {}

    public static void run() {
        independentSpacingAndAsymmetricRedline();
        adjacentSpansShareTheirBoundaryRoad();
        aggregationOmitsInteriorRoads();
        administrativeBlockCentresOnTheHall();
        fittingSpansPreferCompactBlocks();
        linesRejectOverflowingCoordinates();
        System.out.println("PLANNING GRID PASS: per-axis spacing, shared boundaries, on-demand cells, aggregation and administrative block");
    }

    /** Standard medieval spacing must reproduce the block the live planner already produces. */
    private static void independentSpacingAndAsymmetricRedline() {
        // spacing 32 with a redline of 4 leaves 28 clear blocks, matching the existing planner.
        var grid = new PlanningGrid(0, 0, 32, 32, 4, 4);
        var geometry = grid.geometry(new PlanningGrid.Span(0, 0, 1, 1), 64);
        check(geometry.interior().width() == 28 && geometry.interior().depth() == 28,
                "A 32 grid with redline 4 must leave 28x28, got " + geometry.interior());
        check(geometry.area() == 784, "Unexpected interior area " + geometry.area());
        // The centreline sits inside the redline, not at its edge.
        check(geometry.westLine() == 0 && geometry.eastLine() == 32, "Centrelines are not on grid lines");

        // Independent spacing makes a rectangular block a first-class result, not an exception.
        var wide = new PlanningGrid(0, 0, 48, 24, 4, 4);
        var rectangle = wide.geometry(new PlanningGrid.Span(0, 0, 1, 1), 64);
        check(rectangle.interior().width() == 44 && rectangle.interior().depth() == 20,
                "Per-axis spacing did not produce a rectangle: " + rectangle.interior());

        // An even redline insets the north/west walls by w/2 and the south/east walls by (w-1)/2,
        // matching RoadGrowth.rectangle, so the first clear column sits at west + w/2 + 1.
        check(new PlanningGrid(0, 0, 32, 32, 4, 4).geometry(new PlanningGrid.Span(0, 0, 1, 1), 0)
                        .interior().x() == 3,
                "The first clear column must follow the RoadGrowth inset rule");
    }

    /** Neighbouring blocks must share exactly one boundary road so the network stays coherent. */
    private static void adjacentSpansShareTheirBoundaryRoad() {
        var grid = new PlanningGrid(0, 0, 32, 32, 4, 4);
        var west = grid.geometry(new PlanningGrid.Span(0, 0, 1, 1), 64);
        var east = grid.geometry(new PlanningGrid.Span(1, 0, 1, 1), 64);
        check(west.eastLine() == east.westLine(),
                "Adjacent blocks do not share a boundary road: " + west.eastLine() + " vs " + east.westLine());
        // Both blocks deduct the shared road's redline, so the gap equals the reserved width and no
        // clear land is double-counted or lost between neighbours.
        check(east.interior().x() - west.interior().maxX() - 1 == grid.redlineX(),
                "Interiors must be separated by exactly the shared redline, got "
                        + (east.interior().x() - west.interior().maxX() - 1));
        var south = grid.geometry(new PlanningGrid.Span(0, 1, 1, 1), 64);
        check(west.southLine() == south.northLine(), "North-south neighbours do not share a road");
        // Every ring corner must be a grid node, so intersections are stable across the city.
        for (var point : west.ring()) {
            check((point.x() - grid.originX()) % grid.spacingX() == 0
                            && (point.z() - grid.originZ()) % grid.spacingZ() == 0,
                    "Ring corner is not on a grid node: " + point);
        }
    }

    /** A 2x2 span must enclose four cells without any interior road. */
    private static void aggregationOmitsInteriorRoads() {
        var grid = new PlanningGrid(0, 0, 32, 32, 4, 4);
        var single = grid.geometry(new PlanningGrid.Span(0, 0, 1, 1), 64);
        var doubled = grid.geometry(new PlanningGrid.Span(0, 0, 2, 2), 64);
        check(doubled.ring().size() == 4, "An aggregated span must still be a single rectangle");
        check(doubled.interior().width() == 60 && doubled.interior().depth() == 60,
                "A 2x2 span must leave 60x60 clear, got " + doubled.interior());
        check(doubled.area() > single.area() * 4, "Aggregation should gain more than the cell area");
        // The interior grid lines must not appear as ring corners.
        for (var point : doubled.ring()) {
            check(point.x() == 0 || point.x() == 64, "Interior grid line leaked into the ring: " + point);
        }
        check(new PlanningGrid.Span(0, 0, 2, 2).cells().size() == 4, "A 2x2 span must cover four base cells");
        check(new PlanningGrid.Span(1, 2, 3, 2).cells().size() == 6, "A 3x2 span must cover six base cells");
    }

    /** A newly founded city must get a block centred on its hall, with the hall inside the land. */
    private static void administrativeBlockCentresOnTheHall() {
        int hallX = 72, hallZ = 72;
        var grid = PlanningGrid.centeredOn(hallX, hallZ, 32, 32, 4, 4);
        var geometry = grid.geometry(grid.administrativeSpan(), 64);
        check(geometry.interior().contains(hallX, hallZ), "The hall must lie inside the administrative block");
        int marginWest = hallX - geometry.interior().x();
        int marginEast = geometry.interior().maxX() - hallX;
        check(Math.abs(marginWest - marginEast) <= 1,
                "The administrative block must be centred on the hall: " + marginWest + " vs " + marginEast);
        // The hall claim is 3x3, so it must not touch the redline on any side.
        check(geometry.interior().x() <= hallX - 1 && geometry.interior().maxX() >= hallX + 1
                        && geometry.interior().z() <= hallZ - 1 && geometry.interior().maxZ() >= hallZ + 1,
                "The hall footprint must fit inside the interior with road access on every side");
        // An offset origin keeps the hall inside a block rather than on a road line.
        var offset = new PlanningGrid(0, 0, 32, 32, 4, 4).geometry(new PlanningGrid.Span(0, 0, 1, 1), 64);
        check(!offset.interior().contains(0, 0), "A hall on a grid line would stand on the road");
    }

    /** Larger footprints must be offered only by spans that actually fit, smallest first. */
    private static void fittingSpansPreferCompactBlocks() {
        var grid = new PlanningGrid(0, 0, 32, 32, 4, 4);
        var anchor = new PlanningGrid.Cell(0, 0);
        // A 7x9 house fits a single cell.
        var house = grid.fittingSpans(anchor, 7, 9, 0);
        check(!house.isEmpty() && house.get(0).single(), "A 7x9 house must fit a single cell");
        // A 24x24 castle still fits 28 clear blocks, so the smallest offered span stays a single
        // cell. Aggregation is only offered when the footprint genuinely needs more land.
        var castle = grid.fittingSpans(anchor, 24, 24, 0);
        check(!castle.isEmpty() && castle.get(0).single(), "A 24x24 castle fits a 28-clear cell");
        // A footprint beyond one cell of clear land must be offered only as aggregated spans.
        var industrial = grid.fittingSpans(anchor, 40, 30, 0);
        check(!industrial.isEmpty() && industrial.stream().noneMatch(PlanningGrid.Span::single),
                "A 40x30 footprint must require aggregation");
        for (var span : industrial) {
            var interior = grid.geometry(span, 64).interior();
            check(interior.width() >= 40 && interior.depth() >= 30, "Offered span cannot hold the footprint: " + span);
        }
        // A footprint larger than any bounded aggregation must yield nothing rather than a bad fit.
        check(grid.fittingSpans(anchor, 200, 200, 0).isEmpty(), "An impossible footprint must offer no span");
        // Setbacks shrink the usable land and may force a larger span.
        check(grid.fittingSpans(anchor, 26, 26, 2).stream().allMatch(span -> !span.single()),
                "A setback of 2 must push a 26x26 footprint beyond a single cell");
    }

    /** Grid lines are derived on demand, so extreme indices must fail loudly, not overflow. */
    private static void linesRejectOverflowingCoordinates() {
        var grid = new PlanningGrid(0, 0, 32, 32, 4, 4);
        boolean rejected = false;
        try {
            grid.lineX(Integer.MAX_VALUE);
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        check(rejected, "An overflowing grid line must be rejected");
        check(grid.lineX(-1) == -32 && grid.lineZ(2) == 64, "Negative and positive indices must derive correctly");
        check(grid.nearestLineX(30) == 1 && grid.nearestLineX(10) == 0, "Nearest line resolution is wrong");
        check(grid.cellAt(5, 5).equals(new PlanningGrid.Cell(0, 0)), "Cell lookup before the first line is wrong");
        check(grid.cellAt(33, -1).equals(new PlanningGrid.Cell(1, -1)), "Cell lookup across a line is wrong");

        boolean badSpacing = false;
        try {
            new PlanningGrid(0, 0, 8, 32, 4, 4);
        } catch (IllegalArgumentException expected) {
            badSpacing = true;
        }
        check(badSpacing, "A spacing that leaves no usable block must be rejected");
    }

    private static void check(boolean condition, String error) {
        if (!condition) throw new AssertionError(error);
    }
}
