package com.livingcity.data;

import citysim.RoadCrossSection;
import citysim.RoadGrid;
import citysim.RoadNetwork;
import citysim.RoadNetwork.Node;
import citysim.RoadNetwork.Point;
import citysim.RoadNetwork.Segment;
import citysim.RoadPaving;
import citysim.SpatialIndex;
import com.livingcity.stage.CityBlueprint;
import com.livingcity.stage.RoadPalette;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.WorldChunk;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Server-thread materialisation of logically delivered grid roads. It owns no
 * planning decisions: columns come from the core cross-section and the road
 * graph, while chunk tickets and world-write budgets are shared with buildings.
 */
public final class CityRoadWorks {
    private static final int MAX_ADJUST = 3;
    private static final int MAX_COLUMNS = 8192;
    private static final int BLOCKED_RETRY = 200;
    private static final int CONNECTOR_SCAN = 60;
    private static final int MAX_CONNECTORS_PER_TICK = 4;

    private static final class Work {
        final long segment;
        int cursor;
        String layout = "";
        List<RoadPaving.Column> columns = List.of();
        Set<Long> chunks = Set.of();
        String blocked;
        long retryAt;
        boolean builtJunction;
        Work(long segment) { this.segment = segment; }
    }

    private static final class JunctionWork {
        final long node;
        final String signature;
        int cursor;
        List<RoadPaving.Column> columns;
        Set<Long> chunks;
        JunctionWork(long node, String signature, List<RoadPaving.Column> columns, Set<Long> chunks) {
            this.node = node; this.signature = signature; this.columns = columns; this.chunks = chunks;
        }
    }

    private static final class Cursor {
        int at, writes;
    }

    private record Place(int writes, String failure) {}

    private final CityRegistry registry;
    private final Map<Long, Work> works = new LinkedHashMap<>();
    private final Map<Long, JunctionWork> junctions = new LinkedHashMap<>();
    private final Map<Long, String> builtJunctions = new HashMap<>();
    private final Map<Integer, Set<Integer>> connectedSites = new HashMap<>();
    private final Map<Integer, Long> connectorScanAt = new HashMap<>();
    private final Map<Integer, Long> settleAt = new HashMap<>();
    private final Map<Integer, LinkedHashSet<Integer>> pendingConnectors = new HashMap<>();
    private final Map<Integer, String> status = new HashMap<>();

    CityRoadWorks(CityRegistry registry) { this.registry = registry; }

    private RoadNetwork graph() { return registry.roadNetwork().graph(); }

    // ================= planning and payment hooks =================

    /** Called when a grid section is accepted. The order is idempotent by segment id. */
    public boolean register(CityData city, Segment segment) {
        if (city == null || !city.isFounded() || segment == null || segment.legacy()
                || segment.state() != RoadNetwork.State.PLANNED) return false;
        int length = length(segment);
        return city.harness().city.requestRoad(segment.id(), 0,
                RoadGrid.buildHours(segment.spec(), length),
                RoadGrid.buildTimber(segment.spec(), length),
                RoadGrid.buildStone(segment.spec(), length));
    }

    /** Re-prices a still-planned section after a same-corridor upgrade; paid hours are kept. */
    public void reprice(CityData city, Segment segment) {
        if (city == null || segment == null) return;
        int length = length(segment);
        city.harness().city.repriceRoad(segment.id(), RoadGrid.buildHours(segment.spec(), length),
                RoadGrid.buildTimber(segment.spec(), length), RoadGrid.buildStone(segment.spec(), length));
    }

    /** Queues a same-corridor upgrade. Geometry changes only after the order is paid. */
    public boolean requestUpgrade(CityData city, Segment segment, RoadGrid.Level target) {
        if (city == null || segment == null || segment.state() != RoadNetwork.State.DELIVERED
                || segment.legacy()) return false;
        var next = RoadGrid.upgraded(segment.spec(), target);
        if (next == null || next.level() <= segment.spec().level()) return false;
        var order = city.harness().city.roadOrder(segment.id());
        if (order != null && (!order.delivered || order.targetLevel >= next.level())) return false;
        int length = length(segment);
        return city.harness().city.requestRoad(segment.id(), next.level(),
                RoadGrid.upgradeHours(segment.spec(), next, length),
                RoadGrid.upgradeTimber(segment.spec(), next, length),
                RoadGrid.upgradeStone(segment.spec(), next, length));
    }

