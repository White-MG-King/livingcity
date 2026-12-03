package com.livingcity.data;

import citysim.*;
import com.livingcity.warehouse.WarehouseStacks;
import net.minecraft.item.*;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

/** Crosses the actual NBT and ItemStack boundaries, including suspended work and overflow. */
final class CityEconomySaveTest {
    private static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    static void run(){
        var city=new CityData();city.foundCity(new BlockPos(8,64,8));
        var ledger=city.harness().city;ledger.population=8;
        var armor=new ItemStack(Items.DIAMOND_CHESTPLATE);armor.setDamage(137);armor.setCustomName(Text.literal("测试王室装备"));
        var goods=WarehouseStacks.encode(armor);ledger.economy.stock.add(goods);
        ledger.economy.stock.add(new Stockpile.Goods("minecraft:birch_log",1,64,""));
        check(ledger.economy.start(ProductionRecipe.planks("birch",false)),"Processing failed to start");
        ledger.runIndustry(.1);
        var home=ledger.placeExisting(BuildingKind.HOUSE,4);check(ledger.requestBuilding(BuildingKind.HOUSE,home.id),"Upgrade failed to start");
        var tag=city.writeNbt(new NbtCompound());var restored=CityData.fromNbt(tag);
        check(tag.equals(restored.writeNbt(new NbtCompound())),"Economy NBT round trip changed inventory or partial processing");
        var item=WarehouseStacks.decode(restored.harness().city.economy.stock.get(0));
        check(ItemStack.areEqual(armor,item),"Damaged/custom named item changed on load");
        restored.harness().city.runIndustry(.15);
        check(restored.harness().city.economy.stock.count("minecraft:birch_planks")==4,"Partial processing lost its output reservation");
        check(restored.harness().city.activeProject.targetId==home.id&&restored.harness().city.activeProject.targetLevel==2,"Upgrade target lost on load");
        var projection=new CityData();projection.foundCity(new BlockPos(8,64,8));
        var upgradedHome=projection.harness().city.placeExisting(BuildingKind.HOUSE,12);upgradedHome.level=3;
        int unplacedBeforeAnchor = projection.land.development.demand(projection, 0).buildings();
        check(unplacedBeforeAnchor > 0,"Upgrade finishing early dropped the base building space demand");
        projection.setBuildingAnchor(upgradedHome.id,new BlockPos(20,64,8));
        check(projection.land.development.demand(projection, 20).buildings()==unplacedBeforeAnchor-1,"Missing upgrade artwork created a second site for an anchored building");
        var old=new CityData();old.foundCity(new BlockPos(24,64,8));var legacy=old.writeNbt(new NbtCompound());
        var n=legacy.getCompound("ledger");n.remove("economy");n.putInt("schemaVersion",4);n.putDouble("timber",37);n.putDouble("stone",29);n.putDouble("foodPoints",12345);
        var migrated=CityData.fromNbt(legacy);var m=migrated.harness().city;
        check(m.economy.enabled&&m.timber==37&&m.stone==29&&m.foodPoints==12345,"Old balances not migrated exactly once");
        var twice=CityData.fromNbt(migrated.writeNbt(new NbtCompound())).harness().city;
        check(twice.timber==37&&twice.stone==29&&twice.foodPoints==12345,"Migration duplicated stock");
        System.out.println("ECONOMY NBT PASS: metadata, processing reservations, upgrade target and one-time legacy conversion");
    }
}
