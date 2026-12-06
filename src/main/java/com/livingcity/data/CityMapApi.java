package com.livingcity.data;

import citysim.BuildingDefinitions;
import citysim.BuildingEntry;
import citysim.CityNeedsReport;
import com.livingcity.sensor.CitySimTicker;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small world headings, bounded map geometry, and separately requested object pages. */
public final class CityMapApi {
    private static final com.google.gson.Gson JSON = new com.google.gson.Gson();
    private CityMapApi() {}
    public record Head(int id, int nationId, String nationName, boolean capital, CityMapSnapshot.Point hall,
                       boolean missing, int pop, int beds, long cycle) {}
    public record Summary(int protocol, String mode, boolean present, boolean editable, String world, long cycles,
                          int speed, double effective, boolean gamePaused, boolean suspended, boolean unlimited,
                          int limit, String layer, CityMapSnapshot.Point player, List<Head> cities, boolean tradeSupported,
                          CityConstructionQueue.Status survey) {}
    /** {@code buildings} holds only committed positions; the two counters describe what is not on the map yet. */
    public record Geometry(int id, int nationId, String nationName, boolean capital, CityMapSnapshot.Point hall,
                           boolean missing, int pop, int beds, int pendingBeds, int pendingBuildings, int unlocatedBuildings, long cycle,
                           List<CityMapSnapshot.Point> chunks, List<CityMapSnapshot.Point> roads,
                           List<CityMapSnapshot.Building> buildings, List<CityMapSnapshot.Plot> plots,
                           CityMapSnapshot.Point quarrySite, double quarry, PortDrawing trade) {}
    public record PortDrawing(CityTrade.Port port, boolean operating) {}
    public record BuildingDetail(int id, String kind, int level, int beds, String state, String sync,
                                 Integer x, Integer z, int width, int depth, boolean busy, CityDevelopment.Drawing development, Double standardHoursPerArea,
                                 boolean removableWithoutBlueprint, boolean located) {}
    /** Counters are part of the revision: a legacy building leaving the unlocated count must refresh the map. */
    private record GeometryKey(int id, int nation, CityMapSnapshot.Point hall, boolean missing,
                               List<CityMapSnapshot.Point> chunks, List<CityMapSnapshot.Point> roads,
                               List<CityMapSnapshot.Building> buildings, List<CityMapSnapshot.Plot> plots,
                               CityMapSnapshot.Point quarry, PortDrawing port, int pendingBuildings, int unlocatedBuildings) {}
    public record RenderState(String mode, List<Geometry> cities, Object war, List<CityMapSnapshot.Expedition> expeditions,
                              List<CityTrade.Sailing> voyages, boolean tradeSupported, boolean unlimited, String layer,
                              List<CityGridPlanning.BlockDrawing> streetBlocks, List<CityGridPlanning.Street> designRoads,
                              List<CityDevelopment.Drawing> development) {}
    public record Page(String type, long id, int city, String tab, int page, int pageSize, int total,
                       String revision, boolean unchanged, Object data) {}

    public static Page planningObject(CityRegistry registry, String type, long id, String previous) {
        var planner = registry.gridPlanning();
        Object data = type.equals("road") ? planner.road(id) : planner.block(id);
        if (data == null) throw new IllegalArgumentException("道路或街区不存在");
        int city = data instanceof CityGridPlanning.RoadDetail detail ? detail.road().city()
                : ((CityGridPlanning.BlockDetail) data).block().city();
        String revision = Integer.toUnsignedString(JSON.toJson(data).hashCode());
        boolean unchanged = revision.equals(previous);
        return new Page(type, id, city, "overview", 0, 32, 1, revision, unchanged, unchanged ? null : data);
    }

    static Head head(CityData city) {
        var ledger = city.harness().city;
        return new Head(city.id, city.nationId(), city.registry.nations().name(city.nationId()),
                city.registry.nations().capital(city.nationId()) == city.id, CityMapSnapshot.Point.at(city.townHallPos()),
                city.land.hallMissing, ledger.population, ledger.totalBeds(), ledger.cycleCount);
    }

