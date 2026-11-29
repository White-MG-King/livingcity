package com.livingcity.warehouse;

import citysim.*;
import com.livingcity.block.LivingCityBlocks;
import com.livingcity.data.*;
import com.mojang.authlib.GameProfile;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.block.Blocks;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.*;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.*;
import java.util.*;

/** Optional isolated-server probe; packaged only by the runtime probe init script. */
public final class WarehouseRuntimeProbe implements ModInitializer {
    private int ticks;
    private CityData remoteCity;
    private BlockPos remotePos;
    private static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    @Override public void onInitialize(){ServerTickEvents.END_SERVER_TICK.register(server->{ticks++;
        if(ticks==10){var world=server.getOverworld();world.getChunk(new BlockPos(8200,80,8200));world.setChunkForced(512,512,true);return;}
        if(ticks!=20&&ticks!=35)return;
        try{if(ticks==20)run(server);else if(remoteCity!=null){finishRemote(server);System.out.println("WAREHOUSE RUNTIME ALL PASS");}}
        catch(Throwable failure){System.out.println("WAREHOUSE RUNTIME FAILURE: "+failure);failure.printStackTrace();}
    });}
    private void run(MinecraftServer server){
        var world=server.getOverworld();var registry=CityRegistry.get(server);
        var hall=new BlockPos(8200,80,8200);world.getChunk(hall);
        var city=registry.found(hall);check(city!=null,"City not founded");city.clock().setSpeed(0);
        var a=hall.east(2);var b=hall.east(3);
        world.setBlockState(a,LivingCityBlocks.WAREHOUSE.getDefaultState());
        world.setBlockState(b,LivingCityBlocks.WAREHOUSE.getDefaultState());
        check(city.warehouse.active(city,a)&&city.warehouse.active(city,b),"Entrance not bound");
        var ledger=city.harness().city;var stock=ledger.economy.stock;check(stock.capacity()==117,"Duplicate or missing warehouse capacity");
        clear(stock);
        var p=new ServerPlayerEntity(server,world,new GameProfile(UUID.randomUUID(),"WarehouseProbe"));
        var q=new ServerPlayerEntity(server,world,new GameProfile(UUID.randomUUID(),"WarehouseProbe2"));
        p.refreshPositionAndAngles(a.getX()+.5,80,a.getZ()+.5,0,0);q.refreshPositionAndAngles(b.getX()+.5,80,b.getZ()+.5,0,0);
        var armor=new ItemStack(Items.DIAMOND_CHESTPLATE);armor.setDamage(173);armor.setCustomName(Text.literal("王室存取测试"));
        p.getInventory().setStack(0,armor.copy());
        net.minecraft.screen.ScreenHandler first=new WarehouseScreenHandler(1,p.getInventory(),city,a);
        net.minecraft.screen.ScreenHandler second=new WarehouseScreenHandler(2,q.getInventory(),city,b);
        first.onSlotClick(81,0,SlotActionType.QUICK_MOVE,p);
        check(p.getInventory().getStack(0).isEmpty()&&ItemStack.areEqual(armor,WarehouseStacks.decode(stock.get(0))),"Deposit lost metadata or duplicated item");
        second.onSlotClick(0,0,SlotActionType.QUICK_MOVE,q);
        check(stock.used()==0&&ItemStack.areEqual(armor,q.getInventory().getStack(8)),"Second entrance did not share the stockpile");
        second.onSlotClick(89,0,SlotActionType.QUICK_MOVE,q);
        first.sendContentUpdates();check(ItemStack.areEqual(armor,first.getSlot(0).getStack()),"Open entrance failed to receive another entrance's changes");
        check(first.onButtonClick(p,1)&&second.onButtonClick(q,1),"Pagination rejected");
        p.getInventory().setStack(0,new ItemStack(Items.BIRCH_LOG,32));first.onSlotClick(81,0,SlotActionType.QUICK_MOVE,p);
        check(stock.get(54)!=null&&stock.get(54).count()==32,"Second page was not committed to the shared slots");
        first.onSlotClick(0,0,SlotActionType.PICKUP,p);second.onSlotClick(0,0,SlotActionType.PICKUP,q);
        check(p.getInventory().getStack(0).isEmpty()&&p.currentScreenHandler!=first&&first.getCursorStack().getCount()==32
                &&second.getCursorStack().isEmpty()&&stock.get(54)==null,"Stale second viewer duplicated the same stack");
        System.out.println("WAREHOUSE RUNTIME PASS: native shift-click, metadata, shared entrances, pagination and stale-viewer transactions");

        clear(stock);CityRecipes.apply(world,city);
        var recipe=ledger.economy.plankRecipes.get("minecraft:birch_log");
        check(recipe!=null&&recipe.outputs().get(0).count()==6,"Datapack plank recipe override was not read");
        stock.add(new Stockpile.Goods("minecraft:birch_log",1,64,""));check(ledger.economy.start(recipe),"Recipe did not start");ledger.runIndustry(.25);
        check(stock.count("minecraft:birch_planks")==6,"Crafting recipe yield not respected");
        System.out.println("WAREHOUSE RUNTIME PASS: real server recipe manager honors datapack plank yield");

        clear(stock);for(int i=0;i<70;i++)stock.add(WarehouseStacks.encode(sword(i)));
        world.setBlockState(b,Blocks.AIR.getDefaultState());check(stock.capacity()==63&&overflow(city)==7,"Destroying one entrance did not shrink capacity exactly");
        var saved=save(registry);var reloadedRegistry=CityRegistry.read(saved);
        world.getPersistentStateManager().set(CityData.ID,reloadedRegistry);var restored=reloadedRegistry.byId(city.id);
        check(overflow(restored)==7&&restored.warehouse.active(restored,a)&&!restored.warehouse.active(restored,b),"Overflow or entrance state lost on NBT reload");
        var box=new Box(b).expand(3);int before=world.getEntitiesByClass(ItemEntity.class,box,e->true).size();
        restored.warehouse.tick(world,restored);restored.warehouse.tick(world,restored);
        int dropped=world.getEntitiesByClass(ItemEntity.class,box,e->true).size()-before;
        check(overflow(restored)==0&&dropped==7,"Overflow delivery duplicated or lost items: pending="+overflow(restored)+", entities="+dropped);
        var remote=new BlockPos(100008,80,100008);restored.warehouse.bind(restored,remote);
        var remoteStock=restored.harness().city.economy.stock;clear(remoteStock);
        for(int i=0;i<70;i++)remoteStock.add(WarehouseStacks.encode(sword(i)));
        restored.warehouse.breakCore(restored,remote);
        reloadedRegistry=CityRegistry.read(save(reloadedRegistry));world.getPersistentStateManager().set(CityData.ID,reloadedRegistry);restored=reloadedRegistry.byId(city.id);
        check(world.getChunkManager().getWorldChunk(remote.getX()>>4,remote.getZ()>>4)==null,"Remote fixture unexpectedly loaded");
        restored.warehouse.tick(world,restored);
        check(overflow(restored)==7&&world.getChunkManager().getWorldChunk(remote.getX()>>4,remote.getZ()>>4)==null,"Pending overflow forced chunk loading or disappeared");
        remoteCity=restored;remotePos=remote;world.setChunkForced(remote.getX()>>4,remote.getZ()>>4,true);world.getChunk(remote);
    }
    private void finishRemote(MinecraftServer server){
        var world=server.getOverworld();remoteCity.warehouse.tick(world,remoteCity);
        var box=new Box(remotePos.getX()-3,world.getBottomY(),remotePos.getZ()-3,remotePos.getX()+4,world.getTopY(),remotePos.getZ()+4);
        check(overflow(remoteCity)==0&&world.getEntitiesByClass(ItemEntity.class,box,e->true).size()==7,"Deferred remote overflow not delivered exactly once on load");
        System.out.println("WAREHOUSE RUNTIME PASS: destruction, NBT reload, exact excess drops and no remote chunk loading");
    }
    private static ItemStack sword(int damage){var stack=new ItemStack(Items.DIAMOND_SWORD);stack.setDamage(damage);return stack;}
    private static NbtCompound save(net.minecraft.world.PersistentState state){return state.writeNbt(new NbtCompound());}
    private static void clear(Stockpile stock){for(var entry:stock.entries())stock.takeSlot(entry.index(),entry.goods().count());}
    private static long overflow(CityData city){return city.harness().city.economy.overflow().stream().flatMap(o->o.goods().stream()).mapToLong(Stockpile.Goods::count).sum();}
}
