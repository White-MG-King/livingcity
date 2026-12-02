package com.livingcity.offline;

import citysim.PauseLeases;
import citysim.PortTrade;
import citysim.SeaLanes;
import citysim.SeaLanes.Cell;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.minecraft.nbt.NbtIo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

public final class OfflineServer {
    private static final Gson JSON = new Gson();
    private static final int FAST = 18_000;
    private static final int MAX_REQUEST_BYTES = 3 * 1024 * 1024;
    private static final int PREPARED_PORT_PAIRS = 8;
    private static final Set<Integer> SPEEDS = Set.of(0, 1, 5, 10, 60, 1000, FAST);
    private final String expectedOrigin;
    private OfflineWorld world;
    private long terrainVersion;
    private long revision;
    private static final int PROTOCOL = 4, PAGE_SIZE = 32, MAX_WINDOWS = 4;
    private static final long WINDOW_LIFETIME = TimeUnit.SECONDS.toNanos(15);
    private static final Set<String> OBJECT_TYPES = Set.of("city", "nation", "building", "chunk", "world");
    private static final Set<String> OBJECT_TABS = Set.of("overview", "needs", "inventory", "industry",
            "population", "buildings", "war", "trade");
    private record Window(String session, String id) {
        String key() { return session + "/" + id; }
    }
    private final PauseLeases pauseLeases = new PauseLeases();
    private final Map<Window, Long> windows = new HashMap<>();
    private int speed;
    private int fraction;
    private boolean preparingSea;
    private final ExecutorService preparation = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "LivingCity offline navigation");
        worker.setDaemon(true);
        worker.setPriority(Thread.NORM_PRIORITY - 1);
        return worker;
    });

    private OfflineServer(int port) {
        expectedOrigin = "http://127.0.0.1:" + port;
    }

    public static void main(String[] args) throws IOException {
        Path page = Path.of(args[0]);
        int port = Integer.parseInt(args[1]);
        VanillaSeedSampler.prepare();
        OfflineServer offline = new OfflineServer(port);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 8);
        server.setExecutor(Executors.newFixedThreadPool(3));
        server.createContext("/", exchange -> {
            if ("GET".equals(exchange.getRequestMethod()) && "/".equals(exchange.getRequestURI().getPath())) {
                reply(exchange, 200, "text/html", Files.readAllBytes(page));
            } else replyJson(exchange, 404, Map.of("error", "找不到页面"));
        });
        server.createContext("/api/state", offline::state);
        server.createContext("/api/summary", offline::summary);
        server.createContext("/api/render", offline::render);
        server.createContext("/api/object", offline::object);
        server.createContext("/api/terrain", offline::terrain);
        server.createContext("/api/checkpoint", offline::checkpoint);
        server.createContext("/api/action", offline::action);
        var clock = Executors.newSingleThreadScheduledExecutor();
        clock.scheduleWithFixedDelay(offline::clock, 100, 100, TimeUnit.MILLISECONDS);
        server.start();
        System.out.println("LivingCity offline · " + offline.expectedOrigin + "/");
    }

    private synchronized void clock() {
        if (world == null) return;
        int active = activeWindows(System.nanoTime());
        if (speed == 0 || active > 0 || !world.hasCities()) {
            prepareSea();
            return;
        }
        fraction += speed;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(32);
        while (fraction >= 600 && System.nanoTime() < deadline) {
            step();
            fraction -= 600;
        }
        fraction %= 600; // Drop work beyond the time budget instead of accumulating a burst.
        if (deadline - System.nanoTime() >= TimeUnit.MILLISECONDS.toNanos(12)) prepareSea();
    }

    private void prepareSea() {
        if (preparingSea) return;
        var current = world;
        var berths = current.berths();
        if (!current.needsSeaPreparation(berths)) return;
        var snapshot = List.copyOf(current.samples.values());
        preparingSea = true;
        preparation.execute(() -> {
            try {
                var prepared = OfflineWorld.indexSea(snapshot);
                prepared.prepareComponents();
                prepareRoutes(prepared, berths);
                synchronized (this) {
                    if (world == current && current.samples.size() == snapshot.size() && current.berths().equals(berths)) {
                        current.usePreparedSea(prepared, berths);
                    }
                }
            } finally {
                synchronized (this) { preparingSea = false; }
            }
        });
    }

    private record PortPair(Cell first, Cell second, int distance) {}

    private static void prepareRoutes(SeaLanes sea, List<Cell> berths) {
        int limit = PortTrade.MAX_ROUTE_TILES;
        var pairs = new ArrayList<PortPair>();
        for (int i = 0; i < berths.size(); i++) {
            Cell first = berths.get(i);
            int component = sea.component(first);
            if (component == 0) continue;
            for (int j = i + 1; j < berths.size(); j++) {
                Cell second = berths.get(j);
                int distance = Math.abs(first.x() - second.x()) + Math.abs(first.z() - second.z());
                if (distance < limit && component == sea.component(second)) pairs.add(new PortPair(first, second, distance));
            }
        }
        pairs.sort(Comparator.comparingInt(PortPair::distance));
        for (int i = 0; i < Math.min(pairs.size(), PREPARED_PORT_PAIRS); i++) {
            var pair = pairs.get(i);
            sea.route(pair.first(), pair.second(), limit);
            sea.route(pair.second(), pair.first(), limit);
        }
    }

    private void step() {
        int before = world.samples.size();
        world.step();
        revision++;
        if (world.samples.size() != before) terrainVersion++;
    }

    private synchronized Object snapshot() {
        if (world == null) return Map.of("present", false, "tradeSupported", true);
        return Map.ofEntries(Map.entry("present", true), Map.entry("seed", Long.toString(world.seed)),
                Map.entry("terrainVersion", terrainVersion), Map.entry("cycles", world.cycle),
                Map.entry("speed", speed), Map.entry("cities", world.cities()), Map.entry("unlimited", world.unlimited),
                Map.entry("limit", world.limit), Map.entry("timedExpansion", world.timedExpansion),
                Map.entry("imported", world.imported), Map.entry("layer", world.layer == null ? "surface" : world.layer),
                Map.entry("tradeSupported", true), Map.entry("demo", world.demo), Map.entry("battleDemo", world.battleDemo),
                Map.entry("voyages", world.market.voyages(world.cycle)), Map.entry("war", world.war.view()));
    }

    private void state(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) { replyJson(exchange,405,Map.of("error","仅支持 GET")); return; }
        replyJson(exchange, 200, snapshot());
    }

    private void summary(HttpExchange exchange) throws IOException {
        read(exchange, parameters -> {
            synchronized (this) {
                long now = System.nanoTime();
                activeWindows(now);
                String session = parameters.get("session");
                if (session != null) session = uuid(session);
                String ids = parameters.getOrDefault("windows", "");
                if (!ids.isEmpty()) {
                    String[] requested = ids.split(",", -1);
                    if (session == null || requested.length > MAX_WINDOWS) throw new IllegalArgumentException("窗口参数无效");
                    var keys = new ArrayList<Window>(requested.length);
                    for (String id : requested) keys.add(new Window(session, uuid(id)));
                    for (Window key : keys) if (windows.containsKey(key)) acquireWindow(key, now);
                }
                return summaryState(now);
            }
        });
    }

    private Map<String, Object> summaryState(long now) {
        int active = activeWindows(now);
        var state = new LinkedHashMap<String, Object>();
        state.put("protocol", PROTOCOL);
        state.put("lightworld", true);
        state.put("present", world != null);
        state.put("tradeSupported", true);
        state.put("speed", speed);
        state.put("paused", speed == 0 || active > 0);
        state.put("windowPaused", active > 0);
        state.put("pauseLeases", active);
        if (world == null) return state;
        state.put("seed", Long.toString(world.seed));
        state.put("terrainVersion", terrainVersion);
        state.put("cycles", world.cycle);
        state.put("cities", world.heads());
        state.put("unlimited", world.unlimited);
        state.put("limit", world.limit);
        state.put("timedExpansion", world.timedExpansion);
        state.put("imported", world.imported);
        state.put("layer", world.layer == null ? "surface" : world.layer);
        state.put("demo", world.demo);
        state.put("battleDemo", world.battleDemo);
        return state;
    }

    private void render(HttpExchange exchange) throws IOException {
        read(exchange, parameters -> {
            int x = integer(parameters, "x", 0, -1_875_000, 1_875_000);
            int z = integer(parameters, "z", 0, -1_875_000, 1_875_000);
            int width = integer(parameters, "w", 1, 1, 4096);
            int depth = integer(parameters, "h", 1, 1, 4096);
            if (width * depth > 1_048_576 || (long) x + width > 1_875_000 || (long) z + depth > 1_875_000) {
                throw new IllegalArgumentException("视野区块过多或超出地图范围");
            }
            synchronized (this) {
                var geometry = world == null ? Map.of("cities", List.of()) : world.render(x, z, width, depth);
                String current = x + "/" + z + "/" + width + "/" + depth + "/" + geometryRevision(geometry);
                if (current.equals(parameters.get("rev"))) return Map.of("revision", current, "unchanged", true);
                return Map.of("revision", current, "unchanged", false, "state", geometry);
            }
        });
    }

    private static String geometryRevision(Object geometry) {
        try {
            byte[] contents = JSON.toJson(geometry).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(contents));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private void object(HttpExchange exchange) throws IOException {
        read(exchange, parameters -> {
            String type = parameters.getOrDefault("type", "world");
            String tab = parameters.getOrDefault("tab", "overview");
            if (!OBJECT_TYPES.contains(type) || !OBJECT_TABS.contains(tab)) throw new IllegalArgumentException("对象参数无效");
            int id = integer(parameters, "id", 0, 0, Integer.MAX_VALUE);
            int city = integer(parameters, "city", 0, 0, Integer.MAX_VALUE);
            int page = integer(parameters, "page", 0, 0, 1_000_000);
            int x = integer(parameters, "x", 0, -30_000_000, 30_000_000);
            int z = integer(parameters, "z", 0, -30_000_000, 30_000_000);
            String session = parameters.get("session"), windowId = parameters.get("window");
            if ((session == null) != (windowId == null)) throw new IllegalArgumentException("窗口参数无效");
            var window = session == null ? null : new Window(uuid(session), uuid(windowId));
            synchronized (this) {
                if (world == null) return null;
                String current = revision + "/o/" + type + "/" + id + "/" + city + "/" + tab + "/" + page + "/" + x + "/" + z;
                var result = new LinkedHashMap<String, Object>();
                result.put("type", type);
                result.put("id", id);
                result.put("city", city);
                result.put("tab", tab);
                result.put("page", page);
                result.put("pageSize", PAGE_SIZE);
                result.put("revision", current);
                boolean unchanged = current.equals(parameters.get("rev"));
                result.put("unchanged", unchanged);
                if (unchanged) {
                    result.put("total", world.objectTotal(type, id, city, tab));
                } else {
                    var payload = world.objectPage(type, id, city, tab, page, PAGE_SIZE, x, z);
                    if (payload == null) return null;
                    result.put("total", payload.total());
                    result.put("data", payload.data());
                }
                long now = System.nanoTime();
                activeWindows(now);
                if (window != null && !acquireWindow(window, now)) throw new IllegalArgumentException("详情窗口数量已达上限");
                return result;
            }
        });
    }

    private boolean acquireWindow(Window window, long now) {
        if (!windows.containsKey(window) && windows.keySet().stream()
                .filter(key -> key.session().equals(window.session())).count() >= MAX_WINDOWS) return false;
        if (!pauseLeases.acquire(window.session(), window.key(), now, WINDOW_LIFETIME)) return false;
        windows.put(window, now + WINDOW_LIFETIME);
        return true;
    }

    private int activeWindows(long now) {
        windows.values().removeIf(expires -> expires <= now);
        return pauseLeases.active(now);
    }

    private static String uuid(String text) {
        var parsed = UUID.fromString(text).toString();
        if (!parsed.equalsIgnoreCase(text)) throw new IllegalArgumentException("窗口标识无效");
        return parsed;
    }

    private interface Read { Object get(Map<String, String> parameters); }

    private static void read(HttpExchange exchange, Read request) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            replyJson(exchange, 405, Map.of("error", "仅支持 GET"));
            return;
        }
        try {
            String query = exchange.getRequestURI().getRawQuery();
            var parameters = new HashMap<String, String>();
            if (query != null) {
                if (query.length() > 4096) throw new IllegalArgumentException("查询参数过长");
                for (String item : query.split("&")) {
                    int split = item.indexOf('=');
                    if (split < 0) continue;
                    String key = URLDecoder.decode(item.substring(0, split), StandardCharsets.UTF_8);
                    String value = URLDecoder.decode(item.substring(split + 1), StandardCharsets.UTF_8);
                    parameters.put(key, value);
                }
            }
            Object result = request.get(parameters);
            replyJson(exchange, result == null ? 404 : 200, result == null ? Map.of("error", "对象不存在") : result);
        } catch (IllegalArgumentException error) {
            replyJson(exchange, 400, Map.of("error", error.getMessage() == null ? "参数无效" : error.getMessage()));
        }
    }

    private static int integer(Map<String, String> parameters, String key, int fallback, int minimum, int maximum) {
        String text = parameters.get(key);
        if (text == null) return fallback;
        int value = Integer.parseInt(text);
        if (value < minimum || value > maximum) throw new IllegalArgumentException(key + " 超出范围");
        return value;
    }

    private synchronized void terrain(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) { replyJson(exchange,405,Map.of("error","仅支持 GET")); return; }
        if (world == null) { replyJson(exchange,404,Map.of("error","请先扫描地图")); return; }
        replyJson(exchange, 200, Map.of("version", terrainVersion, "samples", world.displayed));
    }

    private void checkpoint(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) { replyJson(exchange,405,Map.of("error","仅支持 GET")); return; }
        net.minecraft.nbt.NbtCompound data;
        synchronized (this) { data = world == null ? null : OfflineCheckpoint.write(world); }
        if (data == null) { replyJson(exchange, 404, Map.of("error", "请先扫描地图")); return; }
        var buffer = new ByteArrayOutputStream();
        NbtIo.writeCompressed(data, buffer);
        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"livingcity-offline.dat\"");
        reply(exchange, 200, "application/octet-stream", buffer.toByteArray());
    }

    private void action(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod()) || !expectedOrigin.equals(exchange.getRequestHeaders().getFirst("Origin"))) {
            replyJson(exchange, 403, Map.of("error", "请从本机模拟地图操作"));
            return;
        }
        try {
            byte[] payload = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
            if (payload.length > MAX_REQUEST_BYTES) throw new IllegalArgumentException("请求过大");
            JsonObject body = JsonParser.parseString(new String(payload, StandardCharsets.UTF_8)).getAsJsonObject();
            replyJson(exchange, 200, actionResponse(body));
        } catch (IllegalArgumentException error) {
            replyJson(exchange, 400, Map.of("error", error.getMessage() == null ? "参数无效" : error.getMessage()));
        } catch (RuntimeException error) {
            replyJson(exchange, 400, Map.of("error", "请求参数无效"));
        }
    }

    private synchronized Object actionResponse(JsonObject body) {
        boolean light = body.has("protocol") && body.get("protocol").getAsInt() == PROTOCOL;
        apply(body);
        if (!body.get("action").getAsString().equals("window")) revision++;
        return light ? summaryState(System.nanoTime()) : snapshot();
    }

    private void apply(JsonObject body) {
        String action = body.get("action").getAsString();
        if (action.equals("window")) {
            if (!body.get("op").getAsString().equals("close")) throw new IllegalArgumentException("未知窗口操作");
            var window = new Window(uuid(body.get("session").getAsString()), uuid(body.get("id").getAsString()));
            if (windows.remove(window) != null) pauseLeases.release(window.session(), window.key());
            return;
        }
        if (action.equals("tradeDemo")) {
            world = OfflineWorld.tradeDemo();
            terrainVersion++;
            speed = fraction = 0;
            return;
        }
        if (action.equals("warDemo")) {
            world = OfflineWorld.warDemo();
            terrainVersion++;
            speed = fraction = 0;
            return;
        }
        if (action.equals("restore")) {
            world = OfflineCheckpoint.read(OfflineSave.readDat(body, "checkpoint", "离线模拟快照"));
            terrainVersion++;
            speed = fraction = 0;
            return;
        }
        if (action.equals("scan")) {
            String seed = body.get("seed").getAsString().strip();
            long value;
            try { value = Long.parseLong(seed); }
            catch (NumberFormatException error) { throw new IllegalArgumentException("种子需要是带符号的 64 位整数"); }
            int x = bound(body, "x", -1874968, 1874967);
            int z = bound(body, "z", -1874968, 1874967);
            int radius = bound(body, "radius", 2, 32);
            world = new OfflineWorld(value, x, z, radius);
            terrainVersion++;
            speed = fraction = 0;
            return;
        }
        if (action.equals("import")) {
            world = new OfflineWorld(OfflineSave.read(body), bound(body, "radius", 2, 32));
            terrainVersion++;
            speed = fraction = 0;
            return;
        }
        if (world == null) throw new IllegalArgumentException("请先扫描种子地图或导入存档");
        switch (action) {
            case "found" -> world.found(bound(body, "x", -1875000, 1875000), bound(body, "z", -1875000, 1875000));
            case "port" -> world.buildPort(new citysim.SeaLanes.Cell(
                    bound(body, "x", -7500000, 7500000), bound(body, "z", -7500000, 7500000)));
            case "building" -> {
                if(!world.buildingAction(bound(body,"city",1,Integer.MAX_VALUE),body.get("kind").getAsString(),
                        citysim.BuildingKind.valueOf(body.get("buildingKind").getAsString()),body.has("id")?bound(body,"id",1,Integer.MAX_VALUE):-1))
                    throw new IllegalArgumentException("已有工程进行中、建筑不存在或已到最高等级");
            }
            case "speed" -> {
                int next = bound(body, "speed", 0, FAST);
                if (!SPEEDS.contains(next)) throw new IllegalArgumentException("不支持该倍率");
                speed = next;
            }
            case "step" -> {
                if (speed != 0) throw new IllegalArgumentException("请先暂停模拟");
                if (!world.hasCities()) throw new IllegalArgumentException("请先建城");
                step();
            }
            case "war" -> {
                int a = bound(body, "a", 1, Integer.MAX_VALUE), b = bound(body, "b", 1, Integer.MAX_VALUE);
                var result = switch (body.get("kind").getAsString()) {
                    case "declare" -> world.war.declare(world, a, b, world.cycle);
                    case "truce" -> world.war.truce(world, a, b, world.cycle);
                    default -> throw new IllegalArgumentException("未知的战事操作");
                };
                if (!com.livingcity.data.WarSave.accepted(result)) {
                    throw new IllegalArgumentException(com.livingcity.data.WarSave.message(result));
                }
            }
            case "layer" -> {
                Integer layer = body.get("y").isJsonNull() ? null : bound(body, "y", VanillaSeedSampler.MIN_Y, VanillaSeedSampler.MAX_Y);
                world.changeLayer(layer);
                terrainVersion++;
            }
            case "rules" -> {
                world.limit = bound(body, "limit", 32, 512);
                world.unlimited = body.get("unlimited").getAsBoolean();
                if (body.has("timedExpansion")) world.timedExpansion = body.get("timedExpansion").getAsBoolean();
            }
            default -> throw new IllegalArgumentException("未知操作");
        }
    }

    private static int bound(JsonObject body, String key, int minimum, int maximum) {
        int value = Integer.parseInt(body.get(key).getAsString());
        if (value < minimum || value > maximum) throw new IllegalArgumentException(key + " 超出范围 " + minimum + "–" + maximum);
        return value;
    }

    private static void replyJson(HttpExchange exchange, int code, Object value) throws IOException {
        reply(exchange, code, "application/json", JSON.toJson(value).getBytes(StandardCharsets.UTF_8));
    }

    private static void reply(HttpExchange exchange, int code, String type, byte[] payload) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", type + "; charset=UTF-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(code, payload.length);
            exchange.getResponseBody().write(payload);
        }
    }
}
