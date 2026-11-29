package com.livingcity.warehouse;

import com.livingcity.data.CityData;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.*;
import net.minecraft.screen.slot.*;
import net.minecraft.util.math.BlockPos;

/** Vanilla slot transactions run against a fresh page and commit before another server action can run. */
public final class WarehouseScreenHandler extends ScreenHandler {
    private final SimpleInventory page=new SimpleInventory(54);
    private final PropertyDelegate properties=new ArrayPropertyDelegate(3);
    private final CityData city;
    private final BlockPos origin;
    private boolean clicking;
    private long revision=-1;
    private int shownPage=-1;
    public WarehouseScreenHandler(int id,PlayerInventory player){this(id,player,null,null);}
    public WarehouseScreenHandler(int id,PlayerInventory player,CityData city,BlockPos origin) {
        super(WarehouseScreens.TYPE,id);this.city=city;this.origin=origin;
        for(int row=0;row<6;row++)for(int column=0;column<9;column++) {
            final int index=row*9+column;
            addSlot(new Slot(page,index,8+18*column,18+18*row){
                @Override public boolean canInsert(ItemStack stack){
                    if(pageNumber()*54+index>=capacity()||!WarehouseStacks.canEncode(stack))return false;
                    return city==null||city.harness().city.economy.stock.get(pageNumber()*54+index)==null||!getStack().isEmpty();
                }
            });
        }
        for(int row=0;row<3;row++)for(int column=0;column<9;column++)addSlot(new Slot(player,column+row*9+9,8+18*column,140+18*row));
        for(int column=0;column<9;column++)addSlot(new Slot(player,column,8+18*column,198));
        addProperties(properties);refreshPage();
    }
    public int pageNumber(){return properties.get(0);}
    public int pages(){return Math.max(1,properties.get(1));}
    public int capacity(){return properties.get(2);}
    private void refreshPage(){
        if(city==null)return;
        var stock=city.harness().city.economy.stock;
        if(revision==stock.revision()&&shownPage==pageNumber())return;
        properties.set(1,Math.max(1,(stock.capacity()+53)/54));properties.set(0,Math.min(pageNumber(),pages()-1));properties.set(2,stock.capacity());
        for(int i=0;i<54;i++)page.setStack(i,WarehouseStacks.decode(stock.get(pageNumber()*54+i)));
        revision=stock.revision();shownPage=pageNumber();
    }
    @Override public void onSlotClick(int slot,int button,SlotActionType type,PlayerEntity player) {
        if(city==null){super.onSlotClick(slot,button,type,player);return;}
        if(!canUse(player))return;
        refreshPage();clicking=true;
        var before=java.util.stream.IntStream.range(0,54).mapToObj(i->page.getStack(i).copy()).toList();
        try {super.onSlotClick(slot,button,type,player);}
        finally {
            var stock=city.harness().city.economy.stock;
            for(int i=0;i<54;i++)if(pageNumber()*54+i<stock.capacity()&&!ItemStack.areEqual(before.get(i),page.getStack(i)))
                stock.setPlayerSlot(pageNumber()*54+i,WarehouseStacks.encode(page.getStack(i)));
            city.harness().city.economy.refresh(city.harness().city);city.markDirty();clicking=false;
        }
    }
    @Override public void sendContentUpdates(){if(!clicking)refreshPage();super.sendContentUpdates();}
    @Override public boolean onButtonClick(PlayerEntity player,int button){
        if(city==null||!canUse(player)||(button!=0&&button!=1))return false;
        properties.set(0,Math.max(0,Math.min(pages()-1,pageNumber()+(button==0?-1:1))));refreshPage();sendContentUpdates();return true;
    }
    @Override public ItemStack quickMove(PlayerEntity player,int index) {
        if(index<0||index>=slots.size())return ItemStack.EMPTY;
        var slot=slots.get(index);if(!slot.hasStack())return ItemStack.EMPTY;
        var original=slot.getStack();var copy=original.copy();
        if(index<54){if(!insertItem(original,54,90,true))return ItemStack.EMPTY;}
        else if(!insertItem(original,0,54,false))return ItemStack.EMPTY;
        if(original.isEmpty())slot.setStack(ItemStack.EMPTY);else slot.markDirty();return copy;
    }
    @Override public boolean canUse(PlayerEntity player){return city==null||origin!=null&&city.warehouse.active(city,origin)
            &&player.squaredDistanceTo(origin.getX()+.5,origin.getY()+.5,origin.getZ()+.5)<=64
            &&player.getWorld().getBlockState(origin).isOf(com.livingcity.block.LivingCityBlocks.WAREHOUSE);}
}
