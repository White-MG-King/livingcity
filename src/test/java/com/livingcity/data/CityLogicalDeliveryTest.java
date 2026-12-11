package com.livingcity.data;

import citysim.BuildingEntry;
import citysim.BuildingKind;
import citysim.CityEconomy;
import citysim.RoadGrid;
import citysim.RoadNetwork.Point;
import citysim.SpatialIndex.Rect;
import citysim.Stockpile;
import com.livingcity.stage.CityBlueprint;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.util.math.BlockPos;

import java.util.List;

final class CityLogicalDeliveryTest {
    private static final int HOUSES = 178;

    static void run() {
        legacyBackfill();
        newDelivery(BuildingKind.HOUSE);
        newDelivery(BuildingKind.WAREHOUSE);
        parallelDelivery();
        System.out.println("LOGICAL DELIVERY PASS: 178 legacy homes, zero entity writes, blocked and resumed cycles, house/warehouse payment, and NBT reload");
    }

    private static void legacyBackfill() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        // Committed development requires territory first, so the fixture claims before it builds.
        for (int z = 0; z < 17; z++) for (int x = 0; x < 22; x++) require(registry.claim(city, x, z), "terrain fixture");
        for (int z = 0; z < 6; z++) for (int x = 0; x < 8; x++) block(registry, city, 24 + x * 40, 24 + z * 40);
        var ledger = city.harness().city;
        for (int i = 0; i < HOUSES; i++) ledger.placeExisting(BuildingKind.HOUSE, 4);
        registry = reload(registry); // no logic positions or pending jobs exist in this old-style save
        city = registry.byId(1);
        ledger = city.harness().city;
        ledger.population = 200;
        ledger.config.cyclesPerDay = Integer.MAX_VALUE;
        stock(city);
        require(city.land.unlocatedBuildings(city) >= HOUSES && city.land.displayPlots(city).isEmpty(), "old houses had map markers");
        while (registry.rules().construction() != 0) registry.rules().nextConstruction();
        final long from = ledger.cycleCount;
        long tick = 0;
        for (; tick < 2200 && city.land.unlocatedBuildings(city) > 0; tick++) {
            city.land.development.backfill(city, tick, Long.MAX_VALUE, pos -> true);
            if (tick % 4 == 0) registry.deliveryCycle().commit(city);
        }
        require(city.land.unlocatedBuildings(city) == 0, "backlog stopped: " + city.land.unlocatedBuildings(city) + " unlocated, " + city.land.development.reason());
        require(ledger.cycleCount > from && ledger.population == 200 && ledger.totalBeds() == HOUSES * 4
                && ledger.timber == 256 && ledger.stone == 256, "backfill ran economic settlement a second time");
        require(city.anchorCount() == 0 && !city.land.hasActiveConstruction(), "logic started physical construction");
        require(city.land.development.materializationCount() == ledger.buildings.size(), "a delivered row is absent from the presentation queue");
        var before = city.writeNbt(new NbtCompound());
        var first = city.land.development.waiting();
        var retry = 12_000;
        city.land.development.postpone(first, retry, "fixture retries this later");
        var next = city.land.development.waiting();
        require(next != null && next.id() != first.id(), "a postponed job pinned the queue");
        var saved = reload(registry);
        city = saved.byId(1);
        require(saved.rules().construction() == 0 && city.land.development.waiting().id() == next.id()
                && city.land.development.materializationCount() == ledger.buildings.size(), "reload changed the paused projection queue");
        var mapCity = CityMapApi.render(saved, 0, 0, 22, 17).cities().get(0);
        require(mapCity.unlocatedBuildings() == 0
                && mapCity.buildings().stream().filter(row -> row.kind().equals("HOUSE")).count() == HOUSES,
                "actual map API did not project all 178 locations");
        for (var row : ledger.buildings) {
            if (row.kind != BuildingKind.HOUSE) continue;
            var site = city.land.development.site(row.id);
            var plot = site.plot();
            require(before.getCompound("buildingPlots").getCompound(Integer.toString(row.id)).equals(plot.write()), "plot moved after reload");
            var marker = CityMapSnapshot.located(city, row, city.land.mapBuilding(city, row));
            require(marker.x() == plot.x() + plot.width() / 2 && marker.z() == plot.z() + plot.depth() / 2
                    && marker.sync().equals("pending"), "map did not read the logical plot");
            var index = saved.spaces().index().query(CitySpaces.rect(plot));
            require(index.stream().anyMatch(hit -> hit.claim().key().ref().equals(Integer.toString(row.id))
                    && hit.claim().key().purpose().equals("building")), "spatial reservation was lost");
        }
        System.out.printf("LOGICAL BACKFILL: %d real homes, %d fixture ticks, %d completed economic cycles%n",
                HOUSES, tick, ledger.cycleCount - from);
    }

    private static void newDelivery(BuildingKind kind) {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        var ledger = city.harness().city;
        stock(city);
        ledger.population = kind == BuildingKind.HOUSE ? 20 : 0;
        int beds = ledger.totalBeds();
        int existing = ledger.buildings.size();
        require(ledger.requestBuilding(kind, -1), "could not start building " + kind);
        var p = ledger.activeProject;
        var clock = city.clock();
        clock.setSpeed(0);
        require(clock.requestStep() && clock.decisionDue(), "manual step did not open");
        require(!registry.deliveryCycle().prepare(List.of(city), 0, Long.MIN_VALUE, pos -> true)
                && clock.decisionDue() && ledger.cycleCount == 0, "an unfinished decision completed the round");
        registry = reload(registry);
        city = registry.byId(1);
        ledger = city.harness().city;
        clock = city.clock();
        p = ledger.activeProject;
        require(clock.decisionDue() && registry.deliveryCycle().prepare(List.of(city), 1, Long.MAX_VALUE, pos -> true),
                "empty plots never completed the pending round");
        require(city.land.development.reason().contains("受阻"), "missing blocked reason");
        registry.deliveryCycle().commit(city);
        clock.finishDecision();
        require(!clock.decisionDue() && ledger.cycleCount == 1 && p.paidHours == 0 && ledger.totalBeds() == beds
                && ledger.buildings.size() == existing && ledger.timber == 256 && ledger.stone == 256, "productive work spent before land");
        block(registry, city, 24, 8);
        registry.claim(city, 1, 0);
        require(registry.deliveryCycle().prepare(List.of(city), 30, Long.MAX_VALUE, pos -> true)
                && reservedId(p) > 0 && city.land.displayPlots(city).isEmpty(), "prepared plot not reserved or exposed too early");
        int id = reservedId(p);
        registry = reload(registry);
        city = registry.byId(1);
        ledger = city.harness().city;
        ledger.config.cyclesPerDay = Integer.MAX_VALUE;
        ledger.clearRoadOrders();
        require(city.land.development.prepared(id) && reservedId(ledger.activeProject) == id,
                "prepared plot or payment identity lost");
        ledger.activeProject.paidHours = ledger.activeProject.requiredHours;
        if (!ledger.activeProject.constructionUnits.isEmpty()) {
            ledger.activeProject.constructionUnits.get(0).paidHours = ledger.activeProject.requiredHours;
        }
        registry.deliveryCycle().commit(city);
        BuildingEntry row = ledger.buildings.stream().filter(b -> b.id == id).findFirst().orElseThrow();
        var definition = citysim.BuildingDefinitions.get(kind);
        require(row.state == BuildingEntry.State.ACTIVE && row.kind == kind && city.land.mapBuilding(city, row) != null
                && city.land.displayPlots(city).containsKey(id) && city.buildingAnchor(id) == null, "economic and space delivery did not publish together");
        require(ledger.timber == 256 - definition.planks() && ledger.stone == 256 - definition.stone()
                && ledger.totalBeds() == beds + (kind == BuildingKind.HOUSE ? ledger.config.houseBeds : 0), "delivery was charged incorrectly");
        require(kind != BuildingKind.WAREHOUSE || !CityBlueprint.hasFormalAsset(city.land.development.site(id).blueprint()),
                "asset-free delivery fixture accidentally used a formal blueprint");
        registry.deliveryCycle().commit(city);
        require(ledger.timber == 256 - definition.planks() && ledger.stone == 256 - definition.stone(),
                "a repeated cycle charged the same delivery twice");
    }

    private static int reservedId(citysim.CityLedger.Project project) {
        return project.constructionUnits.isEmpty() ? project.reservedBuildingId
                : project.constructionUnits.get(0).reservedBuildingId;
    }

    private static void parallelDelivery() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        for (int z = 0; z < 5; z++) for (int x = 0; x < 6; x++) require(registry.claim(city, x, z), "district fixture");
        block(registry, city, 24, 8);
        block(registry, city, 64, 8);
        var ledger = city.harness().city;
        ledger.population = 500;
        stock(city);
        require(ledger.requestBuilding(BuildingKind.HOUSE, -1), "legacy housing request");
        for (long id : registry.gridPlanning().roadIds(city.id)) {
            registry.roadWorks().register(city, registry.roadNetwork().graph().segment(id));
        }
        while (registry.rules().construction() != 0) registry.rules().nextConstruction();

        var save = registry.writeNbt(new NbtCompound());
        var oldLedger = save.getCompound("cities").getCompound("1").getCompound("ledger");
        oldLedger.putInt("schemaVersion", 6);
        var oldProject = oldLedger.getCompound("activeProject");
        oldProject.putInt("n", 3);
        oldProject.putDouble("requiredHours", ledger.config.houseBuildHours * 3);
        oldProject.putDouble("paidHours", 12);

        registry = CityRegistry.read(save);
        city = registry.byId(1);
        ledger = city.harness().city;
        require(registry.deliveryCycle().prepare(List.of(city), 1, Long.MAX_VALUE, pos -> true), "parallel plot preparation");
        var project = ledger.activeProject;
        var ids = project.constructionUnits.stream().map(unit -> unit.reservedBuildingId)
                .filter(city.land.development::prepared).toList();
        require(ids.size() >= 2 && ids.stream().distinct().count() == ids.size(), "parallel units need distinct plots");
        require(project.constructionUnits.get(0).paidHours == 12 && city.land.displayPlots(city).isEmpty(),
                "legacy paid hours or hidden reservation changed");

        registry = reload(registry);
        city = registry.byId(1);
        ledger = city.harness().city;
        ledger.config.cyclesPerDay = Integer.MAX_VALUE;
        var resumed = ledger.activeProject;
        require(registry.rules().construction() == 0 && ids.stream().allMatch(city.land.development::prepared)
                && resumed.constructionUnits.get(0).paidHours == 12, "parallel reservation or labor did not round-trip");
        registry.deliveryCycle().commit(city);
        long progressing = resumed.constructionUnits.stream().filter(unit -> unit.paidHours > 0).count();
        require(progressing >= 2, "one logical round did not fund independent units");
        long complete = 0;
        for (int tick = 20; tick <= 1600 && complete < ids.size(); tick += 20) {
            require(registry.deliveryCycle().prepare(List.of(city), tick, Long.MAX_VALUE, pos -> true), "round did not resolve");
            registry.deliveryCycle().commit(city);
            complete = ledger.buildings.stream().filter(row -> ids.contains(row.id)).count();
        }
        require(complete == ids.size() && ids.stream().allMatch(city.land.displayPlots(city)::containsKey)
                && city.anchorCount() == 0, "legacy batch failed to deliver its distinct logical locations");
        var view = new Rect(0, 0, 128, 128);
        var roads = registry.gridPlanning().streets(view);
        require(roads.stream().anyMatch(road -> road.state().equals("DELIVERED"))
                && roads.stream().noneMatch(road -> road.phase().equals("BUILT")),
                "Paid roads did not enter the logical graph independently of the writer");
        System.out.printf("PARALLEL DELIVERY PASS: %d reserved homes, logical road delivery and save migration%n", complete);
    }

    private static void stock(CityData city) {
        var ledger = city.harness().city;
        ledger.economy.setFood(200_000);
        ledger.economy.credit(Stockpile.stacks("minecraft:oak_planks", 256, 64), 0);
        ledger.economy.credit(Stockpile.stacks(CityEconomy.STONE, 256, 64), 0);
        ledger.economy.refresh(ledger);
        ledger.clearRoadOrders();
    }

    private static void block(CityRegistry registry, CityData city, int x, int z) {
        var spec = RoadGrid.growthStreet(RoadGrid.Trait.standard(), false);
        var a = new Point(x, 64, z);
        var b = new Point(x + 32, 64, z);
        var c = new Point(x + 32, 64, z + 32);
        var d = new Point(x, 64, z + 32);
        var edges = List.of(new RoadGrid.Edge(a,b,spec), new RoadGrid.Edge(b,c,spec),
                new RoadGrid.Edge(c,d,spec), new RoadGrid.Edge(d,a,spec));
        var terrain = new CityGridPlanning.Terrain(64,64,0,1,0);
        var result = registry.gridPlanning().reserve(city.id, edges, List.of(), List.of(new Rect(x+1,z+1,31,31)),
                area -> terrain, "fixed flat fixture");
        require(result.accepted(), "could not seed a district at " + x + "," + z + ": " + result.reason());
    }

    private static CityRegistry reload(CityRegistry registry) {
        return CityRegistry.read(registry.writeNbt(new NbtCompound()));
    }

    private static void require(boolean condition, String error) {
        if (!condition) throw new AssertionError(error);
    }
}
