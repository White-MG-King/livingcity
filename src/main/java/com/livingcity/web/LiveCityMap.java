package com.livingcity.web;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.livingcity.LivingCityMod;
import com.livingcity.data.CityData;
import com.livingcity.data.CityMapSnapshot;
import com.livingcity.data.CityMapApi;
import com.livingcity.data.CityRegistry;
import com.livingcity.data.CityRules.MapSettings;
import com.livingcity.sensor.CitySimTicker;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Loopback transport for the host's current integrated server, with no separate simulation. */
public final class LiveCityMap {
    private static final Gson JSON = new Gson();
    private static final long ACTIVE_FOR = Duration.ofSeconds(15).toNanos();
    private static final long SNAPSHOT_INTERVAL = Duration.ofMillis(750).toNanos();
    private static final int MAX_ACTION_BYTES = 512;
    private static final Pattern VIEW_QUERY = Pattern.compile("x=(-?[0-9]{1,7})&z=(-?[0-9]{1,7})&w=([0-9]{1,4})&h=([0-9]{1,4})&step=([0-9]{1,6})");
    private static final Pattern TILE_QUERY = Pattern.compile("x=(-?[0-9]{1,7})&z=(-?[0-9]{1,7})&step=([0-9]{1,6})&v=([0-9a-f-]{36})");
    private static final Pattern POINT_QUERY = Pattern.compile("x=(-?[0-9]{1,8})&z=(-?[0-9]{1,8})&step=([0-9]{1,6})");
    private static volatile LiveCityMap opened;

    private static final class HttpProblem extends RuntimeException {
        private final int code;

