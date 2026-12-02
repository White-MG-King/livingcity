package com.livingcity.data;

import citysim.SpatialIndex;
import java.util.ArrayList;
import java.util.List;

/** Immutable, bounded projections of existing spatial facts; never samples or loads terrain. */
public final class CityMapDebug {
    private static final int LIMIT = 2048;
    private CityMapDebug() {}

    public record Space(String id, int city, String role, int x, int z, int width, int depth,
                        int minY, int maxY, long reservation, long expiresAt) {}
    public record Spaces(List<Space> items, boolean truncated) {}

    public static Spaces spaces(CityRegistry registry, int x, int z, int width, int depth) {
        var bounds = new SpatialIndex.Rect(Math.multiplyExact(x, 16), Math.multiplyExact(z, 16),
                Math.multiplyExact(width, 16), Math.multiplyExact(depth, 16));
        var hits = registry.spaces().index().query(bounds);
        var result = new ArrayList<Space>(Math.min(LIMIT, hits.size()));
        for (var hit : hits) {
            if (result.size() == LIMIT) break;
            var claim = hit.claim();
            var box = bounds(claim.shape());
            var key = claim.key();
            result.add(new Space(key.city() + ":" + key.ref() + ":" + key.purpose(), key.city(), claim.role().name(),
                    box.x(), box.z(), box.width(), box.depth(), claim.height().minY(), claim.height().maxY(),
                    hit.reservationId(), hit.expiresAt()));
        }
        return new Spaces(List.copyOf(result), hits.size() > LIMIT);
    }

    private static SpatialIndex.Rect bounds(SpatialIndex.Shape shape) {
        if (shape instanceof SpatialIndex.Rect rect) return rect;
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        if (shape instanceof SpatialIndex.Corridor corridor) {
            for (var point : corridor.points()) {
                minX = Math.min(minX, point.x() - corridor.halfWidth());
                minZ = Math.min(minZ, point.z() - corridor.halfWidth());
                maxX = Math.max(maxX, point.x() + corridor.halfWidth());
                maxZ = Math.max(maxZ, point.z() + corridor.halfWidth());
            }
        } else if (shape instanceof SpatialIndex.Columns columns) {
            for (var cell : columns.cells()) {
                minX = Math.min(minX, cell.x()); minZ = Math.min(minZ, cell.z());
                maxX = Math.max(maxX, cell.x()); maxZ = Math.max(maxZ, cell.z());
            }
        }
        return new SpatialIndex.Rect(minX, minZ, maxX - minX + 1, maxZ - minZ + 1);
    }
}
