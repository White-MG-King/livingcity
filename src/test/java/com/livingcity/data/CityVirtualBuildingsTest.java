package com.livingcity.data;

import citysim.BuildingEntry;
import citysim.BuildingKind;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.util.math.BlockPos;

/** Core capacity and map positions must survive a completely absent Minecraft world. */
final class CityVirtualBuildingsTest {
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    static void run() {
        var changedRegistry = new CityRegistry();
        var changedLand = changedRegistry.found(new BlockPos(8, 64, 8));
        for (int x = 0; x < 3; x++) for (int z = 0; z < 3; z++) changedRegistry.claim(changedLand, x, z);
        var home = changedLand.harness().city.placeExisting(BuildingKind.HOUSE, 4);
        var savedWithForecast = changedRegistry.writeNbt(new NbtCompound());
        var legacyForecasts = new NbtCompound();
        var futurePlot = new CityPlot(20, 20, 7, 9);
        legacyForecasts.put(Integer.toString(home.id), futurePlot.write());
        savedWithForecast.getCompound("cities").getCompound(Integer.toString(changedLand.id))
                .put("virtualSites", legacyForecasts);
        var reloaded = CityRegistry.read(savedWithForecast);
        var cityWithoutForecast = reloaded.byId(changedLand.id);
        var loadedHome = cityWithoutForecast.harness().city.buildings.stream()
                .filter(row -> row.id == home.id).findFirst().orElseThrow();
        check(cityWithoutForecast.land.mapBuilding(cityWithoutForecast, loadedHome) == null
                        && cityWithoutForecast.land.displayPlots(cityWithoutForecast).isEmpty(),
                "A legacy virtual position appeared on the map without a road-connected reservation");
        check(reloaded.spaces().index().query(CitySpaces.rect(futurePlot)).stream()
                        .noneMatch(row -> row.claim().key().purpose().equals("virtual-site")),
                "A legacy virtual footprint took up space");
        var geometry = CityMapApi.render(reloaded, 0, 0, 2, 2).cities().stream()
                .filter(row -> row.id() == changedLand.id).findFirst().orElse(null);
        check(geometry != null && geometry.unlocatedBuildings() >= 1
                        && geometry.buildings().stream().noneMatch(row -> row.id() == home.id),
                "A delivered but unplaced building must be counted without a fabricated map position");
        check(cityWithoutForecast.harness().city.totalBeds() == changedLand.harness().city.totalBeds(),
                "Removing preview locations changed ledger capacity");
        var registry = new CityRegistry();
        registry.rules().setSurvey(new CityRules.SurveySettings(false, 1, 1));
        int delivered = 0;
        for (int n = 0; n < 24; n++) {
            var city = registry.found(new BlockPos(n * 256 + 8, 64, 8));
            int cx = n * 16;
            for (int x = 0; x < 3; x++) for (int z = 0; z < 3; z++) registry.claim(city, cx + x, z);
            var ledger = city.harness().city;
            ledger.population = 24;
            ledger.addFood(100000);
            ledger.addTimber(128);ledger.addStone(128);
            ledger.quarryLocated = ledger.forestAvailable = true;
            ledger.quarryWork = citysim.CityLedger.QUARRY_HOURS;
            ledger.config.birthChance = ledger.config.immigrantChance = 0;
            ledger.config.redlineDays = 1000;
            city.harness().run(600);
            city.land.tickVirtual(city, (x, z) -> null);
            check(city.anchorCount() == 0 && ledger.totalBeds() >= 24, "housing still depends on world placement");
            check(ledger.coveredBy(BuildingKind.WELL) > 0, "virtual service building has no coverage");
            check(ledger.pendingBuildings() == 0 && city.land.pendingSync(city) >= 6, "capacity and sync queues remain coupled");
            check(city.land.displayPlots(city).isEmpty(), "ordinary sites appeared without district planning");
            delivered += city.land.pendingSync(city);
        }
        check(delivered > 4, "global survey concurrency limited core delivery");
        var saved = registry.writeNbt(new NbtCompound());
        var restored = CityRegistry.read(saved);
        for (var city : registry.cities()) {
            var loaded = restored.byId(city.id);
            check(loaded.harness().city.totalBeds() == city.harness().city.totalBeds(), "virtual beds lost on reload");
            check(loaded.land.displayPlots(loaded).isEmpty(), "reading the ledger displayed unassigned houses");
            check(loaded.land.pendingSync(loaded) == city.land.pendingSync(city), "sync queue lost on reload");
        }

        var city = registry.byId(1);
        var ledger = city.harness().city;
        var stopped = ledger.placeExisting(BuildingKind.PLAZA, 0);
        stopped.state = BuildingEntry.State.STOPPED;
        var ruin = ledger.placeExisting(BuildingKind.HOUSE, 4);
        ruin.state = BuildingEntry.State.RUIN;
        var paid = ledger.placeExisting(BuildingKind.HOUSE, 4);
        paid.state = BuildingEntry.State.UNDER_CONSTRUCTION;
        long built = paid.builtAtCycle;
        var old = registry.writeNbt(new NbtCompound()); old.putInt("registryVersion", 8);
        var unfinished = new NbtCompound();
        unfinished.putString("kind", "WELL"); unfinished.putInt("n", 2);
        unfinished.putDouble("requiredHours", 480); unfinished.putDouble("paidHours", 17);
        old.getCompound("cities").getCompound("1").getCompound("ledger").put("activeProject", unfinished);
        var upgraded = CityRegistry.read(old).byId(1);
        var migrated = upgraded.harness().city;
        check(migrated.activeProject != null && migrated.activeProject.paidHours == 17 && migrated.activeProject.delivered == 0,
                "unpaid legacy project was auto-completed");
        check(migrated.buildings.stream().anyMatch(b -> b.id == paid.id && b.state == BuildingEntry.State.ACTIVE && b.builtAtCycle == built),
                "paid legacy building did not activate without changing completion time");
        check(migrated.buildings.stream().anyMatch(b -> b.id == stopped.id && b.state == BuildingEntry.State.STOPPED)
                && migrated.buildings.stream().anyMatch(b -> b.id == ruin.id && b.state == BuildingEntry.State.RUIN), "migration revived stopped or ruined buildings");
        int beds = migrated.totalBeds();
        var entry = migrated.buildings.stream().filter(b -> b.id == paid.id).findFirst().orElseThrow();
        upgraded.setBuildingAnchor(entry.id, new BlockPos(4, 65, 4));
        migrated.finishConstruction(entry);
        check(migrated.totalBeds() == beds && upgraded.land.syncStatus(upgraded, entry).equals("synced"), "projection completion delivered capacity twice");

        var coast = new CityRegistry();
        var harbor = coast.found(new BlockPos(120, 64, 8));
        for (int x = 6; x >= 2; x--) check(coast.claim(harbor, x, 0), "test coast claim failed");
        var economy = harbor.harness().city;
        economy.population = 8; economy.placeExisting(BuildingKind.HOUSE, 8);
        java.util.function.BiFunction<Integer, Integer, CityMapSnapshot.Tile> map = (x, z) ->
                new CityMapSnapshot.Tile(63, x < 32 ? "ocean" : "plains", x < 32, null, false);
        for (int i = 0; i < 20 && harbor.land.portSite() == null; i++) harbor.land.tickVirtual(harbor, map);
        check(harbor.land.portSite() != null, "map-only coast search needed a loaded chunk");
        economy.addTimber(8);economy.addStone(4);
        economy.runIndustry(6); economy.runIndustry(6);
        harbor.land.tickVirtual(harbor, map);
        check(harbor.land.portOperating(harbor) && harbor.anchorCount() == 0
                && economy.countActive(BuildingKind.PORT) == 1 && economy.timber == 0 && economy.stone == 0,
                "virtual port cannot operate or charged incorrect materials");
        harbor.land.tickVirtual(harbor, map);
        check(economy.countActive(BuildingKind.PORT) == 1, "virtual port duplicated");
        var dock = economy.buildings.stream().filter(row -> row.kind == BuildingKind.PORT).findFirst().orElseThrow();
        check(harbor.land.mapBuilding(harbor, dock) != null && harbor.land.displayPlots(harbor).containsKey(dock.id),
                "The reserved port site disappeared from the map");
        System.out.println("VIRTUAL BUILDINGS PASS: " + delivered + " completed buildings across 24 cities without a Minecraft world; services, map-only port, persistence, legacy migration and no double activation");
    }
}
