package citysim;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** Pure checks for the road cross-section, paving geometry and one-time road payment. */
public final class RoadPavingTest {
    private RoadPavingTest() {}

    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("benchmark")) { benchmark(); return; }
        run();
    }

    public static void run() {
        sections();
        straightRoads();
        junctions();
        connectors();
        costAndPayment();
        System.out.println("ROAD PAVING PASS: sections, straight columns, junctions, connectors and idempotent road payment");
    }

    private static void sections() {
        for (RoadGrid.Level level : RoadGrid.Level.values()) {
            var spec = RoadGrid.spec(level);
            var columns = RoadCrossSection.of(spec);
            check(columns.size() == spec.paveWidth(), "横断面必须覆盖铺设宽度 " + level, columns.size());
            var rect = RoadGrid.redline(new RoadNetwork.Point(0, 64, 0), new RoadNetwork.Point(0, 64, 0), spec.paveWidth());
            for (var column : columns) {
                check(column.offset() >= rect.x() && column.offset() <= rect.maxX(), "横断面越出铺设范围 " + level, column.offset());
            }
            int lane = 0;
            for (var column : columns) if (column.role() == RoadCrossSection.Role.LANE) lane++;
            check(lane > 0 && RoadCrossSection.laneBounds(spec) != null, "横断面必须有车道 " + level, lane);
        }
        var alley = RoadCrossSection.of(RoadGrid.spec(RoadGrid.Level.ALLEY));
        check(alley.size() == 2 && alley.stream().allMatch(c -> c.role() == RoadCrossSection.Role.LANE),
                "巷道测试路面应为双车道宽", alley);
    }

    private static void straightRoads() {
        var spec = RoadGrid.spec(RoadGrid.Level.LOCAL);
        var east = RoadPaving.straight(new RoadNetwork.Point(10, 64, -4), new RoadNetwork.Point(20, 64, -4), spec);
        check(east.size() == 11 * spec.paveWidth(), "东西向路面列数不符", east.size());
        int minX = east.stream().mapToInt(RoadPaving.Column::x).min().orElseThrow();
        int maxX = east.stream().mapToInt(RoadPaving.Column::x).max().orElseThrow();
        int minZ = east.stream().mapToInt(RoadPaving.Column::z).min().orElseThrow();
        int maxZ = east.stream().mapToInt(RoadPaving.Column::z).max().orElseThrow();
        var redline = RoadGrid.redline(new RoadNetwork.Point(10, 64, -4), new RoadNetwork.Point(20, 64, -4), spec.reserveWidth());
        check(minX == 10 && maxX == 20 && minZ >= redline.z() && maxZ <= redline.maxZ(),
                "东西向路面越出红线或长度错误", minX + ".." + maxX + " / " + minZ + ".." + maxZ);
        var north = RoadPaving.straight(new RoadNetwork.Point(-3, 70, 2), new RoadNetwork.Point(-3, 70, 12), spec);
        check(north.size() == 11 * spec.paveWidth()
                        && north.stream().allMatch(c -> c.x() >= -4 && c.x() <= -1),
                "南北向路面范围不符", north.size());
    }

    private static void junctions() {
        var point = new RoadNetwork.Point(8, 64, 8);
        var square = RoadPaving.junction(point, 8);
        var columns = RoadPaving.junctionColumns(point, 8);
        check(columns.size() == 64 && columns.stream().allMatch(c -> square.contains(c.x(), c.z())),
                "十字路口没有覆盖完整铺装方阵", columns.size());
        var spec = RoadGrid.spec(RoadGrid.Level.COLLECTOR);
        var road = RoadPaving.straight(new RoadNetwork.Point(0, 64, 8), new RoadNetwork.Point(16, 64, 8), spec);
        var trimmed = RoadPaving.exclude(road, List.of(square));
        var seen = new HashSet<Long>();
        for (var column : trimmed) seen.add(((long) column.x() << 32) | (column.z() & 0xffffffffL));
        check(trimmed.size() == road.size() - 8 * spec.paveWidth(),
                "路口范围内的路段列未被排除", road.size() - trimmed.size());
        for (var column : columns) {
            long key = ((long) column.x() << 32) | (column.z() & 0xffffffffL);
            check(!seen.contains(key), "同一路口方块被重复分配", key);
        }
    }

    private static void connectors() {
        var line = RoadPaving.line(3, 4, 3, 1);
        check(line.size() == 4 && line.get(0).equals(new RoadPaving.Cell(3, 4))
                        && line.get(3).equals(new RoadPaving.Cell(3, 1)),
                "入口连接线没有按轴对齐生成", line);
    }

    private static void costAndPayment() {
        var alley = RoadGrid.spec(RoadGrid.Level.ALLEY);
        var local = RoadGrid.spec(RoadGrid.Level.LOCAL);
        check(RoadGrid.buildHours(local, 32) > RoadGrid.buildHours(alley, 32), "更宽道路成本必须更高", 0);
        check(RoadGrid.buildHours(alley, 64) > RoadGrid.buildHours(alley, 32), "更长道路成本必须更高", 0);
        check(RoadGrid.upgradeHours(alley, local, 24) > 0, "升级工程必须有成本", 0);

        var city = new CityLedger(7, new CityConfig());
        city.timber = 100;
        city.stone = 100;
        double hours = RoadGrid.buildHours(alley, 24);
        int timber = RoadGrid.buildTimber(alley, 24), stone = RoadGrid.buildStone(alley, 24);
        check(city.requestRoad(1, 0, hours, timber, stone), "道路订单未被接受", 0);
        check(!city.requestRoad(1, 0, hours, timber, stone), "重复规划不能建立第二份道路订单", 0);
        double paid = hours / 2;
        city.payRoads(paid);
        var order = city.roadOrder(1);
        check(order != null && order.paidHours == paid && !order.delivered, "首个付款切片状态错误", order == null ? -1 : order.paidHours);
        check(city.timber == 100 && city.stone == 100, "未完工道路提前扣了材料", 0);
        city.payRoads(hours);
        order = city.roadOrder(1);
        check(order != null && order.delivered && order.paidHours == hours, "道路未按工时逻辑交付", order == null ? -1 : order.paidHours);
        check(city.timber == 100 - timber && city.stone == 100 - stone, "道路材料只应结算一次", city.timber + "/" + city.stone);
        city.payRoads(hours);
        check(city.timber == 100 - timber && city.stone == 100 - stone, "重复付款重复扣了材料", city.timber + "/" + city.stone);
        check(city.pendingRoadHours() == 0, "已交付订单仍占用道路工时", city.pendingRoadHours());

        check(city.requestRoad(1, RoadGrid.Level.LOCAL.ordinal() + 1, 12, 2, 1), "升级订单未被接受", 0);
        check(!city.requestRoad(1, RoadGrid.Level.LOCAL.ordinal() + 1, 12, 2, 1),
                "同等级升级订单不能重复", 0);
        city.payRoads(12);
        check(city.roadOrder(1) != null && city.roadOrder(1).delivered
                        && city.timber == 100 - timber - 2 && city.stone == 100 - stone - 1,
                "升级成本没有且只结算一次", city.timber + "/" + city.stone);

        check(city.requestRoad(2, 0, 4, 1, 1), "第二份道路订单未被接受", 0);
        city.payRoads(1);
        check(city.repriceRoad(2, 8, 2, 2), "未完工订单不能重定价", 0);
        check(city.roadOrder(2).paidHours == 1 && city.roadOrder(2).requiredHours == 8,
                "重定价丢失已付工时", city.roadOrder(2).paidHours);
        check(!city.repriceRoad(1, 99, 9, 9), "已交付订单不能被重定价", 0);
    }

    private static void benchmark() {
        var spec = RoadGrid.spec(RoadGrid.Level.LOCAL);
        var junctions = List.of(RoadPaving.junction(new RoadNetwork.Point(0, 64, 0), 8),
                RoadPaving.junction(new RoadNetwork.Point(32, 64, 0), 8));
        for (int i = 0; i < 200; i++) RoadPaving.straight(new RoadNetwork.Point(0, 64, 0), new RoadNetwork.Point(32, 64, 0), spec);
        long start = System.nanoTime();
        int columns = 0;
        for (int i = 0; i < 2000; i++) {
            columns += RoadPaving.exclude(RoadPaving.straight(new RoadNetwork.Point(0, 64, 0),
                    new RoadNetwork.Point(32, 64, 0), spec), junctions).size();
        }
        double ms = (System.nanoTime() - start) / 2_000_000.0;
        System.out.printf(Locale.ROOT, "ROAD PAVING BENCHMARK: %.4f ms/road, %.1f columns/road, 32-block %s road%n",
                ms / 2000.0, columns / 2000.0, spec.id());
        System.out.println("Road materialisation writes remain budgeted by the server tick; this measures pure geometry only.");
    }

    private static void check(boolean condition, String message, Object detail) {
        if (!condition) throw new AssertionError(message + " -> " + detail);
        RegressionTests.passed++;
    }
}
