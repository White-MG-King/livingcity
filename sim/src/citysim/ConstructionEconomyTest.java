package citysim;

import java.util.ArrayList;
import java.util.List;

/**
 * 可扩展建设经济的核心回归：
 *   1 公共接口契约（ConstructionUnit / constructionProjects / additionalProjects / prepareConstruction）
 *   2 多栋分单元与多工程、道路同周期并行
 *   3 单工地容量与规模、配置挂钩，总产出受可用劳力约束
 *   4 旧复核步长只决定验收点，不再是全城吞吐上限
 *   5 材料不足时既不锁死也不吞工料，补料后只结算一次
 *   6 旧工程 paidHours/delivered 迁移到单元时只计一次
 */
final class ConstructionEconomyTest {
    private ConstructionEconomyTest() {}

    private static void check(boolean value, String name) {
        RegressionTests.check(value, name, "construction economy invariant failed");
    }

    private static double capacity(CityConfig config, BuildingKind kind) {
        var definition = BuildingDefinitions.get(kind);
        return Math.max(1, Math.sqrt(definition.width() * definition.depth()) * config.constructionCrewEfficiency);
    }

    static void run() {
        interfaceContract();
        unitsAreIndependentAndBounded();
        parallelProjectsAndRoadsShareOneCycle();
        capacityFollowsSizeAndConfig();
        workforceBoundsTotalInvestment();
        reviewCheckpointIsNotAThroughputCap();
        materialsShortageHoldsWithoutStallingTheCity();
        legacyPaidHoursMigrateExactlyOnce();
        blockedSitesDoNotFreezeUnrelatedWork();
        System.out.println("CONSTRUCTION ECONOMY PASS: unit contract, parallel sites, capacity bounds, "
                + "checkpoint independence, starvation hold and exactly-once migration");
    }

    // ---- 1 公共接口契约 ----
    private static void interfaceContract() {
        var config = new CityConfig();
        config.birthChance = config.immigrantChance = 0;
        var city = new CityLedger(11, config);
        city.population = 60;
        city.foodPoints = 60 * 200;
        check(city.additionalProjects.isEmpty() && city.constructionProjects().isEmpty(),
                "新账本没有额外工程，也没有在建工程");
        var project = new CityLedger.Project(BuildingKind.HOUSE, 3, 3 * config.houseBuildHours);
        project.reservedBuildingId = 42;
        city.activeProject = project;
        PlannerCycle.prepareConstruction(city);
        check(project.constructionUnits.size() == 3,
                "按可用劳力展开三栋可预约单元");
        check(project.constructionUnits.get(0).reservedBuildingId == 42 && project.reservedBuildingId == -1,
                "旧字段的预约地块移交给首栋单元");
        check(project.constructionUnits.stream().mapToDouble(unit -> unit.paidHours).sum() == 0
                        && project.paidHours == 0,
                "展开单元不预支工时");
        check(city.cycleCount == 0 && city.buildings.isEmpty(),
                "展开单元不是结算，也不是回合推进");
        PlannerCycle.prepareConstruction(city);
        check(project.constructionUnits.size() == 3 && project.paidHours == 0,
                "重复准备不复制单元");

        city.deferredProject = new CityLedger.Project(BuildingKind.WELL, 1, config.wellBuildHours);
        var extra = new CityLedger.Project(BuildingKind.PLAZA, 1, config.plazaBuildHours);
        city.additionalProjects.add(extra);
        check(city.constructionProjects().equals(List.of(project, city.deferredProject, extra)),
                "在建工程顺序稳定：主工程、让位工程、其余工程");
    }

    // ---- 2 分单元、多工程、道路同周期并行 ----
    private static void unitsAreIndependentAndBounded() {
        var config = new CityConfig();
        config.birthChance = config.immigrantChance = 0;
        var city = city(400, config);
        var houses = new CityLedger.Project(BuildingKind.HOUSE, 4, 4 * config.houseBuildHours);
        var wells = new CityLedger.Project(BuildingKind.WELL, 2, 2 * config.wellBuildHours);
        city.activeProject = houses;
        city.additionalProjects.add(wells);

        PlannerCycle.step(city);

        double housePerUnit = capacity(config, BuildingKind.HOUSE);
        double wellPerUnit = capacity(config, BuildingKind.WELL);
        check(houses.paidHours > 0 && wells.paidHours > 0,
                "同一周期内两栋工地都拿到劳力");
        check(houses.constructionUnits.size() == 4 && wells.constructionUnits.size() == 2,
                "多栋工程被拆成独立单元");
        check(houses.paidHours <= 4 * housePerUnit + 1e-9 && wells.paidHours <= 2 * wellPerUnit + 1e-9,
                "每栋单元的有效劳力有上限");
        check(allUnitsPaid(houses) && allUnitsPaid(wells),
                "余量在单元之间均摊而不是压在一栋上");
        check(houses.paidHours + wells.paidHours <= city.totalLaborProduced + 1e-6,
                "建设总工时不超过当周期可用劳力");
    }

