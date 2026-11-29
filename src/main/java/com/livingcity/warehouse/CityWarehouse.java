package com.livingcity.warehouse;

import citysim.BuildingEntry;
import citysim.BuildingKind;
import com.livingcity.data.CityData;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import java.util.*;

/** Persisted entrance bindings and bounded overflow delivery; no chunk-loading requests. */
public final class CityWarehouse {
    private final Map<Long,Integer> cores=new TreeMap<>();
    private final Map<Integer,Long> sites=new TreeMap<>();
    private final Map<Long,Integer> emitted=new TreeMap<>();
    public int building(BlockPos pos){return cores.getOrDefault(pos.asLong(),-1);}
    public boolean active(CityData city,BlockPos pos){int id=building(pos);return city.harness().city.buildings.stream()
            .anyMatch(b->b.id==id&&b.kind==BuildingKind.WAREHOUSE&&b.state==BuildingEntry.State.ACTIVE);}
    public void bind(CityData city,BlockPos pos) {
        if(cores.containsKey(pos.asLong()))return;
        var ledger=city.harness().city;
        var entry=ledger.buildings.stream().filter(b->b.kind==BuildingKind.WAREHOUSE&&b.state==BuildingEntry.State.ACTIVE&&!sites.containsKey(b.id))
                .findFirst().orElseGet(()->ledger.placeExisting(BuildingKind.WAREHOUSE,0));
        cores.put(pos.asLong(),entry.id);sites.put(entry.id,pos.asLong());city.setBuildingAnchor(entry.id,pos);
        ledger.economy.resize(ledger,entry.id);city.markDirty();
    }
    public void breakCore(CityData city,BlockPos pos) {
        Integer id=cores.remove(pos.asLong());if(id==null)return;
        var ledger=city.harness().city;
        for(var entry:ledger.buildings)if(entry.id==id)entry.state=BuildingEntry.State.RUIN;
        city.removeBuildingAnchor(id);
        ledger.economy.resize(ledger,id);
        ledger.chronicle.log(ledger.dayCount,"仓库 #"+id+" 被毁 · 容量缩减，溢出物等待掉落");city.markDirty();
    }
    public void tick(ServerWorld world,CityData city) {
        int remaining=8;
        var economy=city.harness().city.economy;
        for(var batch:economy.overflow()) {
            BlockPos pos=sites.containsKey(batch.building())?BlockPos.fromLong(sites.get(batch.building())):city.townHallPos();
            if(pos==null||world.getChunkManager().getWorldChunk(pos.getX()>>4,pos.getZ()>>4)==null)continue;
            int index=emitted.getOrDefault(batch.id(),0);
            while(index<batch.goods().size()&&remaining>0) {
                var stack=WarehouseStacks.decode(batch.goods().get(index));
                if(stack.isEmpty())break; // Keep unknown mod items in the ledger until their registry returns.
                var item=new net.minecraft.entity.ItemEntity(world,pos.getX()+.5,pos.getY()+.6,pos.getZ()+.5,stack);
                item.setToDefaultPickupDelay();
                if(!world.spawnEntity(item))break;
                emitted.put(batch.id(),++index);remaining--;city.markDirty();
            }
            if(index>=batch.goods().size()){economy.acknowledge(batch.id());emitted.remove(batch.id());city.markDirty();}
            if(remaining==0)return;
        }
    }
    public void write(NbtCompound root) {
        var tag=new NbtCompound();var entrances=new NbtCompound();var places=new NbtCompound();var done=new NbtCompound();
        cores.forEach((pos,id)->entrances.putInt(pos.toString(),id));sites.forEach((id,pos)->places.putLong(id.toString(),pos));
        emitted.forEach((id,index)->done.putInt(id.toString(),index));tag.put("cores",entrances);tag.put("sites",places);tag.put("emitted",done);root.put("warehouse",tag);
    }
    public void read(NbtCompound root) {
        var tag=root.getCompound("warehouse");var entrances=tag.getCompound("cores");var places=tag.getCompound("sites");var done=tag.getCompound("emitted");
        for(String key:entrances.getKeys())cores.put(Long.parseLong(key),entrances.getInt(key));
        for(String key:places.getKeys())sites.put(Integer.parseInt(key),places.getLong(key));
        for(String key:done.getKeys())emitted.put(Long.parseLong(key),done.getInt(key));
    }
}