        HttpProblem(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private final MinecraftServer game;
    private final UUID host;
    private final BooleanSupplier gamePaused;
    private final HttpServer http;
    private final ExecutorService workers;
    private final String authority;
    private final String origin;
    private final String token = UUID.randomUUID().toString();
    private final byte[] page;
    private volatile long lastActivity;
    private final CityMapTerrain mapTerrain;
    private CityMapSnapshot.State snapshot;
    private long snapshotAt;
    private final Map<String, Long> webOwners = new java.util.HashMap<>();
    private final Map<String, Long> closedWindows = new java.util.HashMap<>();

    private LiveCityMap(MinecraftServer game, UUID host, BooleanSupplier gamePaused) throws IOException {
        this.game = game;
        this.host = host;
        this.gamePaused = gamePaused;
        mapTerrain = CityMapTerrain.get(game);
        try (var resource = LiveCityMap.class.getResourceAsStream("/livingcity-web/city-map.html")) {
            if (resource == null) throw new IOException("Missing bundled city map");
            page = resource.readAllBytes();
        }
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        authority = "127.0.0.1:" + http.getAddress().getPort();
        origin = "http://" + authority;
        workers = Executors.newFixedThreadPool(4, task -> {
            Thread worker = new Thread(task, "LivingCity map HTTP");
            worker.setDaemon(true);
            return worker;
        });
        http.setExecutor(workers);
        http.createContext("/", this::handle);
        http.start();
    }

    /** Must be called on the game server thread. */
    public static synchronized URI open(MinecraftServer server, UUID host, BooleanSupplier gamePaused) throws IOException {
        var player = server.getPlayerManager().getPlayer(host);
        if (player == null || !server.isHost(player.getGameProfile()) || server.isStopping()) {
            throw new IOException("Integrated host is unavailable");
        }
        if (opened != null && (opened.game != server || !opened.host.equals(host))) closeWorld(opened.game);
        if (opened == null) opened = new LiveCityMap(server, host, gamePaused);
        opened.lastActivity = System.nanoTime();
        return URI.create(opened.origin + "/#live=" + opened.token);
    }

    public static boolean browserActive(MinecraftServer server) {
        var session = opened;
        return session != null && session.game == server && System.nanoTime() - session.lastActivity < ACTIVE_FOR;
    }

    public static synchronized void closeWorld(MinecraftServer server) {
        var session = opened;
        if (session == null || session.game != server) return;
        opened = null;
        for (String owner : session.webOwners.keySet()) CityData.get(server).clock().pauses().releaseOwner(owner);
        session.http.stop(0);
        session.workers.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "no-store");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Referrer-Policy", "no-referrer");
            headers.set("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; "
                    + "style-src 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; "
                    + "base-uri 'none'; frame-ancestors 'none'; form-action 'none'");
            try {
                if (!authority.equals(exchange.getRequestHeaders().getFirst("Host"))) {
                    throw new HttpProblem(403, "请在本机打开游戏给出的地图地址。");
                }
                String path = exchange.getRequestURI().getPath();
                if (path.equals("/")) {
                    requireMethod(exchange, "GET");
                    reply(exchange, "text/html", 200, page);
                    return;
                }
                if (!("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    throw new HttpProblem(403, "请在游戏内重新打开世界地图。");
                }
                lastActivity = System.nanoTime();
                Object response;
                switch (path) {
                    case "/api/summary" -> {
                        requireMethod(exchange, "GET");
                        var fields = parameters(exchange);
                        response = onServer(() -> {
                            heartbeat(fields);
                            var summary = CityMapApi.summary(game, player(), gamePaused.getAsBoolean());
                            // The browser must be able to confirm its own windows really hold a
                            // pause before it presents a page as a frozen snapshot, so the count
                            // of tokens this session holds is reported alongside the world state.
                            return withHeldWindows(summary, fields.get("session"));
                        });
                    }
                    case "/api/render" -> {
                        requireMethod(exchange, "GET");
                        var fields = parameters(exchange);
                        int x = number(fields, "x", 0), z = number(fields, "z", 0);
                        int width = number(fields, "w", 1), depth = number(fields, "h", 1);
                        if (width < 1 || depth < 1 || width > 4096 || depth > 4096 || (long) width * depth > 1_048_576
                                || Math.abs((long) x) + width > TerrainAtlas.WORLD_LIMIT || Math.abs((long) z) + depth > TerrainAtlas.WORLD_LIMIT)
                            throw new HttpProblem(400, "地图对象范围过大，请放大后查看。");
                        response = onServer(() -> {
                            var geometry = CityMapApi.render(CityRegistry.get(game), x, z, width, depth);
                            String revision = x + ":" + z + ":" + width + ":" + depth + ":" + CityMapApi.geometryRevision(geometry);
                            return revision.equals(fields.get("rev")) ? Map.of("revision", revision, "unchanged", true)
                                    : Map.of("revision", revision, "unchanged", false, "state", geometry);
                        });
                    }
                    case "/api/object" -> {
                        requireMethod(exchange, "GET");
                        var fields = parameters(exchange);
                        response = onServer(() -> {
                            String type = fields.getOrDefault("type", "city");
                            // A detail page is presented as a frozen simulation snapshot, so the
                            // pause must be confirmed before any data is read. Holding after the
                            // read would return a sample taken while the simulation was still moving.
                            holdWindow(fields.get("session"), fields.get("window"));
                            if (type.equals("road") || type.equals("block")) {
                                long id = Long.parseLong(fields.getOrDefault("id", "0"));
                                return CityMapApi.planningObject(CityRegistry.get(game), type, id, fields.getOrDefault("rev", ""));
                            }
                            var detail = CityMapApi.object(game, fields.getOrDefault("type", "city"), number(fields, "id", 0),
                                    number(fields, "city", 0), fields.getOrDefault("tab", "overview"), number(fields, "page", 0),
                                    fields.getOrDefault("type", "city").equals("chunk") ? "" : fields.getOrDefault("rev", ""), number(fields, "x", 0), number(fields, "z", 0));
                            if (!detail.type().equals("chunk") || detail.unchanged()) return detail;
                            var combined = new java.util.LinkedHashMap<String, Object>();
                            combined.put("chunk", detail.data());
                            var land = mapTerrain.landView(number(fields, "x", 0) >> 4, number(fields, "z", 0) >> 4, 1, 1).cells().get(0);
                            combined.put("land", land);
                            String revision = detail.revision() + ":" + land.revision();
                            boolean unchanged = revision.equals(fields.get("rev"));
                            return new CityMapApi.Page(detail.type(), detail.id(), detail.city(), detail.tab(), detail.page(), detail.pageSize(), detail.total(),
                                    revision, unchanged, unchanged ? null : combined);
                        });
                    }
                    case "/api/state" -> {
                        requireMethod(exchange, "GET");
                        response = onServer(() -> state(false));
                    }
                    case "/api/map/status" -> {
                        requireMethod(exchange, "GET");
                        response = mapTerrain.status(0, 0);
                    }
                    case "/api/map/prep" -> {
                        requireMethod(exchange, "GET");
                        var fields = parameters(exchange);
                        int x = number(fields, "x", Integer.MIN_VALUE), z = number(fields, "z", Integer.MIN_VALUE);
                        boolean watch = fields.containsKey("x") && fields.containsKey("z");
                        response = onServer(() -> mapTerrain.prepDiag(x, z, watch));
                    }
                    case "/api/test/state" -> {
                        requireMethod(exchange, "GET");
                        response = onServer(mapTerrain::testState);
                    }
                    case "/api/map/batch" -> {
                        requireMethod(exchange, "GET");
                        response = mapTerrain.batchStatus();
                    }
                    case "/api/map/profile" -> {
                        requireMethod(exchange, "GET");
                        response = mapTerrain.diagnostics.snapshot();
                    }
                    case "/api/map/view" -> {
                        requireMethod(exchange, "GET");
                        response = terrainView(exchange.getRequestURI().getRawQuery());
                    }
                    case "/api/map/point" -> {
                        requireMethod(exchange, "GET");
                        var query = POINT_QUERY.matcher(query(exchange));
                        if (!query.matches()) throw new HttpProblem(400, "坐标无效。");
                        int x = Integer.parseInt(query.group(1)), z = Integer.parseInt(query.group(2));
                        if (Math.abs(x) >= TerrainAtlas.WORLD_LIMIT * 16 || Math.abs(z) >= TerrainAtlas.WORLD_LIMIT * 16) {
                            throw new HttpProblem(400, "坐标超出边界。");
                        }
                        response = mapTerrain.point(x, z, step(query.group(3)));
                    }
                    case "/api/map/land" -> {
                        requireMethod(exchange, "GET");
                        var fields = VIEW_QUERY.matcher(query(exchange));
                        if (!fields.matches()) throw new HttpProblem(400, "土地范围无效。");
                        int x = Integer.parseInt(fields.group(1)), z = Integer.parseInt(fields.group(2));
                        int width = Integer.parseInt(fields.group(3)), depth = Integer.parseInt(fields.group(4));
                        if (width < 1 || depth < 1 || width > 64 || depth > 64
                                || Math.abs((long) x) + width > TerrainAtlas.WORLD_LIMIT
                                || Math.abs((long) z) + depth > TerrainAtlas.WORLD_LIMIT) throw new HttpProblem(400, "土地范围超出边界。");
                        response = mapTerrain.landView(x, z, width, depth);
                    }
                    case "/api/map/debug" -> {
                        requireMethod(exchange, "GET");
                        var fields = parameters(exchange);
                        int x = number(fields, "x", 0), z = number(fields, "z", 0);
                        int width = number(fields, "w", 1), depth = number(fields, "h", 1);
                        if (width < 1 || depth < 1 || width > 64 || depth > 64 || Math.abs((long) x) + width > TerrainAtlas.WORLD_LIMIT
                                || Math.abs((long) z) + depth > TerrainAtlas.WORLD_LIMIT) throw new IllegalArgumentException("调试范围过大");
                        int planningCity = number(fields, "planningCity", 0);
                        boolean statusOnly = "1".equals(fields.get("statusOnly"));
                        response = onServer(() -> {
                            var registry = CityRegistry.get(game);
                            var grid = registry.gridPlanning();
                            Map<String, Object> payload = new java.util.LinkedHashMap<>();
                            var selected = registry.byId(planningCity);
                            if (planningCity > 0 && selected != null && selected.isFounded()) {
                                payload.put("planning", grid.status(planningCity));
                                payload.put("development", registry.developmentStatus(planningCity));
                                payload.put("planningGate", !CityData.get(game).clock().running() ? "城市时钟已暂停"
                                        : game.getTickTime() >= registry.rules().map().guardMs() ? "TPS 守卫正在暂缓规划" : "");
                            }
                            if (statusOnly) return payload;
                            var spaces = com.livingcity.data.CityMapDebug.spaces(registry, x, z, width, depth);
                            var roads = registry.roadNetwork().view(x, z, width, depth);
                            var viewport = new citysim.SpatialIndex.Rect(x * 16, z * 16, width * 16, depth * 16);
                            var streets = grid.streets(viewport);
                            var ends = new java.util.LinkedHashSet<>(roads.ends());
                            ends.addAll(grid.ends(viewport, streets));
                            payload.putAll(Map.of(
                                    "regions", mapTerrain.cachedRegions(x, z, width, depth), "roads", roads.roads(),
                                    "streets", streets, "blocks", grid.drawings(viewport),
                                    "ends", ends, "spaces", spaces.items(), "spacesTruncated", spaces.truncated()));
                            return payload;
                        });
                    }
                    case "/api/map/tile" -> {
                        requireMethod(exchange, "GET");
                        var query = TILE_QUERY.matcher(query(exchange));
                        if (!query.matches()) throw new HttpProblem(400, "瓦片坐标无效。");
                        var key = new TerrainAtlas.Key(Integer.parseInt(query.group(1)), Integer.parseInt(query.group(2)), step(query.group(3)));
                        byte[] png = mapTerrain.png(key, query.group(4));
                        if (png == null) throw new HttpProblem(404, "瓦片正在更新。");
                        exchange.getResponseHeaders().set("Content-Type", "image/png");
                        exchange.sendResponseHeaders(200, png.length);
                        try (var timing = mapTerrain.diagnostics.measure(MapDiagnostics.Stage.HTTP, png.length)) {
                            exchange.getResponseBody().write(png);
                        }
                        return;
                    }
                    case "/api/action" -> {
                        requireMethod(exchange, "POST");
                        if (!origin.equals(exchange.getRequestHeaders().getFirst("Origin"))) {
                            throw new HttpProblem(403, "请从当前实时地图操作。");
                        }
                        JsonObject command = readCommand(exchange);
                        response = onServer(() -> action(command));
                    }
                    default -> throw new HttpProblem(404, "找不到页面。");
                }
                replyJson(exchange, 200, response);
            } catch (HttpProblem error) {
                replyJson(exchange, error.code, Map.of("error", error.getMessage()));
            } catch (IllegalArgumentException invalid) {
                replyJson(exchange, 400, Map.of("error", invalid.getMessage() == null ? "参数无效" : invalid.getMessage()));
            }
        }
    }