    public boolean canUpgrade(long id) {
        var segment = graph().segment(id);
        if (segment == null || segment.legacy() || segment.state() == RoadNetwork.State.CANCELLED) return false;
        return RoadGrid.upgraded(segment.spec(), nextLevel(segment.spec())) != null;
    }

    private static RoadGrid.Level nextLevel(RoadNetwork.Spec spec) {
        int at = Math.max(0, Math.min(RoadGrid.Level.values().length - 2, spec.level() - 1));
        return RoadGrid.Level.values()[at + 1];
    }

    /** Cancels unpaid bookkeeping and any partial work. Built pavement is never released here. */
    public void cancel(CityData city, long segment) {
        works.remove(segment);
        if (city != null) city.harness().city.cancelRoad(segment);
    }

    public void cancel(ServerWorld world, CityData city, long segment) {
        cancel(city, segment);
        if (world != null && city != null) registry.construction().releaseHold(world, holdName(city.id));
    }

    public boolean builtOrStarted(CityData city, long segment) {
        var edge = graph().segment(segment);
        if (edge == null) return false;
        if (edge.sync() == RoadNetwork.Sync.BUILT) return true;
        var work = works.get(segment);
        return work != null && (work.cursor > 0 || work.builtJunction);
    }

    public boolean hasWork(CityData city) {
        if (city == null || !city.isFounded()) return false;
        for (long id : registry.gridPlanning().roadIds(city.id)) {
            var edge = graph().segment(id);
            if (edge != null && edge.state() == RoadNetwork.State.DELIVERED
                    && edge.sync() != RoadNetwork.Sync.BUILT) return true;
        }
        return false;
    }

    // ================= status for map details =================

    public String phase(CityData city, Segment segment) {
        if (segment == null || segment.state() == RoadNetwork.State.CANCELLED) return "CANCELLED";
        var order = city == null ? null : city.harness().city.roadOrder(segment.id());
        if (segment.state() == RoadNetwork.State.PLANNED) {
            if (order == null) return "PLANNED";
            if (order.targetLevel > 0) return "PLANNED";
            return order.paidHours > 0 ? "FUNDING" : "PLANNED";
        }
        if (order != null && order.targetLevel > 0) {
            if (!order.delivered) return "UPGRADING";
            if (segment.spec().level() < order.targetLevel) return "UPGRADING";
        }
        if (segment.sync() == RoadNetwork.Sync.BUILT) return "BUILT";
        var work = works.get(segment.id());
        if (work != null && work.blocked != null) return "BLOCKED";
        if (work != null && work.cursor > 0) return "BUILDING";
        return "AWAITING_CONSTRUCTION";
    }

    public int progress(CityData city, Segment segment) {
        if (segment == null) return 0;
        if (segment.sync() == RoadNetwork.Sync.BUILT) return 100;
        var work = works.get(segment.id());
        if (work == null || work.columns.isEmpty()) return 0;
        return Math.min(99, (int) Math.round(work.cursor * 100.0 / work.columns.size()));
    }

    public String blocked(long segment) {
        var work = works.get(segment);
        return work == null ? "" : work.blocked == null ? "" : work.blocked;
    }

    public String status(int city) { return status.getOrDefault(city, ""); }

    // ================= main tick =================

    public void tick(ServerWorld world, CityData city, int budget, long deadline) {
        if (city == null || !city.isFounded() || budget <= 0) return;
        long now = world.getTime();
        if (now >= settleAt.getOrDefault(city.id, 0L)) {
            settle(city);
            settleAt.put(city.id, now + 5);
        }
        tickConnectors(world, city, budget, deadline, now);
        Work work = select(city, now);
        if (work == null) {
            registry.construction().releaseHold(world, holdName(city.id));
            if (status.get(city.id) == null) status.put(city.id, "等待道路逻辑交付");
            return;
        }
        var segment = graph().segment(work.segment);
        if (segment == null) { works.remove(work.segment); return; }
        if (!layout(segment, work)) {
            block(world, city, work, now, "道路几何超出工程上限");
            return;
        }
        if (!junctionReady(world, city, work, segment, budget, deadline, now)) return;
        if (!registry.construction().holdChunks(world, holdName(city.id), work.chunks)) {
            status.put(city.id, "道路施工暂停：等待相关区块加载");
            return;
        }
        Cursor cursor = new Cursor();
        cursor.at = work.cursor;
        String failure = placeColumns(world, city, work.columns, cursor, budget, deadline,
                segment.points().get(0).y(), RoadPalette.forSpec(segment.spec()));
        work.cursor = cursor.at;
        if (cursor.writes > 0) city.markDirty();
        if (failure != null) {
            block(world, city, work, now, failure);
            return;
        }
        status.put(city.id, work.cursor >= work.columns.size() ? "道路实体验收" : "铺设路面");
        if (work.cursor < work.columns.size()) return;
        graph().markBuilt(city.id, work.segment);
        works.remove(work.segment);
        com.livingcity.web.CityMapTerrain.observeConstruction(world, List.copyOf(work.chunks));
        registry.construction().releaseHold(world, holdName(city.id));
        queueConnectors(city, segment);
        connectPending(world, city, Math.max(1, budget - cursor.writes), deadline, now);
        city.markDirty();
    }

