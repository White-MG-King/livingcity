package citysim;

import java.util.Objects;

/**
 * One road of the v2 spatial model: an axis-aligned segment on one lattice line, clipped to the
 * span that committed development actually needs.
 *
 * <p>{@code level} is a pure function of the lattice line index ({@link HierarchicalGrid#roadLevel});
 * {@code reservedWidth} is the full corridor of that level and {@code builtWidth} the way actually
 * laid inside it. Permanent buildings must stay outside the reserved corridor; the corridor's
 * unused part may later hold temporary uses or be widened to the industrial width.
 */
public record Street(long id, boolean vertical, long line, int level, int from, int to,
                     SpatialIndex.Rect corridor, SpatialIndex.Rect built, int reservedWidth, int builtWidth) {
    public Street {
        Objects.requireNonNull(corridor);
        Objects.requireNonNull(built);
        if (to <= from) throw new IllegalArgumentException("empty street");
    }

    public int length() { return to - from; }

    /** True when the rectangle does not intersect the reserved corridor at all. */
    public boolean clearOf(SpatialIndex.Rect rect) { return !corridor.intersects(rect); }
}
