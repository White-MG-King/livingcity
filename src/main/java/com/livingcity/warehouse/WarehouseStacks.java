package com.livingcity.warehouse;

import citysim.Stockpile.Goods;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;

/** The only boundary between opaque headless item metadata and real Minecraft stacks. */
public final class WarehouseStacks {
    public static boolean canEncode(ItemStack stack){try{encode(stack);return true;}catch(IllegalArgumentException tooLarge){return false;}}
    public static Goods encode(ItemStack stack) {
        if(stack.isEmpty())return null;
        return new Goods(Registries.ITEM.getId(stack.getItem()).toString(),stack.getCount(),stack.getMaxCount(),
                stack.hasNbt()?stack.getNbt().toString():"");
    }
    public static ItemStack decode(Goods goods) {
        if(goods==null)return ItemStack.EMPTY;
        var id=Identifier.tryParse(goods.item());
        if(id==null||!Registries.ITEM.containsId(id))return ItemStack.EMPTY;
        var stack=new ItemStack(Registries.ITEM.get(id),goods.count());
        try { if(!goods.data().isEmpty())stack.setNbt(StringNbtReader.parse(goods.data())); }
        catch(com.mojang.brigadier.exceptions.CommandSyntaxException error){throw new IllegalArgumentException("Invalid warehouse item metadata",error);}
        return stack;
    }
    private WarehouseStacks(){}
}
