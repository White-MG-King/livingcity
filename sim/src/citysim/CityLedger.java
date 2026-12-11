package citysim;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * 城市账本（账本是真，舞台是采样）。
 * 户口口径（Kimi #20）：户口本市民无个体账户，只有人口数；
 * 物化池（materializationPool）里的 id 才对应实体档案，id 单调递增永不复用。
 */
public class CityLedger {

    public static final class ConstructionUnit {
        public int reservedBuildingId = -1;
        public double paidHours;
    }

    /** 一个批次中的单栋工程可以独立预约、付工时和交付。 */
    public static class Project {
        public final BuildingKind kind;
        public final int n;               // 本档数量 N=⌈gap/capacity⌉
        public final double requiredHours; // N × 单栋建造工时
        public double paidHours = 0;
        public int delivered = 0;          // 分期验收：已交付栋数（每付满一栋造价交付一栋）
        public int starvedCycles = 0;      // 连续拿不到预算的周期数（死锁警告）
        public boolean paused = false;     // 硬事件暂停（进度保留）
        public boolean atCheckpoint = false; // 刚到达分期验收点（换档只在此刻允许，Kimi #18）
        public int targetId = -1, targetLevel = 1;
        /** Identity of the next new building and its prepared logical plot, if required by the adapter. */
        public int reservedBuildingId = -1;
        public final List<ConstructionUnit> constructionUnits = new ArrayList<>();

        Project(BuildingKind kind, int n, double requiredHours) {
            this.kind = kind; this.n = n; this.requiredHours = requiredHours;
        }
        public double remaining() { return Math.max(0, requiredHours - paidHours); }
    }

    /**
     * One funded road or in-corridor upgrade. The logical graph stays the
     * authority for geometry; this order only records the single payment and
     * whether the road may enter logical delivery.
     */
    public static class RoadOrder {
        public final long id;
        public final int targetLevel;
        public final double requiredHours;
        public final int timber, stone;
        public double paidHours;
        public boolean delivered;

        public RoadOrder(long id, int targetLevel, double requiredHours, int timber, int stone) {
            if (id <= 0 || targetLevel < 0 || !Double.isFinite(requiredHours) || requiredHours < 0
                    || timber < 0 || stone < 0) throw new IllegalArgumentException("Invalid road order");
            this.id = id;
            this.targetLevel = targetLevel;
            this.requiredHours = requiredHours;
            this.timber = timber;
            this.stone = stone;
        }

        public double remaining() { return Math.max(0, requiredHours - paidHours); }
    }

    /** 硬事件（温度计两级判定的第二级）。 */
    public static class HardEvent {
        public final int layer;
        public int daysActive = 0;
        HardEvent(int layer) { this.layer = layer; }
    }

    public final CityConfig config;
    public final CityEconomy economy = new CityEconomy();
    public final Random random;

    public int dayCount = 1;
    public long cycleCount = 0;

    public int population = 0;
    /** Derived from the world campaign ledger, including the local garrison. */
    int militaryDuty;
    int troopsAway;
    public int transportDuty;

    public int workforce() { return Math.max(0, population - militaryDuty - transportDuty); }
    public int mouthsAtHome() { return Math.max(0, population - troopsAway); }

    void assignMilitary(int standing, int garrison, boolean abroad) {
        troopsAway = abroad ? standing : 0;
        militaryDuty = standing + garrison;
        trimMaterialization(mouthsAtHome());
    }
    public double timber, stone, quarryWork, totalIndustryHours;
    public boolean forestAvailable, quarryLocated;
    public static final int QUARRY_TIMBER = 12, QUARRY_HOURS = 8;
    public static final int INDUSTRY_HOUR_LIMIT = 6;
    public static final int QUARRY_CAPACITY_DIVISOR = 2;
    public static final int QUARRY_HOURS_PER_STONE = 1;
    public static final int BUILD_TIMBER = 16, BUILD_STONE = 8;
    public static final int STOCK_LIMIT = 128;
    public static final int PORT_TIMBER = 8, PORT_STONE = 4, PORT_HOURS = 12;
    public boolean portLocated;
    public double portWork;
    public int incomingStone;

    public boolean portActive() { return portLocated && portWork >= PORT_HOURS; }

