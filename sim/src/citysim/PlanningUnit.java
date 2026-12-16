package citysim;

import java.util.List;

/**
 * A committed planning unit: the cell of the {@link HierarchicalGrid} it owns at its own level,
 * its zone and the parcels its clear area was divided into. A planning unit is not a building;
 * it may hold several parcels or none.
 *
 * <p>For a promoted unit (level above zero) the cell is the parent cell; the base (L0) cells it
 * covers are implied by {@link HierarchicalGrid.Cell#children()} recursively. {@code rebuilt}
 * marks a unit produced by {@link Promotion}; ordinary committed units have {@code false}.
 */
public record PlanningUnit(long id, Zone zone, HierarchicalGrid.Cell cell, List<Parcel> parcels, boolean rebuilt) {
    public PlanningUnit {
        if (zone == null || cell == null) throw new IllegalArgumentException("unit needs zone and cell");
        parcels = List.copyOf(parcels);
    }

    public int level() { return cell.level(); }

    /** True when produced by a hierarchical promotion (equivalent to {@link #rebuilt()}). */
    public boolean promoted() { return rebuilt; }

    /** The four children of this unit's cell; empty at L0. */
    public List<HierarchicalGrid.Cell> children() { return cell.children(); }

    public int baseCellCount() { return 1 << (2 * cell.level()); }
}
