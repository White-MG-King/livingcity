package citysim;

import java.util.Objects;

/**
 * A zoned parcel: a rectangle inside a planning unit's clear area that faces a street on one of
 * its sides. Parcels are the only locations the economy may match a building against.
 *
 * @param id            stable parcel id
 * @param unitId        owning planning unit
 * @param zone          land-use category of the unit (never UNZONED for a usable parcel)
 * @param rect          usable rectangle in world coordinates
 * @param frontage      side of {@code rect} facing the street
 * @param frontageStreet id of that street
 * @param frontageLength length of the shared boundary with the street corridor
 */
public record Parcel(long id, long unitId, Zone zone, SpatialIndex.Rect rect, Side frontage,
                     long frontageStreet, int frontageLength) {
    public enum Side { NORTH, EAST, SOUTH, WEST }

    public Parcel {
        Objects.requireNonNull(zone);
        Objects.requireNonNull(rect);
        Objects.requireNonNull(frontage);
        if (zone == Zone.UNZONED) throw new IllegalArgumentException("parcel needs a zone");
        if (frontageLength < 1) throw new IllegalArgumentException("parcel needs positive frontage");
    }

    public int width() { return rect.width(); }
    public int depth() { return rect.depth(); }
    public int area() { return rect.width() * rect.depth(); }
}