    boolean payBuildingMaterials() {
        if (!config.requireBuildingMaterials) return true;
        if (timber < BUILD_TIMBER || stone < BUILD_STONE) return false;
        timber -= BUILD_TIMBER;
        stone -= BUILD_STONE;
        return true;
    }
    boolean payBuildingMaterials(BuildingKind kind) {
        return economy.enabled ? economy.pay(this,kind) : payBuildingMaterials();
    }
    public void enableEconomy() { economy.enable(this); }
    public boolean requestBuilding(BuildingKind kind,int target) {
        if (!economy.enabled || !BuildingDefinitions.exists(kind) || kind == BuildingKind.PORT) return false;
        for (var project : constructionProjects()) if (project.kind == kind && project.targetId == target) return false;
        var p=new Project(kind,1,target>=0?40:kind.buildHours(config));
        if(target>=0) {
            var entry=buildings.stream().filter(b->b.id==target && b.kind==kind && b.state==BuildingEntry.State.ACTIVE).findFirst().orElse(null);
            if(entry==null||entry.level>=BuildingDefinitions.get(kind).maxLevel())return false;
            p.targetId=target;p.targetLevel=entry.level+1;
        }
        if (activeProject == null) activeProject = p;
        else additionalProjects.add(p);
        chronicle.log(dayCount, kind.displayName + (target >= 0 ? "升级" : "建设") + "已入队");
        return true;
    }

    /**
     * Registers the one-time logical cost. Repeating the same order is ignored;
     * a higher target level replaces a completed order so an upgrade cannot be
     * paid twice by retries.
     */
    public boolean requestRoad(long id, int targetLevel, double requiredHours, int timber, int stone) {
        var existing = roadOrders.get(id);
        if (existing != null) {
            if (!existing.delivered || targetLevel <= existing.targetLevel) return false;
        }
        restoreRoadOrder(new RoadOrder(id, targetLevel, requiredHours, timber, stone));
        return true;
    }

    /** Reprices an unfinished order after a planned section changes, keeping paid hours. */
    public boolean repriceRoad(long id, double requiredHours, int timber, int stone) {
        var existing = roadOrders.get(id);
        if (existing == null || existing.delivered) return false;
        var replaced = new RoadOrder(id, existing.targetLevel, requiredHours, timber, stone);
        replaced.paidHours = Math.min(existing.paidHours, requiredHours);
        restoreRoadOrder(replaced);
        return true;
    }

    public RoadOrder roadOrder(long id) { return roadOrders.get(id); }

    public boolean cancelRoad(long id) {
        pendingRoadPayments.remove(id);
        newlyPaidRoads.remove(id);
        return roadOrderIndex.remove(id) != null;
    }

    public void restoreRoadOrder(RoadOrder order) {
        roadOrderIndex.put(order.id, order);
        if (order.delivered) pendingRoadPayments.remove(order.id);
        else pendingRoadPayments.add(order.id);
    }

    public void clearRoadOrders() {
        roadOrderIndex.clear();
        pendingRoadPayments.clear();
        newlyPaidRoads.clear();
    }

    public List<Long> drainPaidRoads() {
        if (newlyPaidRoads.isEmpty()) return List.of();
        var paid = List.copyOf(newlyPaidRoads);
        newlyPaidRoads.clear();
        return paid;
    }

    /** Hours still needed by the next order in the sequential payment queue. */
    public double pendingRoadHours() {
        for (var id : pendingRoadPayments) return roadOrders.get(id).remaining();
        return 0;
    }

    /**
     * Pays road orders in their insertion order. Hours are spent first; the
     * material claim is settled once when the hours are complete. A materials
     * shortage holds the order instead of charging it repeatedly.
     *
     * @return hours actually spent
     */
    public double payRoads(double hours) { return payRoads(hours, false); }

