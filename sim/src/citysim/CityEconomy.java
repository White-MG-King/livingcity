package citysim;

import java.util.*;

/** Headless item economy. Scalar legacy fields are compatibility views, never a second stockpile. */
public final class CityEconomy {
    public static final String STONE="minecraft:cobblestone", FOOD="minecraft:bread";
    public record Work(String id, ProductionRecipe recipe, double paid) {}
    public record Overflow(long id, int building, List<Stockpile.Goods> goods) {}
    public record Court(int id, String role, double weight, String desired, String held) {}
    public record State(boolean enabled, Stockpile.State stock, double legacyFood, double foodWork,
                        List<String> woods, int woodCursor, Work work, long next, List<Overflow> overflow,
                        Map<String,Long> energy, Map<String,Integer> nutrition, Map<String,ProductionRecipe> plankRecipes) {}
    public record ItemView(int slot,String item,int count,int max,boolean custom) {}
    public record View(int used, int capacity, double legacyFood, String production, List<ItemView> items,
                       List<Court> court, int overflowBatches, double defense) {}
    public final Stockpile stock = new Stockpile();
    public boolean enabled;
    public List<String> woods = List.of("oak","birch");
    public List<Court> court = List.of();
    public Work work;
    private double legacyFood, foodWork;
    private int woodCursor;
    private long next = 1;
    private final List<Overflow> overflow = new ArrayList<>();
    private final Map<String,Long> energy = new TreeMap<>();
    public final Map<String,Integer> nutrition=new TreeMap<>(Map.of(FOOD,5,"minecraft:apple",4,"minecraft:carrot",3,
            "minecraft:baked_potato",5,"minecraft:cooked_beef",8,"minecraft:cooked_porkchop",8));
    public final Map<String,ProductionRecipe> plankRecipes=new TreeMap<>();
    private Set<String> acceptedPlanks,acceptedLogs;
    private String production="等待生产需求";
    public CityEconomy(){for(String wood:ProductionRecipe.WOODS)plankRecipes.put(ProductionRecipe.log(wood),ProductionRecipe.planks(wood,false));}

    public void enable(CityLedger city) {
        if (enabled) { refresh(city); return; }
        double oldFood=city.foodPoints,oldWood=city.timber,oldStone=city.stone;
        enabled = true;
        if (city.countActive(BuildingKind.WAREHOUSE) == 0) city.placeExisting(BuildingKind.WAREHOUSE, 0);
        resize(city,0);
        legacyFood = Math.max(0, oldFood);
        credit(Stockpile.stacks("minecraft:oak_planks", (long)Math.ceil(Math.max(0,oldWood)),64),0);
        credit(Stockpile.stacks(STONE,(long)Math.ceil(Math.max(0,oldStone)),64),0);
        city.unlocked.addAll(List.of(BuildingKind.WAREHOUSE,BuildingKind.TRADE_POST,BuildingKind.CASTLE,BuildingKind.WALL,
                BuildingKind.SAWMILL,BuildingKind.MINE,BuildingKind.SMELTER,BuildingKind.SMITHY));
        refresh(city);
    }
    public void setPlankRecipes(Map<String,ProductionRecipe> recipes){plankRecipes.clear();plankRecipes.putAll(recipes);acceptedPlanks=acceptedLogs=null;}
    public Set<String> plankTypes(){
        if(acceptedPlanks==null){var types=new TreeSet<>(ProductionRecipe.planks());plankRecipes.values().forEach(r->r.outputs().forEach(g->types.add(g.item())));acceptedPlanks=Set.copyOf(types);}return acceptedPlanks;
    }
    public Set<String> logTypes(){if(acceptedLogs==null){var types=new TreeSet<>(ProductionRecipe.logs());types.addAll(plankRecipes.keySet());acceptedLogs=Set.copyOf(types);}return acceptedLogs;}
    public long planks() { return stock.count(plankTypes()); }
    public long stone() { return stock.count(STONE); }
    public double food() { return legacyFood + stock.entries().stream().filter(e->e.goods().data().isEmpty())
            .mapToDouble(e->e.goods().count()*nutrition.getOrDefault(e.goods().item(),0)).sum(); }
    public void refresh(CityLedger city) { if(enabled) { city.timber=planks();city.stone=stone();city.foodPoints=food(); } }
    public void resize(CityLedger city, int source) {
        if (!enabled) return;
        int slots=9;
        for(var building:city.buildings) if(building.kind==BuildingKind.WAREHOUSE && building.state==BuildingEntry.State.ACTIVE)
            slots+=54*building.level;
        slots=Math.min(100000,slots);
        if(stock.capacity()!=slots) queueOverflow(source,stock.resize(slots));
        refresh(city);
    }
    public void queueOverflow(int building,List<Stockpile.Goods> goods) {
        if(!goods.isEmpty())overflow.add(new Overflow(next++,building,List.copyOf(goods)));
    }
    public List<Overflow> overflow() { return List.copyOf(overflow); }
    public void acknowledge(long id) { overflow.removeIf(e->e.id==id); }
    public void credit(List<Stockpile.Goods> goods,int source) {
        for(var g:goods)if(!stock.add(g))queueOverflow(source,List.of(g));
    }
    public void addFood(double points) { legacyFood+=Math.max(0,points); }
    public void setFood(double points){legacyFood=Math.max(0,points);for(var id:nutrition.keySet())stock.take(id,(int)Math.min(Integer.MAX_VALUE,stock.count(id)));}
    public double consumeFood(double points) {
        double need=Math.max(0,points),fromCredit=Math.min(legacyFood,need);
        legacyFood-=fromCredit;need-=fromCredit;
        double supplied=0;
        for(var entry:nutrition.entrySet())if(supplied<need) {
            int quantity=(int)Math.min(stock.count(entry.getKey()),Math.ceil((need-supplied)/entry.getValue()));
            stock.take(entry.getKey(),quantity);supplied+=quantity*(double)entry.getValue();
        }
        if(supplied>need)legacyFood+=supplied-need;
        return fromCredit+Math.min(need,supplied);
    }
    /** Food remains a labor-based agricultural abstraction; its new output is an actual item. */
    public double produceFood(CityLedger city,double hours,double efficiency) {
        if(hours<=0 || food()>=city.population*city.config.satietyPerCitizenPerDay*3.0)return 0;
        double per=5/(city.config.pointsPerWorkHour*efficiency),used=0;
        int maxBatches=Math.min(4096,(int)Math.ceil(hours/per)+1);
        for(int n=0;n<maxBatches && used<hours;n++) {
            if(!stock.canAdd(Stockpile.stacks(FOOD,1,64)))break;
            double paid=Math.min(hours-used,per-foodWork);foodWork+=paid;used+=paid;
            if(foodWork+1e-9>=per){stock.add(new Stockpile.Goods(FOOD,1,64,""));foodWork=0;}else break;
        }
        refresh(city);return used;
    }
    public int costPlanks(CityLedger city,BuildingKind kind) { return BuildingDefinitions.get(kind).planks(); }
    static int constructionGold(BuildingKind kind) { return kind == BuildingKind.CASTLE ? 8 : 0; }

