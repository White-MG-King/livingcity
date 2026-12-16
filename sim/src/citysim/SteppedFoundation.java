package citysim;

import java.util.ArrayList;
import java.util.List;

/**
 * Foundation generator for ordinary agricultural-era buildings (Stage A prototype).
 *
 * <p>Design: a rectangular stepped foundation, widest at the top, narrowing toward the bottom
 * like a truncated rectangular pyramid. The building's own footprint has a single platform
 * elevation; below it each successive ring is one block lower and one block wider on every side,
 * and a ring is only generated as far as the existing ground has not already reached it. The
 * generator never flattens the entire block, only the building footprint.
 *
 * <p>Every emitted operation lies inside {@code envelope}. If a configured limit is exceeded, or
 * a required observation is missing, planning stops and returns a refusal so the caller rejects
 * or defers the parcel instead of trying again.
 */
public final class SteppedFoundation {
    /** Configurable limits; heights and depths are in blocks. */
    public record Limits(int maxHeight, int maxDepth, int maxHorizontalExtension, int maxLocalSlope) {
        public Limits {
            if (maxHeight < 0 || maxDepth < 0 || maxHorizontalExtension < 0 || maxLocalSlope < 1)
                throw new IllegalArgumentException("invalid foundation limits");
        }
    }

    /** A cut (remove ground blocks) or fill (add support blocks) at one column. */
    public record Operation(int x, int z, int y, Kind kind) {
        public enum Kind { CUT, FILL }
    }

    public record Result(boolean accepted, String reason, List<Operation> operations, int height, int depth) {
        public Result { operations = List.copyOf(operations); }
        public boolean empty() { return operations.isEmpty(); }
    }

    @FunctionalInterface
    public interface Ground {
        /** Observed soil at a world column, or null when missing. */
        TerrainSample at(int x, int z);
    }

    private SteppedFoundation() {}

    /**
     * Plans a foundation for a building.
     *
     * @param footprint the building's own rectangle (top platform)
     * @param envelope  the permitted construction envelope; may equal the parcel minus road reserve
     * @param targetY   platform elevation, chosen from road access and local terrain by the caller
     */
    public static Result plan(SpatialIndex.Rect footprint, SpatialIndex.Rect envelope, int targetY,
                              Ground ground, Limits limits) {
        if (!contains(envelope, footprint)) return refuse("建筑足迹超出许可范围");
        var operations = new ArrayList<Operation>();
        int height = 0, depth = 0;

        // 1. Platform: every column of the footprint is taken to targetY.
        for (int z = footprint.z(); z <= footprint.maxZ(); z++) for (int x = footprint.x(); x <= footprint.maxX(); x++) {
            TerrainSample s = ground.at(x, z);
            if (s == null || !s.known()) return refuse("等待缺失的地形观测");
            if (s.surface() != TerrainSample.Surface.DRY) return refuse("地面不可建造（" + s.surface() + "）");
            int dy = targetY - s.y();
            if (dy > 0) {
                height = Math.max(height, dy);
                if (height > limits.maxHeight()) return refuse("基础填高超出上限");
                for (int y = s.y() + 1; y <= targetY; y++) operations.add(new Operation(x, z, y, Operation.Kind.FILL));
            } else if (dy < 0) {
                depth = Math.max(depth, -dy);
                if (depth > limits.maxDepth()) return refuse("开挖深度超出上限");
                for (int y = targetY + 1; y <= s.y(); y++) operations.add(new Operation(x, z, y, Operation.Kind.CUT));
            }
        }

        // 2. Steps below the platform: ring k (k = 1..) is the footprint widened by k blocks, its
        //    top one block below the ring above: like a truncated pyramid the base extends outward
        //    AND downward. A ring is needed where the existing ground has not yet reached its
        //    underside; existing support stops the ring from growing further on that side.
        for (int k = 1; k <= limits.maxHorizontalExtension(); k++) {
            var ring = expand(footprint, k);
            if (!contains(envelope, ring)) break;
            int underside = targetY - k;
            boolean anything = false;
            var outer = expand(footprint, k - 1);
            for (int z = ring.z(); z <= ring.maxZ(); z++) for (int x = ring.x(); x <= ring.maxX(); x++) {
                if (outer.contains(x, z)) continue; // inner columns already handled by the ring above
                TerrainSample s = ground.at(x, z);
                if (s == null || !s.known()) return refuse("等待缺失的地形观测");
                if (s.surface() != TerrainSample.Surface.DRY) return refuse("基础落入" + s.surface());
                if (s.y() >= underside) continue; // existing ground already reaches this step; no fill
                int fill = underside - s.y();
                height = Math.max(height, fill + k);
                if (fill + k > limits.maxHeight()) return refuse("基础填高超出上限");
                for (int y = s.y() + 1; y <= underside; y++) operations.add(new Operation(x, z, y, Operation.Kind.FILL));
                anything = true;
            }
            if (!anything) break;
        }

        if (depth > limits.maxLocalSlope() || height > limits.maxLocalSlope()) return refuse("局部坡度超出上限");
        return new Result(true, "基础可生成", operations, height, depth);
    }

    private static Result refuse(String reason) { return new Result(false, reason, List.of(), 0, 0); }

    private static SpatialIndex.Rect expand(SpatialIndex.Rect r, int by) {
        return new SpatialIndex.Rect(r.x() - by, r.z() - by, r.width() + 2 * by, r.depth() + 2 * by);
    }

    private static boolean contains(SpatialIndex.Rect outer, SpatialIndex.Rect inner) {
        return outer.x() <= inner.x() && outer.z() <= inner.z() && outer.maxX() >= inner.maxX() && outer.maxZ() >= inner.maxZ();
    }
}