    private static boolean allUnitsPaid(CityLedger.Project project) {
        for (var unit : project.constructionUnits) if (unit.paidHours <= 1e-12) return false;
        return true;
    }

    private static void parallelProjectsAndRoadsShareOneCycle() {
        var config = new CityConfig();
        config.birthChance = config.immigrantChance = 0;
        var city = city(400, config);
        var houses = new CityLedger.Project(BuildingKind.HOUSE, 2, 2 * config.houseBuildHours);
        var wells = new CityLedger.Project(BuildingKind.WELL, 1, config.wellBuildHours);
        city.activeProject = houses;
        city.additionalProjects.add(wells);
        city.requestRoad(7, 0, 200, 0, 0);

        PlannerCycle.step(city);

        check(city.lastBuildingHours > 0 && city.lastRoadHours > 0,
                "一次性交付的劳力在建筑工程与道路工程之间并行分配");
        check(city.roadOrder(7).paidHours > 0,
                "道路工单与建筑工地同周期推进");
        check(city.lastBuildingHours + city.lastRoadHours <= city.totalLaborProduced + 1e-6,
                "建筑与道路合计不超过当周期劳力");
    }

    // ---- 3 单工地容量与规模、配置挂钩 ----
    private static void capacityFollowsSizeAndConfig() {
        var config = new CityConfig();
        config.birthChance = config.immigrantChance = 0;
        var small = city(1000, config);
        var smallProject = new CityLedger.Project(BuildingKind.HOUSE, 1, config.houseBuildHours);
        small.activeProject = smallProject;
        PlannerCycle.step(small);

        var large = city(1000, config);
        var largeProject = new CityLedger.Project(BuildingKind.WELL, 1, config.wellBuildHours);
        large.activeProject = largeProject;
        PlannerCycle.step(large);

        double smallCap = capacity(config, BuildingKind.HOUSE);
        double largeCap = capacity(config, BuildingKind.WELL);
        check(Math.abs(smallProject.paidHours - smallCap) < 1e-6,
                "小住宅单周期拿到与其规模相符的配额");
        check(Math.abs(largeProject.paidHours - largeCap) < 1e-6,
                "大水井单周期拿到更大的配额");
        check(largeCap > 2 * smallCap,
                "单工地容量随建筑面积增长而不是全城共用常数");

        var efficient = new CityConfig();
        efficient.birthChance = efficient.immigrantChance = 0;
        efficient.constructionCrewEfficiency = config.constructionCrewEfficiency * 2;
        var faster = city(1000, efficient);
        var fasterProject = new CityLedger.Project(BuildingKind.HOUSE, 1, efficient.houseBuildHours);
        faster.activeProject = fasterProject;
        PlannerCycle.step(faster);
        check(Math.abs(fasterProject.paidHours - 2 * smallProject.paidHours) < 1e-6,
                "工地容量随施工效率配置成比例变化，可供科技扩展");
    }

    private static void workforceBoundsTotalInvestment() {
        var config = new CityConfig();
        config.birthChance = config.immigrantChance = 0;
        var city = city(120, config);
        var houses = new CityLedger.Project(BuildingKind.HOUSE, 20, 20 * config.houseBuildHours);
        var wells = new CityLedger.Project(BuildingKind.WELL, 20, 20 * config.wellBuildHours);
        city.activeProject = houses;
        city.additionalProjects.add(wells);

        PlannerCycle.step(city);

        double invested = houses.paidHours + wells.paidHours + city.lastRoadHours;
        check(invested <= city.totalLaborProduced + 1e-6,
                "多个工地合计不会超过可用劳力");
        check(houses.paidHours > 0 && wells.paidHours > 0,
                "余量分配给其他符合条件工程而不是闲置或超额预支");
    }

    // ---- 4 复核步长不是吞吐上限 ----
    private static void reviewCheckpointIsNotAThroughputCap() {
        int[] caps = {4, 4000};
        double[] paid = new double[caps.length];
        for (int i = 0; i < caps.length; i++) {
            var config = new CityConfig();
            config.birthChance = config.immigrantChance = 0;
            config.sliceCap = caps[i];
            var city = city(400, config);
            var project = new CityLedger.Project(BuildingKind.HOUSE, 10, 10 * config.houseBuildHours);
            city.activeProject = project;
            PlannerCycle.step(city);
            paid[i] = project.paidHours;
        }
        check(Math.abs(paid[0] - paid[1]) < 1e-9,
                "复核步长只决定验收点，不改变当周期建设投入");
    }

