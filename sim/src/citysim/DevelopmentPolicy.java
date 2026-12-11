package citysim;

/** Development preferences apply to new requests without rewriting existing reservations. */
public enum DevelopmentPolicy {
    STANDARD(100, 3, new StreetWeights(5.6, 1.5, 1.0, 1.4, 2.0, 0.30), 32, 2),
    COMPACT(65, 2, new StreetWeights(5.1, 2.3, 1.3, 1.7, 2.3, 0.50), 24, 2),
    EXPANSIVE(145, 4, new StreetWeights(7.0, 1.0, 0.9, 1.2, 1.7, 0.18), 40, 2);

    public enum Zone { RESIDENTIAL, COMMERCIAL, PRODUCTION, CIVIC, RESERVE }

    private final int reservePercent;
    private final int maximumGrade;
    private final StreetWeights streetWeights;
    private final int gridSpacing;
    private final int maximumAggregation;

    public record StreetWeights(double area, double reuse, double connectivity, double roads,
                                double earthwork, double distance) {}

    DevelopmentPolicy(int reservePercent, int maximumGrade, StreetWeights streetWeights,
                      int gridSpacing, int maximumAggregation) {
        this.reservePercent = reservePercent;
        this.maximumGrade = maximumGrade;
        this.streetWeights = streetWeights;
        this.gridSpacing = gridSpacing;
        this.maximumAggregation = maximumAggregation;
    }

    public int reservePercent() { return reservePercent; }
    public StreetWeights streetWeights() { return streetWeights; }
    public int maximumGrade() { return maximumGrade; }

    /**
     * Preferred base grid spacing for new planning districts, in blocks. A compact city packs
     * smaller blocks, an expansive one leaves wider blocks for later redevelopment. This only
     * affects new districts: changing policy never reorganizes an existing grid.
     */
    public int gridSpacing() { return gridSpacing; }

    public double[] gridAspectRatios() {
        return switch (this) {
            case COMPACT -> new double[]{1.15, 1.25, 1.35};
            case STANDARD -> new double[]{1.2, 1.35, 1.5};
            case EXPANSIVE -> new double[]{1.25, 1.4, 1.6};
        };
    }

    /**
     * Largest aggregation a policy will request when a pending building does not fit one cell.
     * Bounded so a single oversized demand cannot swallow a whole district.
     */
    public int maximumAggregation() { return maximumAggregation; }

    /**
     * Reserved for future use: how readily a policy prefers horizontal expansion over
     * redeveloping existing land. Not consulted by the current planner.
     */
    public double expansionVersusRedevelopment() { return reservePercent / 100.0; }

    /**
     * Reserved for future use: how strongly a policy protects historical districts during
     * redevelopment. Not consulted by the current planner.
     */
    public double historicalPreservation() { return switch (this) { case COMPACT -> 0.6; case STANDARD -> 0.4; case EXPANSIVE -> 0.2; }; }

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
