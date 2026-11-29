package com.livingcity.block;

import com.livingcity.data.CityRegistry;
import net.minecraft.block.*;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.server.world.ServerWorld;

/** A registered functional entrance; no building blueprint or ticking block entity is required. */
public final class WarehouseBlock extends Block {
    public WarehouseBlock(Settings settings){super(settings);}
    @Override public void onBlockAdded(BlockState state,World world,BlockPos pos,BlockState old,boolean notify){
        super.onBlockAdded(state,world,pos,old,notify);
        if(!old.isOf(this)&&world instanceof ServerWorld sw&&sw==sw.getServer().getOverworld()) {
            var city=CityRegistry.get(sw.getServer()).owner(pos);if(city!=null&&city.isFounded())city.warehouse.bind(city,pos);
        }
    }
    @Override public void onStateReplaced(BlockState state,World world,BlockPos pos,BlockState replacement,boolean moved){
        if(!replacement.isOf(this)&&world instanceof ServerWorld sw&&sw==sw.getServer().getOverworld()) {
            var city=CityRegistry.get(sw.getServer()).owner(pos);if(city!=null)city.warehouse.breakCore(city,pos);
        }
        super.onStateReplaced(state,world,pos,replacement,moved);
    }
    @Override public net.minecraft.util.ActionResult onUse(BlockState state,World world,BlockPos pos,net.minecraft.entity.player.PlayerEntity player,
            net.minecraft.util.Hand hand,net.minecraft.util.hit.BlockHitResult hit){
        if(world.isClient)return net.minecraft.util.ActionResult.SUCCESS;
        if(!(world instanceof ServerWorld sw)||sw!=sw.getServer().getOverworld())return net.minecraft.util.ActionResult.PASS;
        var city=CityRegistry.get(sw.getServer()).owner(pos);
        if(city==null||!city.warehouse.active(city,pos)){player.sendMessage(net.minecraft.text.Text.literal("此仓库尚未登记，请在城市领土内放置"),true);return net.minecraft.util.ActionResult.CONSUME;}
        player.openHandledScreen(new net.minecraft.screen.SimpleNamedScreenHandlerFactory((id,inventory,user)->
                new com.livingcity.warehouse.WarehouseScreenHandler(id,inventory,city,pos.toImmutable()),net.minecraft.text.Text.literal("城市 #"+city.id+" · 共享仓库")));
        return net.minecraft.util.ActionResult.CONSUME;
    }
}
