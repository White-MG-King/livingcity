package citysim;

import citysim.LandSuitability.Classification;
import citysim.LandSuitability.Evaluation;
import citysim.TerrainProfile.Direction;
import citysim.TerrainProfile.Edge;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Four-neighbour development regions within one bounded, chunk-aligned terrain snapshot. */
public final class DevelopmentRegion {
    public static final int MAX_SIDE = 33;

    public record Cell(int x, int z) {}

    public record Region(Set<Cell> cells, Set<Cell> boundary) {
        public Region {
            cells = Set.copyOf(cells);
            boundary = Set.copyOf(boundary);
        }

        public int area() {
            return cells.size();
        }

        public boolean fits(int width, int depth) {
            if (width < 1 || depth < 1 || width > MAX_SIDE || depth > MAX_SIDE || width * depth > area()) return false;
            for (Cell origin : cells) {
                if (containsRectangle(origin, width, depth)) return true;
            }
            return false;
        }

        private boolean containsRectangle(Cell origin, int width, int depth) {
            if ((long) origin.x + width - 1 > Integer.MAX_VALUE || (long) origin.z + depth - 1 > Integer.MAX_VALUE) {
                return false;
            }
            for (int dz = 0; dz < depth; dz++) {
                for (int dx = 0; dx < width; dx++) {
                    if (!cells.contains(new Cell(origin.x + dx, origin.z + dz))) return false;
                }
            }
            return true;
        }
    }

    private final List<Region> regions;
    private final Set<Cell> obstacles;
    private final Set<Cell> unknown;
    private final Map<Cell, Region> byCell;

    private DevelopmentRegion(List<Region> regions, Set<Cell> obstacles, Set<Cell> unknown, Map<Cell, Region> byCell) {
        this.regions = List.copyOf(regions);
        this.obstacles = Set.copyOf(obstacles);
        this.unknown = Set.copyOf(unknown);
        this.byCell = Map.copyOf(byCell);
    }

    public List<Region> regions() { return regions; }
    public Set<Cell> obstacles() { return obstacles; }
    public Set<Cell> unknown() { return unknown; }
    public Region regionAt(Cell cell) { return byCell.get(cell); }

    public boolean fits(int width, int depth) {
        return regions.stream().anyMatch(region -> region.fits(width, depth));
    }

    /** Finds regions containing at least one supplied city or road cell. */
    public Set<Region> connectedRegions(Set<Cell> anchors) {
        Set<Region> result = new LinkedHashSet<>();
        for (Cell anchor : anchors) {
            Region region = regionAt(anchor);
            if (region != null) result.add(region);
        }
        return Set.copyOf(result);
    }

    public static DevelopmentRegion analyze(int minX, int minZ, int width, int depth,
                                            Map<Cell, Evaluation> snapshot, int maxEdgeDifference) {
        if (width < 1 || depth < 1 || width > MAX_SIDE || depth > MAX_SIDE || maxEdgeDifference < 0
                || (long) minX + width - 1 > Integer.MAX_VALUE || (long) minZ + depth - 1 > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Development bounds must fit a positive 33 by 33 grid");
        }

        Map<Cell, TerrainProfile> developable = new HashMap<>();
        Set<Cell> unknown = new LinkedHashSet<>(), obstacles = new LinkedHashSet<>();
        Set<Cell> remaining = new LinkedHashSet<>();
        for (int z = 0; z < depth; z++) {
            for (int x = 0; x < width; x++) {
                Cell cell = new Cell(minX + x, minZ + z);
                Evaluation evaluation = snapshot.get(cell);
                if (evaluation == null || evaluation.classification() == Classification.UNKNOWN) {
                    unknown.add(cell);
                } else if (evaluation.ordinary()) {
                    developable.put(cell, evaluation.profile());
                    remaining.add(cell);
                } else {
                    obstacles.add(cell);
                }
            }
        }

        List<Region> regions = new ArrayList<>();
        Map<Cell, Region> byCell = new HashMap<>();
        while (!remaining.isEmpty()) {
            Cell first = remaining.iterator().next();
            remaining.remove(first);
            ArrayDeque<Cell> queue = new ArrayDeque<>();
            Set<Cell> cells = new LinkedHashSet<>(), boundary = new LinkedHashSet<>();
            queue.add(first);
            while (!queue.isEmpty()) {
                Cell cell = queue.removeFirst();
                cells.add(cell);
                TerrainProfile profile = developable.get(cell);
                for (Direction direction : Direction.values()) {
                    Cell next = neighbour(cell, direction);
                    TerrainProfile peer = developable.get(next);
                    if (peer == null || !edgesConnect(profile.edge(direction), peer.edge(direction.opposite()), maxEdgeDifference)) {
                        boundary.add(cell);
                    } else if (remaining.remove(next)) {
                        queue.addLast(next);
                    }
                }
            }
            Region region = new Region(cells, boundary);
            regions.add(region);
            for (Cell cell : cells) byCell.put(cell, region);
        }
        return new DevelopmentRegion(regions, obstacles, unknown, byCell);
    }

    private static Cell neighbour(Cell cell, Direction direction) {
        return switch (direction) {
            case NORTH -> cell.z == Integer.MIN_VALUE ? null : new Cell(cell.x, cell.z - 1);
            case EAST -> cell.x == Integer.MAX_VALUE ? null : new Cell(cell.x + 1, cell.z);
            case SOUTH -> cell.z == Integer.MAX_VALUE ? null : new Cell(cell.x, cell.z + 1);
            case WEST -> cell.x == Integer.MIN_VALUE ? null : new Cell(cell.x - 1, cell.z);
        };
    }

    /** Compare facing bare-ground columns at matched offsets, never averaging away a cliff. */
    private static boolean edgesConnect(Edge first, Edge second, int maximumDifference) {
        if (first == null || second == null) return false;
        int left = 0, right = 0, matched = 0;
        while (left < first.samples() && right < second.samples()) {
            var a = first.columns().get(left);
            var b = second.columns().get(right);
            if (a.offset() <= b.offset()) left++;
            if (b.offset() <= a.offset()) right++;
            if (a.offset() != b.offset()) continue;
            if (Math.abs((long) a.height() - b.height()) > maximumDifference) return false;
            matched++;
        }
        return matched > 0;
    }
}