    private static void requireMethod(HttpExchange exchange, String method) {
        if (!method.equals(exchange.getRequestMethod())) throw new HttpProblem(405, "请求方式不受支持。");
    }

    private static String query(HttpExchange exchange) {
        String raw = exchange.getRequestURI().getRawQuery();
        return raw == null ? "" : raw;
    }

    private static int step(String value) {
        int step = Integer.parseInt(value);
        if (step < 1 || step > TerrainAtlas.MAX_STEP || Integer.bitCount(step) != 1) {
            throw new HttpProblem(400, "地图采样精度无效。");
        }
        return step;
    }

    private CityMapTerrain.View terrainView(String query) {
        var fields = VIEW_QUERY.matcher(query == null ? "" : query);
        if (!fields.matches()) throw new HttpProblem(400, "地图范围无效。");
        int x = Integer.parseInt(fields.group(1)), z = Integer.parseInt(fields.group(2));
        int width = Integer.parseInt(fields.group(3)), height = Integer.parseInt(fields.group(4));
        int step = step(fields.group(5));
        if (width < 1 || width > 1024 || height < 1 || height > 1024 || (long) width * height > 16384
                || Math.abs(x) > TerrainAtlas.WORLD_LIMIT || Math.abs(z) > TerrainAtlas.WORLD_LIMIT) {
            throw new HttpProblem(400, "地图范围超出边界。");
        }
        return mapTerrain.view(x, z, width, height, step);
    }

