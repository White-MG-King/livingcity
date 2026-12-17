package citysim;

/**
 * Stage A.3 / A3-8: multi-civilisation parameter presets for the spatial planner.
 *
 * <p>Design principle (user, A.3): do not let "block area" equate to "building capacity". A
 * promotion and a district's land-use mix are influenced by a civilisation's traits (density,
 * land-use efficiency, traffic demand, industrialisation, future land price), not only by
 * building size. This type is only the DATA/interface layer for later Stage A/B work: it holds
 * parameters a policy can supply to the planner, and describes which are consulted today and
 * which are intentionally reserved. <b>No planner behaviour reads these presets yet.</b>
 */
public enum SettlementTraits {
    /** Small plots, narrow domestic lanes, compact growth: agriculture-leaning villages. */
    AGRARIAN("农业文明", new int[]{0, 4, 4, 8, 12, 16}, new int[]{0, 1, 3, 5, 7, 9}, 1.15, 0.00, 0.10, 0.20, 0.40, 0.30),
    /** Balanced: trade and crafts, moderate lanes with room for later widened corridors. */
    MERCHANT("商业文明", new int[]{0, 4, 6, 10, 16, 24}, new int[]{0, 1, 3, 5, 7, 9}, 1.0, 0.05, 0.25, 0.50, 0.55, 0.60),
    /** Large plots, planned avenues, strong traffic demand and industrialisation. */
    INDUSTRIAL("工业文明", new int[]{0, 4, 8, 16, 24, 32}, new int[]{0, 1, 3, 5, 7, 9}, 0.85, 0.15, 0.45, 0.80, 0.80, 0.90);

    /**
     * @param name             display name (Chinese)
     * @param reserved         reserved corridor widths per road level (L1..L5), RoadSpec format
     * @param built            built (agricultural) widths per road level
     * @param plotScale        multiplier on the desired parcel size vs the default 7x7 spec
     * @param trafficDemand    reserved: 0..1 weight on promotion from traffic demand (future)
     * @param industrialisation reserved: 0..1 industrial era progress (future)
     * @param landUtilisation  reserved: 0..1 target land-use efficiency (future)
     * @param buildingDensity  reserved: 0..1 desired building density (future)
     * @param landPrice        reserved: 0..1 land-price elasticity (future economy)
     */
    SettlementTraits(String name, int[] reserved, int[] built, double plotScale, double trafficDemand,
                     double industrialisation, double landUtilisation, double buildingDensity, double landPrice) {
        this.name = name; this.reserved = reserved.clone(); this.built = built.clone(); this.plotScale = plotScale;
        this.trafficDemand = trafficDemand; this.industrialisation = industrialisation;
        this.landUtilisation = landUtilisation; this.buildingDensity = buildingDensity; this.landPrice = landPrice;
    }

    private final String name;
    private final int[] reserved, built;
    private final double plotScale, trafficDemand, industrialisation, landUtilisation, buildingDensity, landPrice;

    public String label() { return name; }
    public int[] reserved() { return reserved.clone(); }
    public int[] built() { return built.clone(); }
    public double plotScale() { return plotScale; }
    /** Reserved for future promotion policy: traffic demand weight. Not consulted by the planner. */
    public double trafficDemand() { return trafficDemand; }
    /** Reserved for future promotion policy: industrialisation progress. Not consulted by the planner. */
    public double industrialisation() { return industrialisation; }
    /** Reserved for future promotion policy: target land-use efficiency. Not consulted by the planner. */
    public double landUtilisation() { return landUtilisation; }
    /** Reserved for future promotion policy: desired building density. Not consulted by the planner. */
    public double buildingDensity() { return buildingDensity; }
    /** Reserved for the future economy: land-price elasticity. Not consulted by the planner. */
    public double landPrice() { return landPrice; }

    /** The RoadSpec this civilisation would found a city with (A3-2 table). */
    public SpatialConfig.RoadSpec roadSpec() { return new SpatialConfig.RoadSpec(reserved, built); }

    /** Land area usable for a given trait at 60 cells (input for later policy tuning). */
    public long usableAt60Cells() {
        var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(),
                SettlementEngine.Rules.defaults(), new SpatialConfig(0, 0, 0, SpatialConfig.Strategy.ORTHOGONAL,
                HierarchicalGrid.BASE, SpatialConfig.GENERATOR_VERSION, roadSpec()));
        int guard = 0;
        while (e.plan().committedCells().size() < 60 && guard < 4000) { if (e.cycle() == null && ++guard > 5) break; }
        return AreaAudit.summarize(e.plan(), e.rules(), e.terrain()).get(AreaAudit.Bucket.FINAL_USABLE);
    }
}