    private String holdName(int city) { return "road/" + city; }

    private Work select(CityData city, long now) {
        Work best = null;
        int bestPriority = -1;
        var frontage = new HashSet<Long>();
        for (var site : city.land.development.sites()) frontage.add(site.street());
        for (long id : registry.gridPlanning().roadIds(city.id)) {
            var segment = graph().segment(id);
            if (segment == null || segment.state() != RoadNetwork.State.DELIVERED
                    || segment.sync() == RoadNetwork.Sync.BUILT) continue;
            var work = works.computeIfAbsent(id, Work::new);
            if (work.blocked != null && now < work.retryAt) continue;
            if (work.blocked != null) work.blocked = null;
            int priority = priority(segment, frontage);
            if (priority > bestPriority || priority == bestPriority && (best == null || id < best.segment)) {
                best = work;
                bestPriority = priority;
            }
        }
        return best;
    }

    private int priority(Segment segment, Set<Long> frontage) {
        if (frontage.contains(segment.id())) return 3;
        for (long end : new long[]{segment.from(), segment.to()}) {
            Node node = graph().node(end);
            if (node == null) continue;
            for (Segment peer : graph().atNode(end)) {
                if (peer.id() != segment.id() && peer.sync() == RoadNetwork.Sync.BUILT) return 2;
            }
        }
        return 1;
    }

    private void block(ServerWorld world, CityData city, Work work, long now, String reason) {
        work.blocked = reason;
        work.retryAt = now + BLOCKED_RETRY;
        status.put(city.id, reason);
        registry.construction().releaseHold(world, holdName(city.id));
    }

    private static int length(Segment segment) {
        return RoadPaving.length(segment.points().get(0), segment.points().get(segment.points().size() - 1));
    }

    // ================= logical delivery and upgrades =================

    /** Applies paid road orders to the logical graph. Safe without a loaded world. */
    public void settle(CityData city) {
        var ledger = city.harness().city;
        for (long id : registry.gridPlanning().roadIds(city.id)) {
            var segment = graph().segment(id);
            if (segment == null || segment.legacy() || segment.state() == RoadNetwork.State.CANCELLED) continue;
            var order = ledger.roadOrder(id);
            if (order == null) {
                if (segment.state() == RoadNetwork.State.PLANNED && register(city, segment)) registry.markDirty();
                continue;
            }
            if (!order.delivered) continue;
            if (segment.state() == RoadNetwork.State.PLANNED) {
                if (graph().deliver(city.id, id)) {
                    works.computeIfAbsent(id, Work::new);
                    status.put(city.id, "道路逻辑已交付，等待实体施工");
                    registry.markDirty();
                }
                continue;
            }
            if (segment.state() == RoadNetwork.State.DELIVERED && order.targetLevel > segment.spec().level()) {
                int at = order.targetLevel - 1;
                if (at < 0 || at >= RoadGrid.Level.values().length) continue;
                var target = RoadGrid.upgraded(segment.spec(), RoadGrid.Level.values()[at]);
                if (target != null && graph().upgradeDelivered(city.id, id, target)) {
                    var work = works.computeIfAbsent(id, Work::new);
                    work.cursor = 0;
                    work.blocked = null;
                    status.put(city.id, "道路断面升级开始施工");
                    city.markDirty();
                }
            }
        }
    }

    // ================= layout =================

