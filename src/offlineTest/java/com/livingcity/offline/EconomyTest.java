package com.livingcity.offline;
import citysim.*;
import net.minecraft.nbt.NbtCompound;
public final class EconomyTest {
 static void check(boolean x,String message){if(!x)throw new AssertionError(message);}
 static OfflineWorld fixture(){
  var w=new OfflineWorld(1,false,true);for(int x=-5;x<=-1;x++)for(int z=-1;z<=4;z++)w.sample(CityFrontier.key(x,z));
  w.changeLayer(null);w.found(-3,0);w.found(-3,2);w.found(-4,0);
  for(var t:w.towns){t.sim.city.population=32;t.sim.city.placeExisting(BuildingKind.TRADE_POST,0);}
  w.towns.get(2).sim.city.buildings.stream().filter(b->b.kind==BuildingKind.TRADE_POST).forEach(b->b.level=3);
  w.towns.get(1).sim.city.addStone(100);w.towns.get(0).sim.city.requestBuilding(BuildingKind.CASTLE,-1);
  return w;
 }
 static long money(OfflineWorld w){return w.towns.stream().mapToLong(t->t.coins).sum()+w.market.active.values().stream().mapToLong(v->v.price()+v.freight()).sum();}
 public static void main(String[] args){
  net.minecraft.SharedConstants.createGameVersion();net.minecraft.Bootstrap.initialize();
  var w=fixture();long total=money(w);w.market.advance(w);check(w.market.active.size()==1,"No land procurement");
  var v=w.market.active.values().iterator().next();check(v.carrier()==3&&v.mode().equals("land"),"Efficient third carrier not selected");
  check(money(w)==total&&w.towns.get(2).sim.city.transportDuty==2,"Escrow or carrier labor not conserved");
  w.landSettings=new LandSuitability.Settings(.25,96,.7,2,5,4,.9);
  var saved=OfflineCheckpoint.write(w);var restored=OfflineCheckpoint.read(saved);check(restored.market.active.get(v.id()).equals(v),"Carrier or preparation lost in checkpoint");
  check(restored.landSettings.equals(w.landSettings),"Land thresholds lost in checkpoint");
  w=restored;w.cycle=v.arrival();w.market.advance(w);
  check(w.market.active.isEmpty()&&w.towns.get(0).sim.city.stone==8&&w.towns.get(1).sim.city.stone==92&&money(w)==total,"Arrival lost goods or freight");
  check(w.towns.get(2).coins==OfflineMarket.INITIAL_COINS+v.freight()&&w.towns.get(2).sim.city.transportDuty==0,"Freight not paid exactly to carrier");
  long settled=money(w);w.market.advance(w);check(money(w)==settled&&w.market.history.size()==1,"Delivery repeated");
  w=fixture();w.market.advance(w);w.towns.get(0).sim.city.activeProject=null;w.towns.get(2).sim.city.buildings.stream().filter(b->b.kind==BuildingKind.TRADE_POST).forEach(b->b.state=BuildingEntry.State.RUIN);
  w.market.advance(w);check(w.market.active.isEmpty()&&money(w)==total&&w.towns.get(1).sim.city.stone==100&&w.towns.get(0).sim.city.stone==0,"Cancellation lost cargo or refund");
  w=fixture();w.market.advance(w);v=w.market.active.values().iterator().next();var stock=w.towns.get(0).sim.city.economy.stock;
  for(int i=0;i<stock.capacity();i++)stock.setPlayerSlot(i,new Stockpile.Goods("minecraft:diamond_sword",1,1,"{Damage:"+i+"}"));
  w.cycle=v.arrival();w.market.advance(w);check(w.market.active.size()==1&&w.market.history.isEmpty(),"Full warehouse failed to retain incoming delivery");
  w=OfflineCheckpoint.read(OfflineCheckpoint.write(w));check(w.market.active.size()==1,"Overdue blocked contract turned into history on reload");
  w.towns.get(0).sim.city.economy.stock.takeSlot(0,1);w.market.advance(w);
  check(w.market.active.isEmpty()&&money(w)==total&&w.towns.get(0).sim.city.stone==8,"Blocked delivery did not resume once space freed");
  System.out.println("OFFLINE ECONOMY PASS: carrier selection, escrow and cargo conservation, crew, preparation checkpoint, cancellation, blocked arrival persistence");
  // Production needs room for the new pre-investment lot requirement. Keep the small freight fixture unchanged.
  var townWorld=new OfflineWorld(1,false,true);
  for(int x=-24;x<=-1;x++)for(int z=-14;z<=14;z++)townWorld.sample(CityFrontier.key(x,z));
  townWorld.changeLayer(null);townWorld.found(-5,-8);townWorld.found(-12,0);townWorld.found(-5,8);
  for(var t:townWorld.towns){t.sim.city.population=32;t.sim.city.activeProject=null;t.sim.city.config.birthChance=t.sim.city.config.immigrantChance=0;t.sim.city.config.redlineDays=1000;
   t.sim.city.placeExisting(BuildingKind.TRADE_POST,0);if(t.id==3)t.sim.city.buildings.stream().filter(b->b.kind==BuildingKind.TRADE_POST).forEach(b->b.level=3);
   t.sim.city.forestAvailable=true;t.sim.city.quarryLocated=true;t.sim.city.quarryWork=CityLedger.QUARRY_HOURS;t.sim.city.addTimber(64);t.sim.city.addStone(64);t.sim.city.addFood(100000);t.sim.city.placeExisting(BuildingKind.HOUSE,40);}
  for(int i=0;i<2000;i++){
   townWorld.step();
   if(i==100){
    var interrupted=OfflineCheckpoint.read(OfflineCheckpoint.write(townWorld));
    for(int t=0;t<townWorld.towns.size();t++)
     check(townWorld.towns.get(t).preparedPlots.equals(interrupted.towns.get(t).preparedPlots),"Offline lot reservation lost on reload");
   }
  }
  check(townWorld.towns.stream().allMatch(t->t.sim.city.countActive(BuildingKind.SMITHY)>0&&t.sim.city.countActive(BuildingKind.CASTLE)>0),"Automatic noble production chain stalled: "+townWorld.towns.stream().map(t->{
   var l=t.sim.city;var project=l.activeProject;
   return "city "+t.id+", land "+t.chunks.size()+", sites "+t.buildings.size()+", lots "+t.lots.size()+", mapFull "+t.mapFull
       +", population "+l.population+", buildings "+l.buildings.stream().map(b->b.kind.toString()).toList()
       +", project "+(project==null?null:project.kind+" "+project.paidHours+" "+project.reservedBuildingId);
  }).toList());
  check(townWorld.war.view().officers().stream().anyMatch(o->o.role()==OfficerBook.Role.KING&&!o.equipment().isEmpty()),"King's equipment demand never fulfilled");
  var copied=OfflineCheckpoint.read(OfflineCheckpoint.write(townWorld));
  check(copied.war.view().officers().stream().anyMatch(o->o.role()==OfficerBook.Role.KING&&!o.equipment().isEmpty()),"Officer equipment lost through offline checkpoint");
  for(int i=0;i<30;i++){townWorld.step();copied.step();}
  for(int i=0;i<townWorld.towns.size();i++){var a=townWorld.towns.get(i).sim.city;var b=copied.towns.get(i).sim.city;
   check(a.economy.save().equals(b.economy.save())&&a.totalBeds()==b.totalBeds(),"Economic continuation drift after reload");}
  System.out.println("OFFLINE ECONOMY PASS: 3 cities build industry and castles, equip their kings, and continue deterministically after reload");
 }
}