    public boolean pay(CityLedger city, BuildingKind kind) {
        if (!payConstructionMaterials(kind)) return false;
        refresh(city);
        return true;
    }

    /** Building batches refresh projected stock once before road orders are considered. */
    boolean payConstructionMaterials(BuildingKind kind) {
        var definition = BuildingDefinitions.get(kind);
        if (definition == null) return false;
        int wood = definition.planks(), stone = definition.stone(), gold = constructionGold(kind);
        if (wood > 0 && planks() < wood || stone > 0 && stone() < stone
                || gold > 0 && stock.count("minecraft:gold_ingot") < gold) return false;
        if (wood > 0) stock.take(plankTypes(), wood);
        if (stone > 0) stock.take(STONE, stone);
        if (gold > 0) stock.take("minecraft:gold_ingot", gold);
        return true;
    }
    public double runIndustry(CityLedger city,double budget) {
        resize(city,0);
        double remaining=Math.max(0,Math.min(CityLedger.INDUSTRY_HOUR_LIMIT,budget)),initial=remaining;
        if(city.portLocated&&!city.portActive() && planks()>=8&&stone()>=4) {
            double n=Math.min(remaining,CityLedger.PORT_HOURS-city.portWork);city.portWork+=n;remaining-=n;
            if(city.portActive()){stock.take(plankTypes(),8);stock.take(STONE,4);}
        }
        if(city.incomingStone==0&&city.quarryLocated&&!city.quarryActive()&&planks()>=12) {
            double n=Math.min(remaining,CityLedger.QUARRY_HOURS-city.quarryWork);city.quarryWork+=n;remaining-=n;
            if(city.quarryActive())stock.take(plankTypes(),12);
        }
        for(int count=0;count<64&&remaining>1e-9;count++) {
            if(work==null) {
                var recipe=selectRecipe(city);if(recipe==null)break;
                if(!start(recipe)){production="仓储空间或加工原料不足";break;}
            }
            var recipe=work.recipe;
            if(recipe.energyCost()>0 && energy.getOrDefault(recipe.energy(),0L)<recipe.energyCost()) { production="等待已到账能源";break; }
            double paid=Math.min(remaining,recipe.hours()-work.paid);remaining-=paid;
            work=new Work(work.id,recipe,work.paid+paid);
            production=recipe.id()+" · "+String.format(java.util.Locale.ROOT,"%.2f/%.2f 工时",work.paid,recipe.hours());
            if(work.paid+1e-9<recipe.hours())break;
            if(!stock.deliver(work.id)){production="成品等待仓储空间";break;}
            if(recipe.energyCost()>0)energy.merge(recipe.energy(),-recipe.energyCost(),Long::sum);
            work=null;
        }
        refresh(city);return initial-remaining;
    }
    public boolean start(ProductionRecipe recipe) {
        if(work!=null)return false;
        var snapshot=stock.save();
        for(var e:recipe.inputs().entrySet()) {
            var accepted=e.getKey().equals("@planks")?plankTypes():e.getKey().equals("@logs")?logTypes():Set.of(e.getKey());
            if(!stock.take(accepted,e.getValue())){stock.restore(snapshot);return false;}
        }
        String id="processing/"+(next++);
        if(!stock.reserve(id,recipe.outputs())){stock.restore(snapshot);return false;}
        work=new Work(id,recipe,0);return true;
    }
    public void addEnergy(String type,long amount) {
        if(amount<0 || amount>1_000_000_000L)throw new IllegalArgumentException("Invalid energy amount");
        energy.merge(type,amount,Math::addExact);
    }
    private ProductionRecipe make(String id,Map<String,Integer> in,String out,int amount,double hours) {
        return new ProductionRecipe(id,in,Stockpile.stacks(out,amount,out.endsWith("_helmet")||out.endsWith("_chestplate")?1:64),hours,"",0);
    }
    private ProductionRecipe selectRecipe(CityLedger city) {
        BuildingKind kind=city.activeProject==null?BuildingKind.HOUSE:city.activeProject.kind;
        var def=BuildingDefinitions.get(kind);
        long woodTarget=Math.max(32,def==null?32:def.planks()+16),stoneTarget=Math.max(64,def==null?64:def.stone()+8);
        if(planks()<woodTarget) {
            for(var entry:plankRecipes.entrySet())if(stock.count(entry.getKey())>0) {
                var recipe=entry.getValue();
                return city.countActive(BuildingKind.SAWMILL)==0?recipe:new ProductionRecipe(recipe.id(),recipe.inputs(),recipe.outputs(),recipe.hours()/5,recipe.energy(),recipe.energyCost());
            }
            if(city.forestAvailable&&!woods.isEmpty()) {
                String wood=woods.get(Math.floorMod(woodCursor++,woods.size()));
                return make("采集/"+wood,Map.of(),ProductionRecipe.log(wood),1,1);
            }
        }
        if(city.quarryActive()&&city.incomingStone==0&&stone()<stoneTarget)return make("采石",Map.of(),STONE,1,2);
        boolean iron=city.countActive(BuildingKind.MINE)>0,smelt=city.countActive(BuildingKind.SMELTER)>0,smith=city.countActive(BuildingKind.SMITHY)>0;
        String target=court.stream().filter(c->!c.desired.equals(c.held)).sorted(Comparator.comparingDouble(Court::weight).reversed())
                .map(Court::desired).findFirst().orElse("");
        if(kind==BuildingKind.CASTLE||target.contains("golden")) {
            if(smelt&&stock.count("minecraft:raw_gold")>0&&stock.count("minecraft:charcoal")>0&&stock.count("minecraft:gold_ingot")<16)
                return make("冶炼/黄金",Map.of("minecraft:raw_gold",1,"minecraft:charcoal",1),"minecraft:gold_ingot",1,1);
            if(iron&&stock.count("minecraft:raw_gold")<16&&stock.count("minecraft:gold_ingot")<16)return make("采矿/金矿",Map.of(),"minecraft:raw_gold",1,12);
        }
        if(target.contains("diamond")&&iron&&stock.count("minecraft:diamond")<8)return make("采矿/钻石",Map.of(),"minecraft:diamond",1,60);
        if(smith&&!target.isEmpty()&&stock.count(target)==0) {
            if(target.contains("diamond")&&stock.count("minecraft:diamond")>=8)return make("制作/王室胸甲",Map.of("minecraft:diamond",8),target,1,16);
            if(target.contains("golden")&&stock.count("minecraft:gold_ingot")>=5)return make("制作/市长头盔",Map.of("minecraft:gold_ingot",5),target,1,8);
        }
        if(smelt&&stock.count("minecraft:charcoal")<8&&stock.count(logTypes())>0)
            return make("烧炭",Map.of("@logs",1),"minecraft:charcoal",1,1);
        if(iron&&stock.count("minecraft:raw_iron")<16&&stock.count("minecraft:iron_ingot")<16)return make("采矿/铁矿",Map.of(),"minecraft:raw_iron",1,3);
        if(smelt&&stock.count("minecraft:raw_iron")>0&&stock.count("minecraft:charcoal")>0&&stock.count("minecraft:iron_ingot")<16)
            return make("冶炼/铁材",Map.of("minecraft:raw_iron",1,"minecraft:charcoal",1),"minecraft:iron_ingot",1,1);
        if(city.forestAvailable&&stock.count(logTypes())<16&&!woods.isEmpty())return make("储备原木",Map.of(),ProductionRecipe.log(woods.get(0)),1,1);
        production="当前生产储备已满足";return null;
    }
    public MeansSelection.Candidate choice(CityLedger city,Thermometer.Snapshot snap) {
        if(!enabled||city.population<=0)return null;
        double occupied=(double)stock.used()/Math.max(1,stock.capacity());
        int foodSlots=(int)Math.ceil(Math.max(0,city.population*city.config.satietyPerCitizenPerDay*2.0-legacyFood)/320);
        boolean storage=occupied>=.75 || stock.capacity()<foodSlots+12 || work!=null && work.paid>=work.recipe.hours();
        if(storage&&stock.capacity()<100000)return candidate(city,BuildingKind.WAREHOUSE,10000);
        if(snap.hardLayer>=0)return null;
        if(city.population>=16&&city.countActive(BuildingKind.SAWMILL)==0)return candidate(city,BuildingKind.SAWMILL,15);
        if(city.population>=16&&city.countActive(BuildingKind.TRADE_POST)==0)return candidate(city,BuildingKind.TRADE_POST,12);
        if(city.population>=24&&city.countActive(BuildingKind.MINE)==0)return candidate(city,BuildingKind.MINE,14);
        if(city.population>=24&&city.countActive(BuildingKind.SMELTER)==0)return candidate(city,BuildingKind.SMELTER,13);
        if(city.population>=32&&city.countActive(BuildingKind.SMITHY)==0)return candidate(city,BuildingKind.SMITHY,12);
        if(city.population>=32&&!court.isEmpty()&&city.countActive(BuildingKind.CASTLE)==0)return candidate(city,BuildingKind.CASTLE,20);
        int segments=Math.min(32,Math.max(0,city.population/24));
        if(city.countActive(BuildingKind.WALL)<segments)return candidate(city,BuildingKind.WALL,8);
        return null;
    }
    private MeansSelection.Candidate candidate(CityLedger city,BuildingKind kind,double weight) {
        double cost=kind.buildHours(city.config)/city.config.lifespanCycles+kind.maintPerCycle(city.config);
        return new MeansSelection.Candidate(kind,kind.primaryLayer(),1,cost,cost,weight);
    }
    public double defense(CityLedger city) {
        return Math.min(.6,city.buildings.stream().filter(b->b.state==BuildingEntry.State.ACTIVE&&BuildingDefinitions.exists(b.kind))
                .mapToDouble(b->BuildingDefinitions.get(b.kind).defense()*b.level).sum());
    }
    public String production() { return production; }
    public View status(CityLedger city) { return new View(stock.used(), stock.capacity(), legacyFood, production,
            List.of(), List.copyOf(court), overflow.size(), defense(city)); }