    private boolean layout(Segment segment, Work work) {
        if (segment.points().size() != 2 || segment.state() != RoadNetwork.State.DELIVERED) return false;
        Point a = segment.points().get(0), b = segment.points().get(1);
        var rectangles = new ArrayList<SpatialIndex.Rect>();
        var signature = new StringBuilder();
        for (long nodeId : new long[]{segment.from(), segment.to()}) {
            Node node = graph().node(nodeId);
            if (node == null) continue;
            var delivered = deliveredAt(nodeId);
            if (delivered.size() < 2) continue;
            int width = delivered.stream().mapToInt(peer -> peer.spec().paveWidth()).max().orElse(segment.spec().paveWidth());
            rectangles.add(RoadPaving.junction(node.point(), width));
            signature.append(nodeId).append('=').append(width).append(';');
        }
        String key = segment.spec().id() + "/" + segment.spec().level() + "/" + segment.spec().paveWidth()
                + "/" + a.x() + "," + a.y() + "," + a.z() + "/" + b.x() + "," + b.y() + "," + b.z() + "/" + signature;
        if (key.equals(work.layout) && !work.columns.isEmpty()) return true;
        var columns = RoadPaving.exclude(RoadPaving.straight(a, b, segment.spec()), rectangles);
        if (columns.size() > MAX_COLUMNS) return false;
        if (!key.equals(work.layout)) {
            work.layout = key;
            work.cursor = 0;
            work.blocked = null;
        }
        work.columns = columns;
        work.chunks = chunks(columns);
        work.cursor = Math.min(work.cursor, columns.size());
        return true;
    }

    private List<Segment> deliveredAt(long nodeId) {
        var result = new ArrayList<Segment>();
        for (Segment peer : graph().atNode(nodeId)) {
            if (peer.state() == RoadNetwork.State.DELIVERED) result.add(peer);
        }
        return List.copyOf(result);
    }

    // ================= junction =================

    private boolean junctionReady(ServerWorld world, CityData city, Work work, Segment segment,
                                  int budget, long deadline, long now) {
        for (long nodeId : new long[]{segment.from(), segment.to()}) {
            Node node = graph().node(nodeId);
            if (node == null) continue;
            var delivered = deliveredAt(nodeId);
            if (delivered.size() < 2) continue;
            int width = delivered.stream().mapToInt(peer -> peer.spec().paveWidth()).max().orElse(1);
            var material = delivered.stream().max(Comparator.comparingInt(peer -> peer.spec().level()))
                    .orElse(segment).spec();
            String signature = node.point().y() + ":" + width + ":" + material.level();
            if (signature.equals(builtJunctions.get(nodeId))) continue;
            var junction = junctions.get(nodeId);
            if (junction == null || !junction.signature.equals(signature)) {
                junction = new JunctionWork(nodeId, signature,
                        RoadPaving.junctionColumns(node.point(), width), Set.of());
                junction.chunks = chunks(junction.columns);
                junctions.put(nodeId, junction);
            }
            if (!registry.construction().holdChunks(world, holdName(city.id), junction.chunks)) {
                status.put(city.id, "路口施工暂停：等待相关区块加载");
                return false;
            }
            Cursor cursor = new Cursor();
            cursor.at = junction.cursor;
            String failure = placeColumns(world, city, junction.columns, cursor, budget, deadline,
                    node.point().y(), RoadPalette.forSpec(material));
            junction.cursor = cursor.at;
            if (cursor.writes > 0) city.markDirty();
            if (failure != null) {
                block(world, city, work, now, "路口阻塞：" + failure);
                return false;
            }
            if (junction.cursor < junction.columns.size()) {
                status.put(city.id, "铺设道路交叉口");
                return false;
            }
            builtJunctions.put(nodeId, signature);
            junctions.remove(nodeId);
            work.builtJunction = true;
            status.put(city.id, "路口验收完成");
            city.markDirty();
        }
        return true;
    }

    // ================= entrance connectors =================

    private void queueConnectors(CityData city, Segment segment) {
        var pending = pendingConnectors.computeIfAbsent(city.id, ignored -> new LinkedHashSet<>());
        for (var site : city.land.development.sites()) {
            if (CityDevelopment.PREPARED.equals(site.state()) || connected(city.id).contains(site.id())) continue;
            if (segment != null && site.street() != segment.id()) continue;
            var street = graph().segment(site.street());
            if (street != null && street.state() == RoadNetwork.State.DELIVERED
                    && street.sync() == RoadNetwork.Sync.BUILT) pending.add(site.id());
        }
    }

