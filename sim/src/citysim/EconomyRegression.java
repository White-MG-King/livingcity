package citysim;

import java.util.*;

final class EconomyRegression {
    private static void check(boolean value,String name){RegressionTests.check(value,name,"economy invariant failed");}
    private static CityLedger city(){var c=new CityLedger(1,new CityConfig());c.population=32;c.foodPoints=3000;c.timber=64;c.stone=64;c.enableEconomy();return c;}
    static void run(){
        var stock=new Stockpile();stock.resize(2);
        var tagged=new Stockpile.Goods("minecraft:diamond_chestplate",1,1,"{Damage:7,display:{Name:'royal'}}");
        stock.add(tagged);stock.add(new Stockpile.Goods("minecraft:birch_log",64,64,""));
        var before=stock.save();
        check(!stock.add(new Stockpile.Goods("minecraft:oak_log",1,64,""))&&stock.save().equals(before),"M1 仓满插入原子拒绝，物品数据保留");
        var spill=stock.resize(1);
        check(spill.size()==1&&spill.get(0).item().equals("minecraft:birch_log")&&stock.get(0).equals(tagged),"M2 容量缩水仅移出超额物品");
        var c=city();
        check(c.timber==64&&c.stone==64&&c.foodPoints==3000&&c.economy.stock.capacity()==63,"M3 旧木石与饱食点迁移守恒");
        c.economy.stock.take(c.economy.plankTypes(),64);c.economy.stock.take(CityEconomy.STONE,64);c.economy.refresh(c);
        c.economy.stock.add(new Stockpile.Goods("minecraft:birch_log",1,64,""));
        c.runIndustry(0);check(c.economy.stock.count("minecraft:birch_log")==1&&c.economy.planks()==0,"M4 无工时不产木板");
        c.runIndustry(.1);var state=c.economy.save();
        var resumed=city();resumed.economy.restore(state);resumed.runIndustry(.15);
        check(resumed.economy.stock.count("minecraft:birch_planks")==4&&resumed.economy.stock.count("minecraft:oak_planks")==0&&resumed.economy.work==null,"M5 白桦加工保留木种，分期工时可恢复");
        c=city();var home=c.placeExisting(BuildingKind.HOUSE,4);int id=home.id;
        check(c.requestBuilding(BuildingKind.HOUSE,id),"M6 住宅升级入队");PlannerCycle.payConstruction(c,40);
        int beds=c.totalBeds();double wood=c.timber;
        PlannerCycle.payConstruction(c,0);
        check(home.level==2&&home.id==id&&c.countActive(BuildingKind.HOUSE)==1&&beds==8&&c.totalBeds()==beds&&c.timber==wood,"M7 升级同一建筑，只交付容量差额一次");
        c=city();c.economy.woods=List.of("birch");c.forestAvailable=true;c.quarryLocated=true;c.quarryWork=CityLedger.QUARRY_HOURS;
        c.config.birthChance=c.config.immigrantChance=0;c.config.redlineDays=1000;c.placeExisting(BuildingKind.HOUSE,40);
        for(int i=0;i<1600;i++)PlannerCycle.step(c);
        check(c.countActive(BuildingKind.SAWMILL)>0&&c.countActive(BuildingKind.TRADE_POST)>0&&c.countActive(BuildingKind.MINE)>0,
                "M8 无蓝图城市自动建设加工与陆运设施");
        var energetic=new ProductionRecipe("energy/test",Map.of(),Stockpile.stacks("minecraft:diamond",1,64),1,"test:power",10);
        c=city();c.economy.start(energetic);c.runIndustry(6);
        check(c.economy.stock.count("minecraft:diamond")==0,"M9 自动化未获能源不能输出");
        c.economy.addEnergy("test:power",10);c.runIndustry(1);
        check(c.economy.stock.count("minecraft:diamond")==1,"M10 能源与工时实际结算后产出");
        var route=List.of(new SeaLanes.Cell(0,0),new SeaLanes.Cell(1,0));
        var offer=PortTrade.choose(1,10000,10000,10,List.of(new PortTrade.Supply(1,10,100,route,"sea"),new PortTrade.Supply(2,10,100,route,"land")));
        check(offer!=null&&offer.supply().mode().equals("land"),"M11 海陆报价统一比较到手成本");
        var warehouse=city();var other=warehouse.placeExisting(BuildingKind.WAREHOUSE,0);warehouse.economy.resize(warehouse,other.id);
        for(int i=0;i<70;i++)warehouse.economy.stock.add(new Stockpile.Goods("minecraft:diamond_sword",1,1,"{Damage:"+i+"}"));
        other.state=BuildingEntry.State.RUIN;warehouse.economy.resize(warehouse,other.id);
        long dropped=warehouse.economy.overflow().stream().flatMap(o->o.goods().stream()).mapToLong(Stockpile.Goods::count).sum();
        check(warehouse.economy.stock.used()==63&&dropped>0,"M12 仓库损毁把超额物品移入持久掉落批次");
        var local=new PortTrade.Supply(2,10,100,route,"land");
        var contracted=local.carriedBy(3,0,3);
        var choice=PortTrade.choose(1,10000,10000,10,List.of(local,contracted));
        var voyage=PortTrade.depart(1,1,new PortTrade.Demand(1,1,10,10000L,20),choice,0);
        check(choice.supply().carrier()==3&&choice.rivals()==0&&voyage.carrier()==3&&voyage.freight()<local.freight(),
                "M13 承运报价计入设施效率，不把多个承运商当成多个货物卖家");
        stock=new Stockpile();stock.resize(1);stock.reserve("output",Stockpile.stacks("minecraft:oak_planks",4,64));
        stock.setPlayerSlot(0,new Stockpile.Goods("minecraft:stone",64,64,""));
        boolean blocked=!stock.deliver("output")&&stock.reserved("output");stock.takeSlot(0,64);
        check(blocked&&stock.deliver("output")&&stock.count("minecraft:oak_planks")==4,"M14 玩家填满预留仓位后，成品等待且仅交付一次");
        var royal=city();royal.economy.stock.add(new Stockpile.Goods("minecraft:diamond_chestplate",1,1,""));
        var town=new WarSimulation.Town(1,1,0,List.of(0L),royal);
        var world=new WarSimulation.World(){
            public Collection<WarSimulation.Town> towns(){return List.of(town);}
            public int cityAt(long cell){return 1;}
            public WarTerrain.Ground ground(long cell){return WarTerrain.sample(i->new WarTerrain.Sample(65,"plains",false));}
            public int capital(int nation){return 1;}
            public boolean transferCity(int id,int from,int to){return false;}
        };
        var book=new OfficerBook();book.reconcile(world,List.of(town),0);book.supply(0);var officers=book.save();
        var restoredBook=new OfficerBook();restoredBook.restore(officers,1);restoredBook.reconcile(world,List.of(town),1);restoredBook.supply(1);
        check(restoredBook.save().equipment().equals(officers.equipment())&&officers.equipment().size()==1
                        &&royal.economy.court.stream().filter(p->p.role().equals("KING")).allMatch(p->p.desired().equals(p.held())),
                "M15 王室装备随人物持久保存，重读后不重复制造和消费");
        var emigrants=city();emigrants.economy.stock.take(emigrants.economy.plankTypes(),64);
        emigrants.economy.stock.add(new Stockpile.Goods("minecraft:birch_planks",64,64,""));emigrants.economy.refresh(emigrants);
        var departure=NationExpansion.embark(emigrants);var supplies=departure==null?null:departure.supplies();var colony=city();long oldBirch=colony.economy.stock.count("minecraft:birch_planks");
        if(supplies!=null)NationExpansion.receive(colony,supplies);
        check(supplies!=null&&supplies.lumber().stream().allMatch(g->g.item().equals("minecraft:birch_planks"))
                &&colony.economy.stock.count("minecraft:birch_planks")==oldBirch+supplies.wood(),"M16 拓殖携带具体木种，跨城市转移不变为橡木");
    }
}