    double payRoads(double hours, boolean perSiteCapacity) {
        double available = Math.max(0, hours), spent = 0;
        for (var iterator = pendingRoadPayments.iterator(); iterator.hasNext();) {
            var order = roadOrders.get(iterator.next());
            if (perSiteCapacity && (timber < order.timber || stone < order.stone)) continue;
            if (order.paidHours < order.requiredHours - 1e-9) {
                if (available <= 1e-9) {
                    if (perSiteCapacity) continue;
                    break;
                }
                double capacity = perSiteCapacity ? config.constructionCrewEfficiency * Math.sqrt(Math.max(1, order.requiredHours))
                        : Double.POSITIVE_INFINITY;
                double use = Math.min(Math.min(available, capacity), order.remaining());
                order.paidHours += use;
                available -= use;
                spent += use;
            }
            if (order.paidHours < order.requiredHours - 1e-9 || !payRoadMaterials(order)) {
                if (perSiteCapacity) continue;
                break;
            }
            order.delivered = true;
            iterator.remove();
            newlyPaidRoads.add(order.id);
            chronicle.log(dayCount, "道路 #" + order.id + (order.targetLevel > 0 ? " 段升级" : "") + "逻辑交付");
        }
        return spent;
    }

    private boolean payRoadMaterials(RoadOrder order) {
        if (timber < order.timber || stone < order.stone) return false;
        if (!takeTimber(order.timber)) return false;
        if (!takeStone(order.stone)) {
            addTimber(order.timber);
            return false;
        }
        return true;
    }

    public void addStone(double amount) {
        if(economy.enabled){economy.credit(Stockpile.stacks(CityEconomy.STONE,(long)Math.ceil(amount),64),0);economy.refresh(this);}
        else stone+=amount;
    }
    public boolean takeStone(int amount) {
        if(!economy.enabled){if(stone<amount)return false;stone-=amount;return true;}
        boolean ok=economy.stock.take(CityEconomy.STONE,amount);economy.refresh(this);return ok;
    }
    public void addTimber(double amount) {
        if(economy.enabled){economy.credit(Stockpile.stacks("minecraft:oak_planks",(long)Math.ceil(amount),64),0);economy.refresh(this);}
        else timber+=amount;
    }
    public boolean takeTimber(int amount) {
        if(!economy.enabled){if(timber<amount)return false;timber-=amount;return true;}
        boolean ok=economy.stock.take(economy.plankTypes(),amount);economy.refresh(this);return ok;
    }
    public void addFood(double points) {
        if(economy.enabled){economy.addFood(points);economy.refresh(this);}else foodPoints+=points;
    }
    public double consumeFood(double points) {
        if(economy.enabled){double n=economy.consumeFood(points);economy.refresh(this);return n;}
        double n=Math.min(foodPoints,points);foodPoints-=n;return n;
    }

    public boolean quarryActive() { return quarryLocated && quarryWork >= QUARRY_HOURS; }

    /** Production spends labor left after subsistence and operations. Stockpiles are bounded. */
    public double runIndustry(double budget) {
        if(economy.enabled)return economy.runIndustry(this,budget);
        double left = Math.max(0, Math.min(INDUSTRY_HOUR_LIMIT, budget));
        double available = left;
        if (portLocated && !portActive() && timber >= PORT_TIMBER && stone >= PORT_STONE) {
            double hours = Math.min(left, PORT_HOURS - portWork);
            portWork += hours;
            left -= hours;
            if (portActive()) {
                timber -= PORT_TIMBER;
                stone -= PORT_STONE;
                chronicle.log(dayCount, "港口落成");
            }
        }
        if (incomingStone == 0 && quarryLocated && !quarryActive() && timber >= QUARRY_TIMBER) {
            double hours = Math.min(left, QUARRY_HOURS - quarryWork);
            quarryWork += hours;
            left -= hours;
            if (quarryActive()) timber -= QUARRY_TIMBER;
        }
        if (incomingStone == 0 && quarryActive()) {
            double units = Math.min(left / QUARRY_CAPACITY_DIVISOR, Math.max(0, STOCK_LIMIT - stone));
            stone += units;
            left -= units * QUARRY_HOURS_PER_STONE;
        }
        if (forestAvailable) {
            double hours = Math.min(left, Math.max(0, STOCK_LIMIT - timber));
            timber += hours;
            left -= hours;
        }
        return available - left;
    }
    public double foodPoints = 0;    // 饱食度点数库存（入库折算点数，一天结束统一结算）