    private Set<Integer> connected(int city) {
        return connectedSites.computeIfAbsent(city, ignored -> new LinkedHashSet<>());
    }

    private void tickConnectors(ServerWorld world, CityData city, int budget, long deadline, long now) {
        if (now >= connectorScanAt.getOrDefault(city.id, 0L)) {
            connectorScanAt.put(city.id, now + CONNECTOR_SCAN);
            queueConnectors(city, null);
        }
        connectPending(world, city, budget, deadline, now);
    }

    /** Builds one-wide, redline-internal paths from lot entrances to the actual lane strip. */
    private void connectPending(ServerWorld world, CityData city, int budget, long deadline, long now) {
        var pending = pendingConnectors.get(city.id);
        if (pending == null || pending.isEmpty()) return;
        int made = 0;
        for (var iterator = pending.iterator(); iterator.hasNext() && made < MAX_CONNECTORS_PER_TICK;) {
            int id = iterator.next();
            var site = city.land.development.site(id);
            if (site == null || connected(city.id).contains(id)) { iterator.remove(); continue; }
            var segment = graph().segment(site.street());
            if (segment == null || segment.state() != RoadNetwork.State.DELIVERED
                    || segment.sync() != RoadNetwork.Sync.BUILT) { iterator.remove(); continue; }
            var cells = connector(segment, site);
            if (cells.isEmpty()) { connected(city.id).add(id); iterator.remove(); continue; }
            String hold = "connector/" + city.id + "/" + id;
            if (!registry.construction().holdChunks(world, hold, cellChunks(cells))) return;
            int y = segment.points().get(0).y();
            var cursor = new Cursor();
            String failure;
            try {
                failure = placeCells(world, city, cells, cursor, Math.max(1, budget - made),
                        deadline, y, RoadPalette.forSpec(segment.spec()));
            } finally {
                registry.construction().releaseHold(world, hold);
            }
            if (cursor.writes > 0) city.markDirty();
            if (failure != null) {
                city.land.development.update(site, site.state(), site.cut(), site.fill(), "入口连接待地形让出：" + failure);
                iterator.remove();
                continue;
            }
            if (cursor.at < cells.size()) return;
            connected(city.id).add(id);
            iterator.remove();
            made += Math.max(1, cursor.writes);
            city.markDirty();
        }
    }

    private List<RoadPaving.Cell> connector(Segment segment, CityDevelopment.Site site) {
        Point a = segment.points().get(0), b = segment.points().get(1);
        var spec = segment.spec();
        var bounds = RoadCrossSection.laneBounds(spec);
        if (bounds == null) return List.of();
        var redline = RoadGrid.redline(a, b, spec.reserveWidth());
        BlockPos edge = site.streetEdge();
        if (Math.abs(site.grade() - a.y()) > 1) return List.of();
        List<RoadPaving.Cell> cells;
        if (a.x() == b.x()) {
            // North-south road: the entrance is on its east or west side.
            int laneLow = a.x() + bounds[0], laneHigh = a.x() + bounds[1];
            int z = edge.getZ();
            if (z < redline.z() || z > redline.maxZ() || z < Math.min(a.z(), b.z()) || z > Math.max(a.z(), b.z())) return List.of();
            int target = edge.getX() > a.x() ? laneHigh : laneLow;
            if (target == edge.getX()) return List.of();
            cells = RoadPaving.line(edge.getX(), z, target, z);
        } else {
            // East-west road: the entrance is on its north or south side.
            int laneLow = a.z() + bounds[0], laneHigh = a.z() + bounds[1];
            int x = edge.getX();
            if (x < redline.x() || x > redline.maxX() || x < Math.min(a.x(), b.x()) || x > Math.max(a.x(), b.x())) return List.of();
            int target = edge.getZ() > a.z() ? laneHigh : laneLow;
            if (target == edge.getZ()) return List.of();
            cells = RoadPaving.line(x, edge.getZ(), x, target);
        }
        for (var cell : cells) if (!redline.contains(cell.x(), cell.z())) return List.of();
        return cells;
    }

    // ================= world writes =================