    public View view(CityLedger city) { return new View(stock.used(),stock.capacity(),legacyFood,production,stock.entries().stream().limit(54)
            .map(e->new ItemView(e.index(),e.goods().item(),e.goods().count(),e.goods().max(),!e.goods().data().isEmpty())).toList(),court,overflow.size(),defense(city)); }
    public State save() { return new State(enabled,stock.save(),legacyFood,foodWork,woods,woodCursor,work,next,List.copyOf(overflow),Map.copyOf(energy),Map.copyOf(nutrition),Map.copyOf(plankRecipes)); }
    public void restore(State state) {
        if(state==null)return;
        if(!Double.isFinite(state.legacyFood)||state.legacyFood<0||state.next<1||state.overflow==null||state.overflow.size()>100000)
            throw new IllegalArgumentException("Invalid economy state");
        enabled=state.enabled;stock.restore(state.stock);legacyFood=state.legacyFood;foodWork=state.foodWork;
        woods=List.copyOf(state.woods);woodCursor=state.woodCursor;work=state.work;next=state.next;
        overflow.clear();overflow.addAll(state.overflow);energy.clear();if(state.energy!=null)energy.putAll(state.energy);
        if(state.nutrition!=null){nutrition.clear();nutrition.putAll(state.nutrition);}
        if(state.plankRecipes!=null)setPlankRecipes(state.plankRecipes);
        if(work!=null&&!stock.reserved(work.id))throw new IllegalArgumentException("Processing output reservation missing");
    }
}
