package citysim;

import java.util.List;
import java.util.Objects;

/**
 * In-memory logical unit of the v2 spatial model: one committed cell with its zone and the
 * parcels generated from its clear area. A planning unit (cell) is not a building; it is the
 * smallest development area that is committed as a whole, and it may hold several parcels.
 */
public record PlanningUnit(long id, Zone zone, List<HierarchicalGrid.Cell> cells, List<Parcel> parcels) {
    public PlanningUnit {
        Objects.requireNonNull(zone);
        cells = List.copyOf(cells);
        parcels = List.copyOf(parcels);
    }

    /** The cell committed by this unit (its first and only cell for the prototype's L0 units). */
    public HierarchicalGrid.Cell cell() { return cells.get(0); }

    public int level() { return cell().level(); }
}