    public static Summary summary(MinecraftServer server, ServerPlayerEntity player, boolean gamePaused) {
        var registry = CityRegistry.get(server);
        var clock = registry.byId(1).clock();
        return new Summary(4, "live", true, CityMapSnapshot.canControl(server, player), server.getSaveProperties().getLevelName(),
                registry.worldCycle(), clock.speed(), clock.running() ? clock.effectiveSpeed() : 0, gamePaused,
                clock.suspended(), registry.rules().unlimited(), registry.rules().territory(), "surface",
                player.getWorld() == server.getOverworld() ? CityMapSnapshot.Point.at(player.getBlockPos()) : null,
                registry.cities().stream().filter(CityData::isFounded).map(CityMapApi::head).toList(), true,
                registry.construction().status(server.getOverworld(), registry));
    }

    public static RenderState render(CityRegistry registry, int x, int z, int width, int depth) {
        var rows = new ArrayList<Geometry>();
        var visibleChunks = new java.util.HashMap<Integer, List<CityMapSnapshot.Point>>();
        for (var hit : registry.spaces().index().query(new citysim.SpatialIndex.Rect(x * 16, z * 16, width * 16, depth * 16))) {
            var claim = hit.claim();
            if (claim.role() == citysim.SpatialIndex.Role.TERRITORY && claim.key().purpose().equals("territory")
                    && claim.shape() instanceof citysim.SpatialIndex.Rect cell) {
                visibleChunks.computeIfAbsent(claim.key().city(), ignored -> new ArrayList<>()).add(new CityMapSnapshot.Point(cell.x() >> 4, cell.z() >> 4));
            }
        }
        for (var city : registry.cities()) {
            if (!city.isFounded()) continue;
            var chunks = visibleChunks.getOrDefault(city.id, List.of());
            if (chunks.isEmpty()) continue;
            var buildings = new ArrayList<CityMapSnapshot.Building>();
            // Counters describe the whole city, not just the visible window, and are computed once per city.
            int pending = city.land.pendingSync(city);
            int unlocated = city.land.unlocatedBuildings(city);
            for (var entry : city.harness().city.buildings) {
                if (entry.state == BuildingEntry.State.RUIN) continue;
                // Only real ledger positions: an existing anchor or a reserved site. A building
                // without either stays off the map and is counted in unlocatedBuildings instead.
                var anchor = city.land.mapBuilding(city, entry);
                if (anchor == null || !inside(anchor.getX() >> 4, anchor.getZ() >> 4, x, z, width, depth)) continue;
                buildings.add(CityMapSnapshot.located(city, entry, anchor));
            }
            var plots = city.land.displayPlots(city).entrySet().stream().filter(entry -> {
                var rect = entry.getValue();
                return rect.x() < ((long) x + width) * 16 && rect.maxX() >= (long) x * 16
                        && rect.z() < ((long) z + depth) * 16 && rect.maxZ() >= (long) z * 16;
            }).map(entry -> new CityMapSnapshot.Plot(entry.getKey(), entry.getValue().x(), entry.getValue().z(),
                    entry.getValue().width(), entry.getValue().depth())).toList();
            var h = head(city);
            var port = city.land.portSite();
            var berth = port == null ? null : new CityTrade.Port(new CityTrade.Site(port.entrance().getX(), port.entrance().getZ()), port.berth());
            rows.add(new Geometry(h.id(), h.nationId(), h.nationName(), h.capital(), h.hall(), h.missing(), h.pop(), h.beds(),
                    city.land.pendingSyncBeds(city), pending, unlocated, h.cycle(), chunks,
                    city.land.mapRoads(x, z, width, depth).stream().map(CityMapSnapshot.Point::at).toList(), List.copyOf(buildings), plots,
                    city.land.mapQuarry() == null ? null : CityMapSnapshot.Point.at(city.land.mapQuarry()), city.harness().city.quarryWork,
                    berth == null ? null : new PortDrawing(berth, city.land.portOperating(city))));
        }
        var war = registry.warView();
        var mapWar = new citysim.WarSimulation.View(war.relations(), war.armies().stream().filter(a -> a.order() != citysim.WarSimulation.Order.HOME).toList(), war.occupations(), List.of(),
                List.of(), war.officers(), war.sight());
        var journeys = new ArrayList<CityMapSnapshot.Expedition>();
        for (var city : registry.cities()) if (city.isFounded() && registry.nations().capital(city.nationId()) == city.id) {
            var journey = registry.nations().journey(city.nationId(), registry.worldCycle());
            if (journey != null) journeys.add(new CityMapSnapshot.Expedition(city.nationId(), journey));
        }
        var grid = registry.gridPlanning();
        var view = new citysim.SpatialIndex.Rect(x * 16, z * 16, width * 16, depth * 16);
        return new RenderState("live", List.copyOf(rows), mapWar, List.copyOf(journeys), registry.trade().voyages(registry.worldCycle()),
                true, registry.rules().unlimited(), "surface", grid.drawings(view), grid.streets(view), grid.developmentDrawings(view, 0));
    }

