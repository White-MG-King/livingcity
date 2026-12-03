package citysim;

/** Development preferences apply to new requests without rewriting existing reservations. */
public enum DevelopmentPolicy {
    STANDARD(100, 3, new StreetWeights(5.6, 1.5, 1.0, 1.4, 2.0, 0.30)),
    COMPACT(65, 2, new StreetWeights(5.1, 2.3, 1.3, 1.7, 2.3, 0.50)),
    EXPANSIVE(145, 4, new StreetWeights(7.0, 1.0, 0.9, 1.2, 1.7, 0.18));

    public enum Zone { RESIDENTIAL, COMMERCIAL, PRODUCTION, CIVIC, RESERVE }

    private final int reservePercent;
    private final int maximumGrade;
    private final StreetWeights streetWeights;

    public record StreetWeights(double area, double reuse, double connectivity, double roads,
                                double earthwork, double distance) {}

    DevelopmentPolicy(int reservePercent, int maximumGrade, StreetWeights streetWeights) {
        this.reservePercent = reservePercent;
        this.maximumGrade = maximumGrade;
        this.streetWeights = streetWeights;
    }

    public int reservePercent() { return reservePercent; }
    public StreetWeights streetWeights() { return streetWeights; }
    public int maximumGrade() { return maximumGrade; }

    public static Zone zone(BuildingKind kind) {
        return switch (kind) {
            case HOUSE -> Zone.RESIDENTIAL;
            case WAREHOUSE, TRADE_POST, PORT -> Zone.COMMERCIAL;
            case SAWMILL, MINE, SMELTER, SMITHY -> Zone.PRODUCTION;
            case WELL, PLAZA, CASTLE, WALL -> Zone.CIVIC;
            case ROAD -> Zone.RESERVE;
        };
    }

    public static boolean ordinary(BuildingKind kind) {
        return kind != BuildingKind.PORT && kind != BuildingKind.MINE && kind != BuildingKind.WALL && kind != BuildingKind.ROAD;
    }

    public static double hoursPerSquareMetre(BuildingKind kind, CityConfig config) {
        var definition = BuildingDefinitions.get(kind);
        return BuildingDefinitions.hours(kind, config) / (definition.width() * definition.depth());
    }
}