    /** 满意度 s∈[0,1]，初始硬层 1、软层 0（样例村基础量表）。 */
    public final double[] satisfaction = new double[LayerId.COUNT];
    /** 城市性格 bias ±0.3，只进软层。测试默认 0（确定性）。 */
    public final double[] bias = new double[LayerId.COUNT];

    public final List<BuildingEntry> buildings = new ArrayList<>();
    public int nextBuildingId = 1;

    /** 已解锁手段档位（科技树 V1 = 解锁 DAG，规则数据化）。 */
    public final Set<BuildingKind> unlocked = EnumSet.of(BuildingKind.HOUSE, BuildingKind.WELL);

    public Project activeProject = null;
    /** 住房应急工程和原工地交替施工；让位的一方保留已付款与逐栋交付进度。 */
    public Project deferredProject = null;
    public final List<Project> additionalProjects = new ArrayList<>();

    public List<Project> constructionProjects() {
        if (additionalProjects.isEmpty()) {
            if (activeProject == null) return deferredProject == null ? List.of() : List.of(deferredProject);
            return deferredProject == null ? List.of(activeProject) : List.of(activeProject, deferredProject);
        }
        var projects = new ArrayList<Project>(additionalProjects.size() + 2);
        if (activeProject != null) projects.add(activeProject);
        if (deferredProject != null) projects.add(deferredProject);
        projects.addAll(additionalProjects);
        return projects;
    }

    void completeProject(Project project) {
        if (activeProject == project) activeProject = null;
        else if (deferredProject == project) deferredProject = null;
        else additionalProjects.remove(project);
    }
    public HardEvent hardEvent = null;
    /** Road history remains in the save; only outstanding orders are considered each round. */
    private final LinkedHashMap<Long, RoadOrder> roadOrderIndex = new LinkedHashMap<>();
    private final Set<Long> pendingRoadPayments = new java.util.LinkedHashSet<>();
    private final List<Long> newlyPaidRoads = new ArrayList<>();
    public final java.util.Map<Long, RoadOrder> roadOrders = java.util.Collections.unmodifiableMap(roadOrderIndex);

    public final Chronicle chronicle = new Chronicle();

    /** 物化池：已分配实体的市民 id（≤200 红线在 MC 侧执行）。 */
    public final Set<Integer> materializationPool = new HashSet<>();
    public int nextCitizenId = 0;

    // ---- 工时账（步骤 8 记账，累计值） ----
    public double totalLaborProduced = 0;
    public double totalFarmHours = 0;
    public double totalOpsHours = 0;
    public double totalBuildHours = 0;
    public double lastConstructionCapacity, lastBuildingHours, lastRoadHours;
    public double totalIdleHours = 0;

    /** 事件通道（V1 桩：严冬已接，其余 M3）。 */
    public final List<SimEvent> activeEvents = new ArrayList<>();

    public CityLedger(long seed, CityConfig config) {
        this.config = config;
        this.random = new Random(seed);
        for (int l : LayerId.HARD) satisfaction[l] = 1.0;
        for (int l : LayerId.SOFT) satisfaction[l] = 0.0;
    }

    // ---- 便捷查询 ----

    public int totalBeds() {
        int beds = 0;
        for (BuildingEntry b : buildings)
            if (b.state == BuildingEntry.State.ACTIVE && b.kind == BuildingKind.HOUSE)
                beds += b.bedCount;
        return beds;
    }

    public int pendingBeds() {
        int beds = 0;
        for (BuildingEntry b : buildings)
            if (b.state == BuildingEntry.State.UNDER_CONSTRUCTION && b.kind == BuildingKind.HOUSE)
                beds += b.bedCount;
        return beds;
    }

    public int countPending(BuildingKind kind) {
        int n = 0;
        for (BuildingEntry b : buildings)
            if (b.state == BuildingEntry.State.UNDER_CONSTRUCTION && b.kind == kind) n++;
        return n;
    }

    public int pendingBuildings() {
        int n = 0;
        for (BuildingEntry b : buildings)
            if (b.state == BuildingEntry.State.UNDER_CONSTRUCTION) n++;
        return n;
    }