    // ---- 5 材料不足不锁死、不白干 ----
    private static void materialsShortageHoldsWithoutStallingTheCity() {
        var config = new CityConfig();
        config.birthChance = config.immigrantChance = 0;
        config.requireBuildingMaterials = true;
        var city = city(200, config);
        var project = new CityLedger.Project(BuildingKind.HOUSE, 2, 2 * config.houseBuildHours);
        city.activeProject = project;
        for (int i = 0; i < 5; i++) PlannerCycle.step(city);
        check(city.buildings.isEmpty() && project.paidHours == 0,
                "缺料时既不动工也不交付");
        check(city.timber == 0 && city.stone == 0,
                "缺料时不吞掉另一种库存");
        check(project.starvedCycles >= 5,
                "缺料工程进入等待而不是静默清零");

        city.timber = CityLedger.BUILD_TIMBER * 2;
        city.stone = CityLedger.BUILD_STONE * 2;
        for (int i = 0; i < 200 && city.buildings.size() < 2; i++) PlannerCycle.step(city);
        check(city.buildings.size() == 2 && city.constructionProjects().isEmpty(),
                "补料后两栋全部交付，工程退出队列");
        check(city.timber == 0 && city.stone == 0,
                "每栋只扣一份料，不多扣");
        int beds = city.totalBeds();
        for (int i = 0; i < 50; i++) PlannerCycle.step(city);
        check(city.buildings.size() == 2 && city.totalBeds() == beds && city.timber == 0,
                "完成后再跑不重复交付或扣料");
    }

    // ---- 6 旧进度迁移只计一次 ----
    private static void legacyPaidHoursMigrateExactlyOnce() {
        var config = new CityConfig();
        config.birthChance = config.immigrantChance = 0;
        var city = city(400, config);
        var legacy = new CityLedger.Project(BuildingKind.HOUSE, 3, 3 * config.houseBuildHours);
        legacy.paidHours = config.houseBuildHours + 50;
        legacy.delivered = 1;
        legacy.reservedBuildingId = 42;
        city.activeProject = legacy;

        PlannerCycle.prepareConstruction(city);
        check(legacy.constructionUnits.size() == 2,
                "只为未交付的两栋展开单元");
        check(Math.abs(legacy.constructionUnits.get(0).paidHours - 50) < 1e-9
                        && Math.abs(legacy.constructionUnits.get(1).paidHours) < 1e-9,
                "旧 paidHours 迁移到首栋单元且只迁一次");
        check(legacy.paidHours == config.houseBuildHours + 50 && legacy.delivered == 1,
                "展开单元不动旧进度字段");
        PlannerCycle.prepareConstruction(city);
        double migrated = legacy.constructionUnits.stream().mapToDouble(unit -> unit.paidHours).sum();
        check(Math.abs(migrated - 50) < 1e-9, "重复准备不重复计入旧工时");

        PlannerCycle.step(city, id -> id == 42);
        check(legacy.delivered == 2 && city.buildings.size() == 1 && city.buildings.get(0).id == 42,
                "首栋按旧预约地块交付");
        check(Math.abs(legacy.paidHours - 2 * config.houseBuildHours) < 1e-9,
                "旧已付工时加本期投入恰好等于两栋成本");

        legacy.constructionUnits.get(0).reservedBuildingId = 43;
        PlannerCycle.step(city, id -> true);
        check(legacy.delivered == 3 && city.buildings.size() == 2 && city.constructionProjects().isEmpty(),
                "剩余单元补地块后交付，旧工程收尾");
        check(Math.abs(legacy.paidHours - legacy.requiredHours) < 1e-9,
                "全程总投入等于工程总成本，没有重复计入");
    }

    // ---- 7 被阻塞的工位不拖累其他工地 ----
    private static void blockedSitesDoNotFreezeUnrelatedWork() {
        var config = new CityConfig();
        config.birthChance = config.immigrantChance = 0;
        var city = city(400, config);
        var blocked = new CityLedger.Project(BuildingKind.HOUSE, 3, 3 * config.houseBuildHours);
        var ready = new CityLedger.Project(BuildingKind.WELL, 1, config.wellBuildHours);
        city.activeProject = blocked;
        city.additionalProjects.add(ready);
        PlannerCycle.prepareConstruction(city);
        // 只有水井拿到地块，住宅三栋都还没有。
        ready.constructionUnits.get(0).reservedBuildingId = 5000;

        int reserved = 5000;
        PlannerCycle.step(city, id -> id == reserved);

        check(blocked.paidHours == 0 && ready.paidHours > 0,
                "没有合法地块的住宅不消耗劳力，水井照常施工");
        check(city.countActive(BuildingKind.WELL) == 1,
                "可行工程在无地块工程旁边完成交付");
    }

    private static CityLedger city(int population, CityConfig config) {
        var city = new CityLedger(97, config);
        city.population = population;
        city.foodPoints = population * 200.0;
        return city;
    }

    static List<String> names() {
        return new ArrayList<>();
    }
}
