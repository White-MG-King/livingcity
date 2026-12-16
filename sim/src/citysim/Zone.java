package citysim;

import java.util.Objects;

/**
 * A land-use zone plus the "not yet zoned" state. The four zoned categories reuse the
 * {@link DevelopmentPolicy.Zone} vocabulary already used by LivingCity's economy, so the
 * building classification is shared rather than duplicated. {@code UNZONED} is the reserved
 * category: undeveloped land and any parcel not yet assigned a use.
 */
public enum Zone {
    UNZONED(DevelopmentPolicy.Zone.RESERVE, "尚未分区"),
    RESIDENTIAL(DevelopmentPolicy.Zone.RESIDENTIAL, "居住"),
    COMMERCIAL(DevelopmentPolicy.Zone.COMMERCIAL, "商业"),
    PRODUCTION(DevelopmentPolicy.Zone.PRODUCTION, "生产"),
    CIVIC(DevelopmentPolicy.Zone.CIVIC, "市政");

    private final DevelopmentPolicy.Zone internal;
    private final String label;

    Zone(DevelopmentPolicy.Zone internal, String label) {
        this.internal = internal;
        this.label = label;
    }

    /** The corresponding zone in the existing economic classification. */
    public DevelopmentPolicy.Zone internal() { return internal; }

    public String label() { return label; }

    /** Land-use category for a building kind, using the existing policy mapping. */
    public static Zone forBuilding(BuildingKind kind) {
        return switch (DevelopmentPolicy.zone(kind)) {
            case RESIDENTIAL -> RESIDENTIAL;
            case COMMERCIAL -> COMMERCIAL;
            case PRODUCTION -> PRODUCTION;
            case CIVIC -> CIVIC;
            case RESERVE -> UNZONED;
        };
    }

    public static Zone of(DevelopmentPolicy.Zone internal) {
        Objects.requireNonNull(internal);
        for (Zone zone : values()) if (zone.internal == internal) return zone;
        throw new IllegalArgumentException("unknown zone " + internal);
    }
}
