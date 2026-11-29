package com.livingcity.warehouse;

import citysim.*;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.recipe.RecipeType;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import java.util.*;

/** Read crafting recipes once per world; headless cities receive immutable processing cards. */
public final class CityRecipes {
    private record Catalog(Map<String,ProductionRecipe> planks,Map<String,Integer> food,Set<Integer> configured) {}
    private static final Map<net.minecraft.server.MinecraftServer,Catalog> WORLDS=new WeakHashMap<>();
    public static void invalidate(net.minecraft.server.MinecraftServer server){WORLDS.remove(server);}
    public static void apply(ServerWorld world,com.livingcity.data.CityData city) {
        var catalog=WORLDS.computeIfAbsent(world.getServer(),server->read(world));
        if(!city.isFounded()||!catalog.configured.add(city.id))return;
        var economy=city.harness().city.economy;
        economy.setPlankRecipes(catalog.planks);economy.nutrition.clear();economy.nutrition.putAll(catalog.food);
        economy.refresh(city.harness().city);city.markDirty();
    }
    private static Catalog read(ServerWorld world) {
        var planks=new TreeMap<String,ProductionRecipe>();var foods=new TreeMap<String,Integer>();
        for(var item:Registries.ITEM)if(item.isFood()) {
            var id=Registries.ITEM.getId(item).toString();
            if(!id.contains("golden_apple")&&item.getFoodComponent().getHunger()>0)foods.put(id,item.getFoodComponent().getHunger());
        }
        var recipes=new ArrayList<>(world.getRecipeManager().listAllOfType(RecipeType.CRAFTING));
        recipes.sort(Comparator.comparing(r->r.getId().toString()));
        for(var recipe:recipes) {
            var output=recipe.getOutput(world.getRegistryManager());
            if(output.isEmpty()||!output.isIn(ItemTags.PLANKS)||!WarehouseStacks.canEncode(output))continue;
            var ingredients=recipe.getIngredients().stream().filter(i->!i.isEmpty()).toList();
            if(ingredients.size()!=1)continue;
            for(var input:ingredients.get(0).getMatchingStacks())if(input.isIn(ItemTags.LOGS)) {
                String id=Registries.ITEM.getId(input.getItem()).toString();var previous=planks.get(id);
                if(previous!=null&&previous.outputs().get(0).count()>=output.getCount())continue;
                planks.put(id,new ProductionRecipe(recipe.getId().toString(),Map.of(id,1),List.of(WarehouseStacks.encode(output)),.25,"",0));
            }
        }
        return new Catalog(Map.copyOf(planks),Map.copyOf(foods),new HashSet<>());
    }
    private CityRecipes(){}
}