    /** Older adapters used ACTIVE even before a paid order received a site. */
    public void requireBuildingPlacement(java.util.function.IntPredicate placed) {
        config.deferBuildingActivation = true;
        for (BuildingEntry b : buildings) {
            if ((b.state == BuildingEntry.State.ACTIVE || b.state == BuildingEntry.State.STOPPED) && !placed.test(b.id)) {
                b.state = BuildingEntry.State.UNDER_CONSTRUCTION;
                b.stoppedSince = -1;
            }
        }
    }

    /** V1 projection mode: funded buildings operate independently of world placement.
     * UNDER_CONSTRUCTION entries are already paid orders, not unfinished labor. */
    public void allowVirtualBuildings() {
        config.deferBuildingActivation = false;
        for (BuildingEntry building : buildings) {
            if (building.state == BuildingEntry.State.UNDER_CONSTRUCTION) {
                building.state = BuildingEntry.State.ACTIVE;
                building.stoppedSince = -1;
            }
        }
    }

    public void finishConstruction(BuildingEntry building) {
        if (building.state != BuildingEntry.State.UNDER_CONSTRUCTION) return;
        building.state = BuildingEntry.State.ACTIVE;
        building.builtAtCycle = cycleCount;
        chronicle.log(dayCount, building.kind.displayName + " #" + building.id + " 落成");
    }

    public int coveredBy(BuildingKind kind) {
        int cov = 0;
        for (BuildingEntry b : buildings)
            if (b.state == BuildingEntry.State.ACTIVE && b.kind == kind)
                cov += kind.capacity(config);
        return Math.min(cov, population);
    }

    public int countActive(BuildingKind kind) {
        int n = 0;
        for (BuildingEntry b : buildings)
            if (b.state == BuildingEntry.State.ACTIVE && b.kind == kind) n++;
        return n;
    }

    /** 预置一栋已建成建筑（样例村搭建 / 存量登记指令的无头对应物）。 */
    public BuildingEntry placeExisting(BuildingKind kind, int bedCount) {
        BuildingEntry b = new BuildingEntry(nextBuildingId++, kind);
        b.state = BuildingEntry.State.ACTIVE;
        b.bedCount = (kind == BuildingKind.HOUSE) ? bedCount : 0;
        b.builtAtCycle = cycleCount;
        buildings.add(b);
        return b;
    }

    public double softAvg() {
        double sum = 0;
        for (int l : LayerId.SOFT) sum += satisfaction[l];
        return sum / LayerId.SOFT.length;
    }

    /** 严冬是否进行中。 */
    public boolean winterActive() {
        for (SimEvent e : activeEvents)
            if (e.type == SimEvent.Type.HARSH_WINTER && e.active()) return true;
        return false;
    }

    public double currentFarmEff() {
        double eff = 1.0;
        for (SimEvent e : activeEvents)
            if (e.type == SimEvent.Type.HARSH_WINTER && e.active())
                eff = Math.min(eff, e.farmEff);
        return eff;
    }

    // ---- 人口事件 ----

    /** 物化：给未物化市民分配新 id（id 单调递增，死者 id 永不复用——收藏死亡移出裁决）。 */
    public int materializeOne() {
        int id = nextCitizenId++;
        materializationPool.add(id);
        return id;
    }

    /** 市民死亡（MC 侧死亡事件翻译后进来；收藏栏移出在 MC 侧联动）。 */
    public void killCitizen(int id, String cause) {
        if (!materializationPool.remove(id)) return; // 非物化市民走 decrementPopulation
        population = Math.max(0, population - 1);
        chronicle.log(dayCount, "一名市民死于" + cause);
    }

    /** 户口市民死亡（无个体档案，直接减人口）。 */
    public void decrementPopulation(String cause) {
        population = Math.max(0, population - 1);
        chronicle.log(dayCount, "一名市民死于" + cause);
    }

    void loseResidents(int count, String cause) {
        int lost = Math.min(count, population);
        if (lost == 0) return;
        population -= lost;
        trimMaterialization(population);
        chronicle.log(dayCount, cause + " · " + lost + " 人");
    }

    private void trimMaterialization(int max) {
        if (materializationPool.size() > max) {
            var recent = new java.util.TreeSet<>(materializationPool);
            while (recent.size() > max) materializationPool.remove(recent.pollLast());
        }
    }
}