    private static boolean inside(int cx, int cz, int x, int z, int width, int depth) {
        return cx >= x && cz >= z && cx < (long) x + width && cz < (long) z + depth;
    }

    public static String geometryRevision(RenderState render) {
        var geometry = render.cities().stream().map(row -> new GeometryKey(row.id(), row.nationId(), row.hall(), row.missing(),
                row.chunks(), row.roads(), row.buildings(), row.plots(), row.quarrySite(), row.trade(),
                row.pendingBuildings(), row.unlocatedBuildings())).toList();
        try {
            var bytes = JSON.toJson(Map.of("cities", geometry, "war", render.war(), "expeditions", render.expeditions(), "voyages", render.voyages(), "streetBlocks", render.streetBlocks(),
                    "designRoads", render.designRoads(), "development", render.development()))
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }

    public static Page object(MinecraftServer server, String type, int id, int cityId, String tab, int page, String previous,
                              int x, int z) {
        if (page < 0 || page > 3125) throw new IllegalArgumentException("页码无效");
        var registry = CityRegistry.get(server);
        Object data;
        int total = 1;
        if (type.equals("world")) {
            data = switch (tab) {
                case "war" -> registry.warView();
                case "trade" -> registry.trade().voyages(registry.worldCycle());
                default -> registry.cities().stream().filter(CityData::isFounded).map(CityMapApi::head).toList();
            };
        } else if (type.equals("nation")) {
            var members = registry.cities().stream().filter(c -> c.isFounded() && c.nationId() == id).map(CityMapApi::head).toList();
            if (members.isEmpty()) throw new IllegalArgumentException("国家不存在");
            total = members.size();
            data = Map.of("id", id, "name", registry.nations().name(id), "cities", slice(members, page));
        } else if (type.equals("chunk")) {
            var owner = registry.owner(x >> 4, z >> 4);
            data = Map.of("x", x >> 4, "z", z >> 4, "owner", owner == null ? 0 : owner.id,
                    "loaded", server.getOverworld().getChunkManager().getWorldChunk(x >> 4, z >> 4) != null);
        } else {
            var city = registry.byId(type.equals("city") ? id : cityId);
            if (city == null || !city.isFounded()) throw new IllegalArgumentException("城市不存在");
            var ledger = city.harness().city;
            if (type.equals("building")) {
                var building = ledger.buildings.stream().filter(b -> b.id == id).findFirst().orElseThrow(() -> new IllegalArgumentException("建筑不存在"));
                var anchor = city.buildingAnchor(id);
                var pos = city.land.mapBuilding(city, building);
                var rect = city.land.displayPlot(building);
                // A null position means the ledger owns this building but no committed space exists yet.
                data = new BuildingDetail(id, building.kind.name(), building.level, building.bedCount, building.state.name(),
                        city.land.syncStatus(city, building), anchor == null ? null : anchor.getX(), anchor == null ? null : anchor.getZ(),
                        rect == null ? 0 : rect.width(),
                        rect == null ? 0 : rect.depth(), ledger.activeProject != null,
                        city.land.development.site(id) == null ? null : city.land.development.drawing(city.id, city.land.development.site(id)),
                        BuildingDefinitions.exists(building.kind) ? citysim.DevelopmentPolicy.hoursPerSquareMetre(building.kind, ledger.config) : null,
                        BuildingDefinitions.blueprint(building) == null && !city.land.mapPlots().containsKey(id),
                        pos != null);
            } else if (type.equals("city")) {
                switch (tab) {
                    case "needs" -> data = CityNeedsReport.read(ledger);
                    case "inventory" -> {
                        var stock = ledger.economy.stock;
                        total = stock.capacity();
                        data = inventory(ledger, page);
                    }
                    case "buildings" -> {
                        total = ledger.buildings.size();
                        data = slice(ledger.buildings, page).stream().map(b -> Map.of("id", b.id, "kind", b.kind.name(),
                                "state", b.state.name(), "bedCount", b.bedCount, "level", b.level, "busy", ledger.activeProject != null,
                                "sync", city.land.syncStatus(city, b),
                                "located", city.land.mapBuilding(city, b) != null)).toList();
                    }
                    case "industry" -> data = Map.of("production", ledger.economy.production(), "forest", ledger.forestAvailable,
                            "quarryWork", ledger.quarryWork, "wood", ledger.timber, "stone", ledger.stone, "economy", ledger.economy.status(ledger));
                    default -> {
                        var overview = new LinkedHashMap<String, Object>();
                        overview.put("city", head(city));
                        overview.put("population", ledger.population); overview.put("beds", ledger.totalBeds());
                        overview.put("pendingBeds", city.land.pendingSyncBeds(city)); overview.put("pendingBuildings", city.land.pendingSync(city));
                        overview.put("unlocatedBuildings", city.land.unlocatedBuildings(city));
                        overview.put("food", ledger.foodPoints); overview.put("wood", ledger.timber); overview.put("stone", ledger.stone);
                        overview.put("territory", city.land.chunkCount()); overview.put("cycle", ledger.cycleCount);
                        overview.put("siteStatus", CitySimTicker.siteStatus(server, city)); overview.put("portStatus", city.land.portStatus());
                        var active = ledger.activeProject;
                        overview.put("project", active == null ? null : new CityMapSnapshot.Project(active.kind.name(), active.paidHours,
                                active.requiredHours, active.paused, active.targetId, active.targetLevel));
                        overview.put("trade", registry.trade().view(city, registry.worldCycle()));
                        data = overview;
                    }
                }
            } else throw new IllegalArgumentException("未知的查看工具");
        }
        String revision = Long.toUnsignedString(registry.worldCycle()) + "-" + Integer.toUnsignedString(JSON.toJson(data).hashCode());
        return new Page(type, id, cityId, tab, page, 32, total, revision, revision.equals(previous), revision.equals(previous) ? null : data);
    }

    private static <T> List<T> slice(List<T> values, int page) {
        int start = Math.min(values.size(), page * 32);
        return List.copyOf(values.subList(start, Math.min(values.size(), start + 32)));
    }

    public static Map<String, Object> inventory(citysim.CityLedger ledger, int page) {
        if (page < 0 || page > 3125) throw new IllegalArgumentException("库存页码无效");
        var stock = ledger.economy.stock;
        var items = new ArrayList<Object>();
        for (int slot = page * 32; slot < Math.min(stock.capacity(), page * 32 + 32); slot++) {
            var item = stock.get(slot);
            if (item != null) items.add(Map.of("slot", slot, "item", item.item(), "count", item.count(), "max", item.max(), "custom", !item.data().isEmpty()));
        }
        var status = ledger.economy.status(ledger);
        return Map.of("used", stock.used(), "capacity", stock.capacity(), "items", items, "production", status.production(),
                "legacyFood", status.legacyFood(), "court", status.court(), "overflowBatches", status.overflowBatches(), "defense", status.defense());
    }
}