    private String placeColumns(ServerWorld world, CityData city, List<RoadPaving.Column> columns, Cursor cursor,
                                int budget, long deadline, int y, RoadPalette palette) {
        while (cursor.at < columns.size() && cursor.writes < budget && System.nanoTime() < deadline) {
            var column = columns.get(cursor.at);
            Place place = place(world, city, column.x(), column.z(), column.role(), y, palette);
            if (place.failure() != null) return place.failure();
            cursor.at++;
            cursor.writes += place.writes();
        }
        return null;
    }

    private String placeCells(ServerWorld world, CityData city, List<RoadPaving.Cell> cells, Cursor cursor,
                              int budget, long deadline, int y, RoadPalette palette) {
        while (cursor.at < cells.size() && cursor.writes < budget && System.nanoTime() < deadline) {
            var cell = cells.get(cursor.at);
            Place place = place(world, city, cell.x(), cell.z(), RoadCrossSection.Role.LANE, y, palette);
            if (place.failure() != null) return place.failure();
            cursor.at++;
            cursor.writes += place.writes();
        }
        return null;
    }

    private Place place(ServerWorld world, CityData city, int x, int z, RoadCrossSection.Role role,
                        int y, RoadPalette palette) {
        BlockPos top = new BlockPos(x, y, z);
        if (!world.getWorldBorder().contains(top)) return new Place(0, "道路超出世界边界");
        var owner = registry.owner(x, z);
        if (owner != null && owner != city) return new Place(0, "道路所在区块属于其他城市");
        var cell = new SpatialIndex.Rect(x, z, 1, 1);
        for (var hit : registry.spaces().index().query(cell)) {
            var claim = hit.claim();
            if (claim.role() == SpatialIndex.Role.PLAYER_PROTECTED) return new Place(0, "道路占用玩家保护区");
            if (claim.role() == SpatialIndex.Role.BUILDING
                    && !claim.key().purpose().equals(CityGridPlanning.ROAD)) return new Place(0, "道路位置已有建筑");
        }
        if (city.land.occupied(top, city)) return new Place(0, "道路位置已有建筑或设施");
        WorldChunk chunk = world.getChunkManager().getWorldChunk(x >> 4, z >> 4);
        if (chunk == null) return new Place(0, "等待区块加载");
        var ground = registry.groundPreparation().column(chunk, x, z);
        int groundY = ground.groundY();
        if (Math.abs(groundY - y) > MAX_ADJUST) {
            return new Place(0, "设计高程 " + y + " 与实际地面 " + groundY + " 相差超过 " + MAX_ADJUST + " 格");
        }
        var groundState = world.getBlockState(top.withY(groundY));
        if (!groundState.getFluidState().isEmpty()) return new Place(0, "道路位置为水域");
        BlockState target = palette.state(role);
        if (groundY == y && !CityTerrain.natural(groundState) && !clearable(groundState)
                && !RoadPalette.testSurface(groundState) && !groundState.equals(target))
            return new Place(0, "道路位置已有非自然方块");
        int clearTop = Math.max(Math.max(y + 2, ground.trunkTop()), groundY);
        for (int yy = y + 1; yy <= clearTop; yy++) {
            if (!clearable(world.getBlockState(top.withY(yy)))) {
                return new Place(0, "路面上方有不可替换方块");
            }
        }
        if (groundY < y) {
            for (int yy = groundY + 1; yy < y; yy++) {
                if (!clearable(world.getBlockState(top.withY(yy)))) {
                    return new Place(0, "道路填方遇到不可替换方块");
                }
            }
        }
        int writes = 0;
        for (int yy = y + 1; yy <= clearTop; yy++) {
            var pos = top.withY(yy);
            if (!world.getBlockState(pos).isAir()) {
                if (!world.setBlockState(pos, net.minecraft.block.Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS)) {
                    return new Place(writes, "无法清理路面上方空间");
                }
                writes++;
            }
        }
        if (groundY < y) {
            for (int yy = groundY + 1; yy < y; yy++) {
                var pos = top.withY(yy);
                if (!world.getBlockState(pos).equals(palette.base())) {
                    if (!world.setBlockState(pos, palette.base(), Block.NOTIFY_LISTENERS)) {
                        return new Place(writes, "无法填筑道路地基");
                    }
                    writes++;
                }
            }
        }
        if (!world.getBlockState(top).equals(target)) {
            if (!world.setBlockState(top, target, Block.NOTIFY_ALL)) return new Place(writes, "无法铺设路面");
            writes++;
        }
        return new Place(writes, null);
    }

