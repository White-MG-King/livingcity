package citysim;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic parcel generator for one road-facing side of a cell.
 *
 * <p>The cell's clear area (everything strictly inside the four reserved wall corridors) is cut
 * into strips parallel to the chosen street. A strip is {@code depth} blocks deep, and is cut
 * into parcels {@code frontage} blocks wide along the street. A leftover sliver narrower than
 * {@code frontage} stays undeveloped.
 *
 * <p>Guarantees: every parcel lies entirely inside the clear area, so it can never overlap any
 * corridor of its own cell; and it touches the chosen street's reserved corridor on its full
 * frontage, so it has real road access. The first strip starts at the street corridor's inner
 * edge; further strips continue inward while a full {@code depth} still fits.
 */
public final class ParcelLayout {
    /**
     * @param frontage minimum net frontage facing the street, in blocks
     * @param depth    minimum net depth from the street, in blocks
     * @param setback  margin kept free inside a parcel between its edge and the building
     */
    public record Spec(int frontage, int depth, int setback) {
        public Spec {
            if (frontage < 1 || depth < 1 || setback < 0) throw new IllegalArgumentException("invalid parcel spec");
        }
        public int buildFrontage() { return frontage - 2 * setback; }
        public int buildDepth() { return depth - 2 * setback; }
    }

    private ParcelLayout() {}

    /**
     * Generates parcel drafts of {@code cell} facing the street on {@code side}. Only drafts in
     * the front row (touching the street corridor serving this side) are returned: deeper rows
     * face the opposite street and are generated when that side is chosen.
     */
    public static List<CityPlan.ParcelDraft> generate(CityPlan plan, HierarchicalGrid.Cell cell,
                                                      Parcel.Side side, Spec spec) {
        var clear = plan.clearArea(cell);
        if (clear.width() < 1 || clear.depth() < 1) return List.of();
        var street = plan.projectedStreet(cell, side);
        if (street == null) return List.of();
        var drafts = new ArrayList<CityPlan.ParcelDraft>();
        for (var candidate : layout(cell, side, spec, clear, street)) {
            if (!clearOfEveryStreet(plan, candidate.rect())) continue;
            if (CityPlan.contact(street, candidate.rect()) < 1) continue;
            drafts.add(candidate);
        }
        return List.copyOf(drafts);
    }

    private static boolean clearOfEveryStreet(CityPlan plan, SpatialIndex.Rect rect) {
        for (var s : plan.streets()) {
            var c = s.corridor();
            if (rect.x() <= c.maxX() && c.x() <= rect.maxX() && rect.z() <= c.maxZ() && c.z() <= rect.maxZ()) return false;
        }
        return true;
    }

    /** True when rect overlaps none of the four wall corridors of the cell itself. */
    public static boolean insideClearArea(CityPlan plan, HierarchicalGrid.Cell cell, SpatialIndex.Rect rect) {
        var clear = plan.clearArea(cell);
        return rect.x() >= clear.x() && rect.z() >= clear.z() && rect.maxX() <= clear.maxX() && rect.maxZ() <= clear.maxZ();
    }

    /** Raw strips and parcels inside the clear area; the caller filters against street corridors. */
    private static List<CityPlan.ParcelDraft> layout(HierarchicalGrid.Cell cell, Parcel.Side side,
                                                     Spec spec, SpatialIndex.Rect clear, Street street) {
        var drafts = new ArrayList<CityPlan.ParcelDraft>();
        switch (side) {
            case NORTH -> {
                int z = clear.z();
                for (int x = clear.x(); x + spec.frontage() - 1 <= clear.maxX(); x += spec.frontage())
                    drafts.add(new CityPlan.ParcelDraft(new SpatialIndex.Rect(x, z, spec.frontage(), spec.depth()), side, street.id(), spec.frontage()));
            }
            case SOUTH -> {
                int z = clear.maxZ() - spec.depth() + 1;
                for (int x = clear.x(); x + spec.frontage() - 1 <= clear.maxX(); x += spec.frontage())
                    drafts.add(new CityPlan.ParcelDraft(new SpatialIndex.Rect(x, z, spec.frontage(), spec.depth()), side, street.id(), spec.frontage()));
            }
            case WEST -> {
                int x = clear.x();
                for (int z = clear.z(); z + spec.depth() - 1 <= clear.maxZ(); z += spec.depth())
                    drafts.add(new CityPlan.ParcelDraft(new SpatialIndex.Rect(x, z, spec.frontage(), spec.depth()), side, street.id(), spec.frontage()));
            }
            case EAST -> {
                int x = clear.maxX() - spec.frontage() + 1;
                for (int z = clear.z(); z + spec.depth() - 1 <= clear.maxZ(); z += spec.depth())
                    drafts.add(new CityPlan.ParcelDraft(new SpatialIndex.Rect(x, z, spec.frontage(), spec.depth()), side, street.id(), spec.frontage()));
            }
        }
        return drafts;
    }
}