    private static JsonObject readCommand(HttpExchange exchange) throws IOException {
        byte[] payload = exchange.getRequestBody().readNBytes(MAX_ACTION_BYTES + 1);
        if (payload.length > MAX_ACTION_BYTES) throw new HttpProblem(413, "请求太长。");
        try {
            return JsonParser.parseString(new String(payload, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (RuntimeException invalid) {
            throw new HttpProblem(400, "命令格式无效。");
        }
    }

    private ServerPlayerEntity player() {
        var player = game.getPlayerManager().getPlayer(host);
        if (player == null) throw new HttpProblem(503, "当前存档已关闭。");
        return player;
    }

    private CityMapSnapshot.State state(boolean refresh) {
        var player = player();
        long now = System.nanoTime();
        boolean paused = gamePaused.getAsBoolean();
        if (refresh || snapshot == null || now - snapshotAt >= SNAPSHOT_INTERVAL || snapshot.gamePaused() != paused) {
            snapshot = CityMapSnapshot.capture(game, player, paused);
            snapshotAt = now;
        }
        return snapshot;
    }

    private Object action(JsonObject command) {
        if (!CityMapSnapshot.canControl(game, player())) throw new HttpProblem(403, "只有房主或管理员可以修改模拟状态。");
        String action;
        int speed = 0;
        try {
            action = command.get("action").getAsString();
            if (action.equals("speed")) speed = Integer.parseInt(command.get("speed").getAsString());
        } catch (RuntimeException invalid) {
            throw new HttpProblem(400, "时钟命令无效。");
        }
        // A paused game cannot tick, but the player may still choose the speed they want to
        // resume with. Only actions that would advance or mutate the world are refused.
        if (gamePaused.getAsBoolean() && !action.equals("window") && !action.equals("speed")) {
            throw new HttpProblem(409, "Minecraft 已在菜单中暂停。请返回游戏后再推进时钟。");
        }
        CityData root = CityData.get(game);
        switch (action) {
            case "window" -> {
                String owner = owner(command.get("session").getAsString());
                String key = owner + ":" + identifier(command.get("id").getAsString());
                CityData.get(game).clock().pauses().release(owner, key);
                closedWindows.put(key, System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
                if (closedWindows.size() > 256) closedWindows.remove(closedWindows.keySet().iterator().next());
            }
            case "building" -> {
                var registry=CityRegistry.get(game);var city=registry.byId(integer(command,"city"));
                if(city==null||!city.isFounded())throw new HttpProblem(400,"城市不存在");
                String kind=command.get("kind").getAsString();int id=command.has("id")?integer(command,"id"):-1;
                boolean ok=kind.equals("demolish")?city.land.queueDemolition(game.getOverworld(),city,id)
                        :city.harness().city.requestBuilding(citysim.BuildingKind.valueOf(command.get("buildingKind").getAsString()),kind.equals("upgrade")?id:-1);
                if(!ok)throw new HttpProblem(409,"已有工程进行中、建筑不存在或已到最高等级");
                city.markDirty();
            }
            case "cancelDevelopment" -> {
                var registry = CityRegistry.get(game);
                if (!registry.cancelDevelopment(integer(command, "city"), integer(command, "id"), game.getOverworld().getTime()))
                    throw new HttpProblem(409, "只有尚未开始实体施工的预约可以取消");
            }
            case "developmentPolicy" -> CityRegistry.get(game).configureDevelopment(integer(command, "city"),
                    citysim.DevelopmentPolicy.valueOf(command.get("policy").getAsString()));
            case "roadPlan", "roadCancel", "roadUpgrade", "roadTrait", "roadTestMode" -> {
                var registry = CityRegistry.get(game);
                var city = registry.byId(integer(command, "city"));
                if (city == null || !city.isFounded()) throw new HttpProblem(400, "城市不存在");
                var planning = registry.gridPlanning();
                var world = game.getOverworld();
                if (action.equals("roadTestMode")) {
                    planning.setTestMode(city.id, command.get("enabled").getAsBoolean());
                    break;
                }
                if (action.equals("roadTrait")) {
                    planning.configure(city.id, new citysim.RoadGrid.Trait(
                            citysim.RoadGrid.Style.valueOf(command.get("style").getAsString()), integer(command, "spacing"),
                            integer(command, "regularity"), integer(command, "enclosure"), integer(command, "mainRatio"),
                            integer(command, "reserveBias"), integer(command, "compactness"), integer(command, "terrainAdaptation"),
                            integer(command, "expansionReserve")));
                    break;
                }
                com.livingcity.data.CityRoadNetwork.Result result;
                if (action.equals("roadPlan")) result = planning.plan(world, city, CityMapTerrain.workDeadline(game, 4));
                else {
                    long id = command.get("segment").getAsLong();
                    if (action.equals("roadUpgrade")) result = planning.upgrade(city.id, id,
                            citysim.RoadGrid.Level.valueOf(command.get("level").getAsString()));
                    else {
                        result = planning.cancel(world, city.id, id);
                        if (!result.accepted()) result = registry.roadNetwork().cancel(city.id, id);
                    }
                }
                if (!result.accepted()) throw new HttpProblem(409, result.reason());
            }
            case "surveySettings" -> {
                try {
                    var registry = CityRegistry.get(game);
                    registry.rules().setSurvey(new com.livingcity.data.CityRules.SurveySettings(command.get("enabled").getAsBoolean(),
                            integer(command, "slots"), integer(command, "workers")));
                    registry.markDirty();
                } catch (RuntimeException invalid) { throw new HttpProblem(400, "现场并发和初筛线程须为 1～4。"); }
            }
            case "mapSettings" -> {
                try {
                    var settings = new MapSettings(integer(command, "border"), integer(command, "radius"), integer(command, "workers"),
                            integer(command, "seedWorkers"), integer(command, "budgetMs"), integer(command, "guardMs"));
                    var registry = CityRegistry.get(game);
                    registry.rules().setMap(settings);
                    registry.markDirty();
                    mapTerrain.configure(settings);
                } catch (RuntimeException invalid) {
                    throw new HttpProblem(400, "地图设置超出范围，种子线程须小于或等于地图总线程。");
                }
            }
            case "landSettings" -> {
                try {
                    var value = new citysim.LandSuitability.Settings(command.get("maxWaterFraction").getAsDouble(),
                            integer(command, "maxHeightAboveSea"), command.get("maxGrade").getAsDouble(),
                            command.get("maxRoughness").getAsDouble(), command.get("maxLocalRelief").getAsDouble(),
                            integer(command, "maxEdgeDifference"), command.get("minCompleteness").getAsDouble());
                    if (value.maxHeightAboveSea() > 1024 || value.maxGrade() > 16 || value.maxRoughness() > 128
                            || value.maxLocalRelief() > 128 || value.maxEdgeDifference() > 128) throw new IllegalArgumentException();
                    var registry = CityRegistry.get(game);
                    registry.rules().setLand(value);
                    registry.markDirty();
                } catch (RuntimeException invalid) { throw new HttpProblem(400, "土地筛选阈值超出范围。"); }
            }
            case "mapImport" -> {
                if (!mapTerrain.startImport(player().getChunkPos())) throw new HttpProblem(409, "旧档补绘正在进行。");
            }
            case "mapCancel" -> mapTerrain.cancelImport();
            case "mapBatch" -> applyMapBatch(command);
            case "speed" -> {
                if (!CitySimTicker.setSpeed(root, speed)) throw new HttpProblem(400, "请选择 0、1、5、10、60、100 或 1000 倍速。");
            }
            case "step" -> {
                if (!root.clock().requestStep()) throw new HttpProblem(409, "请先暂停城市时钟并等上一次单步完成。");
            }
            case "war" -> {
                int a, b;
                String kind;
                try {
                    a = Integer.parseInt(command.get("a").getAsString());
                    b = Integer.parseInt(command.get("b").getAsString());
                    kind = command.get("kind").getAsString();
                } catch (RuntimeException invalid) {
                    throw new HttpProblem(400, "国家编号无效。");
                }
                if (!kind.equals("declare") && !kind.equals("truce")) throw new HttpProblem(400, "未知的战事操作。");
                var result = com.livingcity.data.CityRegistry.get(game).warAction(kind.equals("declare"), a, b);
                if (!com.livingcity.data.WarSave.accepted(result)) {
                    throw new HttpProblem(409, com.livingcity.data.WarSave.message(result));
                }
            }
            default -> throw new HttpProblem(400, "未知的实时地图操作。");
        }
        return command.has("protocol") && command.get("protocol").getAsInt() == 4
                ? CityMapApi.summary(game, player(), gamePaused.getAsBoolean()) : state(true);
    }

    private static Map<String, String> parameters(HttpExchange exchange) {
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null) return Map.of();
        if (raw.length() > 2048) throw new IllegalArgumentException("查询参数过长");
        var fields = new java.util.HashMap<String, String>();
        for (String field : raw.split("&")) {
            String[] pair = field.split("=", 2);
            if (pair.length == 2) fields.put(pair[0], java.net.URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        if (fields.size() > 16) throw new IllegalArgumentException("查询参数过多");
        return fields;
    }
    private static int number(Map<String, String> fields, String name, int fallback) { return Integer.parseInt(fields.getOrDefault(name, Integer.toString(fallback))); }
    private static String identifier(String id) {
        if (id == null || !id.matches("[a-zA-Z0-9-]{1,40}")) throw new IllegalArgumentException("查看窗口标识无效");
        return id;
    }
    private static String owner(String session) { return "web-" + identifier(session); }

    /**
     * Acquires this window's pause token and confirms the simulation is actually held.
     *
     * <p>A detail page is presented as a frozen snapshot, so the caller must not read any data
     * until this returns. The pause is refused with a distinct status when it cannot be confirmed,
     * which lets the browser tell "bad request" apart from "not paused yet" and retry.
     *
     * @throws HttpProblem 409 when the token cannot be held, so no unfrozen data is ever returned
     */
    private void holdWindow(String session, String window) {
        String owner = owner(session), key = owner + ":" + identifier(window);
        long now = System.nanoTime();
        closedWindows.values().removeIf(expiry -> expiry <= now);
        if (closedWindows.containsKey(key)) {
            throw new HttpProblem(409, "该查看窗口已关闭。");
        }
        webOwners.values().removeIf(expiry -> expiry <= now);
        if (webOwners.size() >= 64 && !webOwners.containsKey(owner)) throw new HttpProblem(409, "查看会话达到上限。");
        webOwners.put(owner, now + TimeUnit.SECONDS.toNanos(15));
        var leases = CityData.get(game).clock().pauses();
        if (!leases.contains(owner, key, now) && leases.owned(owner, now) >= 4) {
            throw new HttpProblem(409, "每个页面最多四个查看窗口。");
        }
        if (!leases.acquire(owner, key, now, TimeUnit.SECONDS.toNanos(15))) {
            throw new HttpProblem(409, "查看窗口达到上限。");
        }
        // Never present data as a frozen snapshot unless this window's own token is really held.
        if (!leases.contains(owner, key, now)) {
            throw new HttpProblem(409, "模拟尚未暂停，请重试。");
        }
    }
    /**
     * Adds this session's held-window count to a summary without changing the record's shape, so
     * existing summary consumers keep working while the browser gains a pause confirmation signal.
     */
    private Map<String, Object> withHeldWindows(CityMapApi.Summary summary, String session) {
        int held = 0;
        if (session != null && session.matches("[a-zA-Z0-9-]{1,40}")) {
            held = CityData.get(game).clock().pauses().owned(owner(session), System.nanoTime());
        }
        var merged = new java.util.LinkedHashMap<String, Object>();
        var json = new com.google.gson.Gson().toJsonTree(summary).getAsJsonObject();
        for (var entry : json.entrySet()) merged.put(entry.getKey(), entry.getValue());
        merged.put("heldWindows", held);
        return merged;
    }

    private void heartbeat(Map<String, String> fields) {
        String windows = fields.getOrDefault("windows", "");
        if (windows.isEmpty()) return;
        var ids = windows.split(",");
        if (ids.length > 4) throw new IllegalArgumentException("每个页面最多四个查看窗口");
        String owner = owner(fields.get("session"));
        long now = System.nanoTime();
        for (String id : ids) CityData.get(game).clock().pauses().renew(owner, owner + ":" + identifier(id), now, TimeUnit.SECONDS.toNanos(15));
        webOwners.computeIfPresent(owner, (ignored, expiry) -> now + TimeUnit.SECONDS.toNanos(15));
    }

    private void applyMapBatch(JsonObject command) {
        String operation;
        try {
            operation = command.get("op").getAsString();
        } catch (RuntimeException invalid) {
            throw new HttpProblem(400, "批量操作无效。");
        }
        if (operation.equals("start")) {
            boolean started;
            try {
                var kinds = java.util.EnumSet.noneOf(citysim.MapBatch.Kind.class);
                for (var kind : command.getAsJsonArray("kinds")) {
                    kinds.add(citysim.MapBatch.Kind.valueOf(kind.getAsString().toUpperCase(java.util.Locale.ROOT)));
                }
                var preset = citysim.MapBatch.Preset.valueOf(command.get("preset").getAsString().toUpperCase(java.util.Locale.ROOT));
                started = mapTerrain.startBatch(command.get("scope").getAsString(),
                        command.has("x") ? integer(command, "x") : 0, command.has("z") ? integer(command, "z") : 0,
                        command.has("width") ? integer(command, "width") : 0, command.has("depth") ? integer(command, "depth") : 0,
                        command.has("radius") ? integer(command, "radius") : 0, kinds, preset,
                        command.has("pauseClock") && command.get("pauseClock").getAsBoolean());
            } catch (RuntimeException invalid) {
                throw new HttpProblem(400, "批量范围、处理内容或性能档位无效。");
            }
            if (!started) throw new HttpProblem(409, "已有地图批量作业。");
            return;
        }
        if (!operation.equals("pause") && !operation.equals("resume") && !operation.equals("cancel")) {
            throw new HttpProblem(400, "批量操作无效。");
        }
        if (!mapTerrain.controlBatch(operation)) throw new HttpProblem(409, "当前地图批量作业不接受此操作。");
    }

    private static int integer(JsonObject body, String field) {
        return Integer.parseInt(body.get(field).getAsString());
    }

    private <T> T onServer(Callable<T> operation) {
        if (!game.isRunning() || game.isStopping()) throw new HttpProblem(503, "当前存档正在关闭。");
        FutureTask<T> task = new FutureTask<>(operation);
        game.execute(task);
        try {
            return task.get(2, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            task.cancel(false);
            throw new HttpProblem(503, "游戏暂时未响应，地图将重新连接。");
        } catch (InterruptedException stopping) {
            task.cancel(false);
            Thread.currentThread().interrupt();
            throw new HttpProblem(503, "实时地图正在关闭。");
        } catch (ExecutionException error) {
            if (error.getCause() instanceof HttpProblem known) throw known;
            LivingCityMod.LOGGER.warn("Could not read the live city map", error.getCause());
            throw new HttpProblem(500, "读取当前存档时发生错误。");
        }
    }

    private void replyJson(HttpExchange exchange, int code, Object data) throws IOException {
        byte[] bytes = JSON.toJson(data).getBytes(StandardCharsets.UTF_8);
        try (var timing = mapTerrain.diagnostics.measure(MapDiagnostics.Stage.HTTP, bytes.length)) {
            reply(exchange, "application/json", code, bytes);
        }
    }

    private static void reply(HttpExchange exchange, String type, int code, byte[] data) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type + "; charset=UTF-8");
        exchange.sendResponseHeaders(code, data.length);
        exchange.getResponseBody().write(data);
    }
}
