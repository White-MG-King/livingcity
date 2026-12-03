package citysim;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Ordered paving roles across one road. Offsets are block offsets from the
 * logical centreline and use the same even-width convention as
 * {@link RoadGrid#redline}: the extra block of an even width is on the
 * positive world axis. Reserved redline space is not part of this list.
 */
public final class RoadCrossSection {
    public enum Role { LANE, SIDEWALK, GREEN, MEDIAN }

    public record Column(int offset, Role role) {
        public Column {
            Objects.requireNonNull(role, "role");
        }
    }

    private RoadCrossSection() {}

    /** Left-to-right roles for the specification's paved width. */
    public static List<Column> of(RoadNetwork.Spec spec) {
        Objects.requireNonNull(spec, "spec");
        RoadGrid.Section section = RoadGrid.section(spec);
        int width = section.pavedWidth();
        Role[] roles = new Role[width];
        int at = 0;
        at = fill(roles, at, section.greenery() / 2, Role.GREEN);
        at = fill(roles, at, section.sidewalks() / 2, Role.SIDEWALK);
        at = fill(roles, at, section.lanes() / 2, Role.LANE);
        at = fill(roles, at, section.median(), Role.MEDIAN);
        at = fill(roles, at, section.lanes() - section.lanes() / 2, Role.LANE);
        at = fill(roles, at, section.sidewalks() - section.sidewalks() / 2, Role.SIDEWALK);
        at = fill(roles, at, section.greenery() - section.greenery() / 2, Role.GREEN);
        if (at != width) throw new IllegalStateException("Road section roles do not cover its paved width");
        int before = (width - 1) / 2;
        var result = new ArrayList<Column>(width);
        for (int i = 0; i < width; i++) result.add(new Column(i - before, roles[i]));
        return List.copyOf(result);
    }

    private static int fill(Role[] roles, int at, int count, Role role) {
        for (int i = 0; i < count; i++) roles[at++] = role;
        return at;
    }

    /** Smallest and largest lane offsets, or {@code null} when the specification has no lane. */
    public static int[] laneBounds(RoadNetwork.Spec spec) {
        int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
        for (Column column : of(spec)) {
            if (column.role() != Role.LANE) continue;
            low = Math.min(low, column.offset());
            high = Math.max(high, column.offset());
        }
        return low == Integer.MAX_VALUE ? null : new int[]{low, high};
    }
}