    private static boolean clearable(BlockState state) {
        return state.isAir() || CityBlueprint.replaceable(state) || CitySurface.naturalLeaves(state)
                || CityTerrain.natural(state) || RoadPalette.testSurface(state)
                || state.isIn(BlockTags.OVERWORLD_NATURAL_LOGS) || state.isIn(BlockTags.FLOWERS)
                || state.isIn(BlockTags.SAPLINGS);
    }

    private static Set<Long> chunks(Collection<RoadPaving.Column> columns) {
        var result = new LinkedHashSet<Long>();
        for (var column : columns) result.add(CityData.xzKey(column.x() >> 4, column.z() >> 4));
        return Set.copyOf(result);
    }

    private static Set<Long> cellChunks(List<RoadPaving.Cell> cells) {
        var result = new LinkedHashSet<Long>();
        for (var cell : cells) result.add(CityData.xzKey(cell.x() >> 4, cell.z() >> 4));
        return Set.copyOf(result);
    }

    // ================= save / restore =================

    NbtCompound write() {
        var tag = new NbtCompound();
        tag.putInt("version", 1);
        var saved = new NbtList();
        for (var work : works.values()) {
            var row = new NbtCompound();
            row.putLong("segment", work.segment);
            row.putInt("cursor", work.cursor);
            row.putString("layout", work.layout);
            row.putBoolean("builtJunction", work.builtJunction);
            if (work.blocked != null) row.putString("blocked", work.blocked);
            row.putLong("retryAt", work.retryAt);
            saved.add(row);
        }
        tag.put("works", saved);
        var junctions = new NbtList();
        for (var entry : builtJunctions.entrySet()) {
            var row = new NbtCompound();
            row.putLong("node", entry.getKey());
            row.putString("signature", entry.getValue());
            junctions.add(row);
        }
        tag.put("builtJunctions", junctions);
        var sites = new NbtList();
        for (var entry : connectedSites.entrySet()) {
            var row = new NbtCompound();
            row.putInt("city", entry.getKey());
            row.putIntArray("sites", entry.getValue().stream().mapToInt(Integer::intValue).toArray());
            sites.add(row);
        }
        tag.put("connectedSites", sites);
        return tag;
    }

    void read(NbtCompound tag) {
        works.clear();
        builtJunctions.clear();
        connectedSites.clear();
        junctions.clear();
        if (tag.isEmpty()) { restoreDefaults(); return; }
        if (tag.getInt("version") != 1) throw new IllegalArgumentException("Unknown road works version");
        for (NbtElement element : tag.getList("works", NbtElement.COMPOUND_TYPE)) {
            var row = (NbtCompound) element;
            var segment = graph().segment(row.getLong("segment"));
            if (segment == null || segment.state() != RoadNetwork.State.DELIVERED
                    || segment.sync() == RoadNetwork.Sync.BUILT) continue;
            var work = new Work(segment.id());
            work.cursor = Math.max(0, row.getInt("cursor"));
            if (row.contains("layout")) work.layout = row.getString("layout");
            work.builtJunction = row.getBoolean("builtJunction");
            if (row.contains("blocked")) work.blocked = row.getString("blocked");
            work.retryAt = row.getLong("retryAt");
            works.put(segment.id(), work);
        }
        for (NbtElement element : tag.getList("builtJunctions", NbtElement.COMPOUND_TYPE)) {
            var row = (NbtCompound) element;
            long node = row.getLong("node");
            if (graph().node(node) != null) builtJunctions.put(node, row.getString("signature"));
        }
        for (NbtElement element : tag.getList("connectedSites", NbtElement.COMPOUND_TYPE)) {
            var row = (NbtCompound) element;
            var set = new LinkedHashSet<Integer>();
            for (int id : row.getIntArray("sites")) if (id > 0) set.add(id);
            connectedSites.put(row.getInt("city"), set);
        }
        restoreDefaults();
    }

    private void restoreDefaults() {
        for (CityData city : registry.cities()) {
            if (!city.isFounded()) continue;
            for (long id : registry.gridPlanning().roadIds(city.id)) {
                var segment = graph().segment(id);
                if (segment == null || segment.state() != RoadNetwork.State.DELIVERED
                        || segment.sync() == RoadNetwork.Sync.BUILT) continue;
                works.computeIfAbsent(id, Work::new);
            }
        }
    }
}
