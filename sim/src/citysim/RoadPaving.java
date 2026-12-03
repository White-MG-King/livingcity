package citysim;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Pure paving geometry for one-level orthogonal roads and simple junctions. */
public final class RoadPaving {
    /** One absolute paving column and the role from {@link RoadCrossSection}. */
    public record Column(int x, int z, int offset, RoadCrossSection.Role role) {}
    /** One absolute horizontal cell. */
    public record Cell(int x, int z) {}

    private RoadPaving() {}

    public static int length(RoadNetwork.Point a, RoadNetwork.Point b) {
        Objects.requireNonNull(a, "a");
        Objects.requireNonNull(b, "b");
        return Math.abs(a.x() - b.x()) + Math.abs(a.z() - b.z());
    }

    /**
     * Every paved column of a straight orthogonal road, including both endpoint
     * rows. Callers remove junction rectangles before writing to avoid duplicate
     * work at shared nodes.
     */
    public static List<RoadPaving.Column> straight(RoadNetwork.Point a, RoadNetwork.Point b, RoadNetwork.Spec spec) {
        Objects.requireNonNull(a, "a");
        Objects.requireNonNull(b, "b");
        Objects.requireNonNull(spec, "spec");
        if (a.y() != b.y() || (a.x() == b.x()) == (a.z() == b.z())) {
            throw new IllegalArgumentException("Straight paving expects one level orthogonal endpoints");
        }
        int length = length(a, b);
        if (length < 1) throw new IllegalArgumentException("Road length must be positive");
        int dx = Integer.signum(b.x() - a.x()), dz = Integer.signum(b.z() - a.z());
        var section = RoadCrossSection.of(spec);
        var result = new ArrayList<RoadPaving.Column>(length * section.size() + section.size());
        for (int step = 0; step <= length; step++) {
            int x = a.x() + dx * step, z = a.z() + dz * step;
            for (var column : section) {
                result.add(new RoadPaving.Column(x + (dx == 0 ? column.offset() : 0),
                        z + (dz == 0 ? column.offset() : 0), column.offset(), column.role()));
            }
        }
        return List.copyOf(result);
    }

    /** Inclusive square covering every approach of a junction. */
    public static SpatialIndex.Rect junction(RoadNetwork.Point centre, int pavedWidth) {
        Objects.requireNonNull(centre, "centre");
        if (pavedWidth < 1) throw new IllegalArgumentException("Junction width must be positive");
        return RoadGrid.redline(centre, centre, pavedWidth);
    }

    /** Paved square. Roles are lanes so the junction reads as continuous pavement. */
    public static List<RoadPaving.Column> junctionColumns(RoadNetwork.Point centre, int pavedWidth) {
        SpatialIndex.Rect rect = junction(centre, pavedWidth);
        var result = new ArrayList<RoadPaving.Column>(rect.width() * rect.depth());
        for (int z = rect.z(); z <= rect.maxZ(); z++) {
            for (int x = rect.x(); x <= rect.maxX(); x++) {
                result.add(new RoadPaving.Column(x, z, 0, RoadCrossSection.Role.LANE));
            }
        }
        return List.copyOf(result);
    }

    /** Removes columns that another node-level work item owns. */
    public static List<RoadPaving.Column> exclude(List<RoadPaving.Column> columns, List<SpatialIndex.Rect> rectangles) {
        if (rectangles.isEmpty()) return List.copyOf(columns);
        var result = new ArrayList<RoadPaving.Column>(columns.size());
        for (var column : columns) {
            boolean owned = false;
            for (var rect : rectangles) {
                if (rect.contains(column.x(), column.z())) { owned = true; break; }
            }
            if (!owned) result.add(column);
        }
        return List.copyOf(result);
    }

    /** Inclusive one-wide orthogonal connector; used between a lot entrance and the paved strip. */
    public static List<RoadPaving.Cell> line(int fromX, int fromZ, int toX, int toZ) {
        if (fromX != toX && fromZ != toZ) throw new IllegalArgumentException("Connector must be axis aligned");
        var result = new ArrayList<RoadPaving.Cell>();
        int dx = Integer.signum(toX - fromX), dz = Integer.signum(toZ - fromZ);
        int length = Math.abs(toX - fromX) + Math.abs(toZ - fromZ);
        for (int step = 0; step <= length; step++) result.add(new Cell(fromX + dx * step, fromZ + dz * step));
        return List.copyOf(result);
    }
}
