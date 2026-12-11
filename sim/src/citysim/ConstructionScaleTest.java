package citysim;

final class ConstructionScaleTest {
    private ConstructionScaleTest() {}

    static void run() {
        int previous = 0;
        for (int population : new int[]{50, 500, 2500, 10000}) {
            var city = fixture(population);
            for (int turn = 0; turn < 30; turn++) PlannerCycle.step(city);
            int houses = city.countActive(BuildingKind.HOUSE);
            require(houses > previous, "Housing output did not scale at population " + population);
            require(100000 - city.timber == city.buildings.size() * CityLedger.BUILD_TIMBER
                    && 100000 - city.stone == city.buildings.size() * CityLedger.BUILD_STONE, "Housing payment was duplicated or lost");
            require(Math.abs(city.totalLaborProduced - city.totalBuildHours - city.totalFarmHours - city.totalOpsHours
                    - city.totalIndustryHours - city.totalIdleHours) < 1e-6, "Labor ledger does not reconcile");
            previous = houses;
        }

        var city = fixture(500);
        city.placeExisting(BuildingKind.HOUSE, 500);
        var blocked = new CityLedger.Project(BuildingKind.HOUSE, 2, 120);
        var ready = new CityLedger.Project(BuildingKind.WELL, 1, 240);
        city.activeProject = blocked;
        city.additionalProjects.add(ready);
        PlannerCycle.prepareConstruction(city);
        ready.constructionUnits.get(0).reservedBuildingId = 5000;
        city.requestRoad(10, 0, 4, 200000, 0);
        city.requestRoad(11, 0, 4, 1, 0);
        PlannerCycle.step(city, id -> id == 5000);
        require(blocked.paidHours == 0 && ready.paidHours > 0 && city.lastRoadHours > 0,
                "A blocked primary site stopped feasible building or road work");
        var well = BuildingDefinitions.get(BuildingKind.WELL);
        double limit = city.config.constructionCrewEfficiency * Math.sqrt(well.width() * well.depth());
        require(ready.paidHours <= limit, "A single site pulled an unbounded workforce");
        PlannerCycle.step(city, id -> id == 5000);
        require(city.roadOrder(10).paidHours == 0 && city.roadOrder(11).delivered, "An unfunded road pinned the road queue");

        city.stone = 0;
        double before = ready.paidHours, wood = city.timber;
        PlannerCycle.step(city, id -> id == 5000);
        require(ready.paidHours == before && city.timber == wood, "Missing stone still consumed labor or timber");
        var economic = new CityLedger(219, new CityConfig());
        economic.population = 100;
        economic.placeExisting(BuildingKind.HOUSE, 100);
        economic.enableEconomy();
        economic.economy.setFood(10000);
        economic.addTimber(512);
        economic.addStone(512);
        var castle = new CityLedger.Project(BuildingKind.CASTLE, 1, BuildingKind.CASTLE.buildHours(economic.config));
        var publicWell = new CityLedger.Project(BuildingKind.WELL, 1, 240);
        economic.activeProject = castle;
        economic.additionalProjects.add(publicWell);
        PlannerCycle.step(economic);
        require(castle.paidHours == 0 && publicWell.paidHours > 0, "Missing gold held up an unrelated public well");
        System.out.println("CONSTRUCTION SCALE PASS: four populations, balanced ledgers, per-site capacity, and blocked-order isolation");
    }

    private static CityLedger fixture(int population) {
        var config = new CityConfig();
        config.birthChance = config.immigrantChance = 0;
        config.requireBuildingMaterials = true;
        var city = new CityLedger(119, config);
        city.population = population;
        city.foodPoints = population * 200;
        city.timber = city.stone = 100000;
        return city;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
