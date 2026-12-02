package com.livingcity.data;

import citysim.CityNeedsReport;
import citysim.Stockpile;
import com.google.gson.Gson;
import net.minecraft.util.math.BlockPos;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class CityMapTransportTest {
    static void run() {
        var registry = new CityRegistry();
        var legacy = new ArrayList<Object>();
        for (int index = 0; index < 64; index++) {
            var city = registry.found(new BlockPos(index * 256 + 8, 64, 8));
            var ledger = city.harness().city;
            ledger.population = 100;
            ledger.economy.stock.resize(128);
            for (int slot = 0; slot < 64; slot++) ledger.economy.stock.setPlayerSlot(slot, new Stockpile.Goods("minecraft:stone", 64, 64, ""));
            legacy.add(Map.of("city", CityMapApi.head(city), "needs", CityNeedsReport.read(ledger), "economy", ledger.economy.view(ledger)));
        }
        var gson = new Gson();
        String full = gson.toJson(Map.of("cities", legacy));
        var light = Map.of("cities", registry.cities().stream().filter(CityData::isFounded).map(CityMapApi::head).toList());
        String small = gson.toJson(light);
        var render = CityMapApi.render(registry, 0, 0, 3, 3);
        if (render.cities().size() != 1 || gson.toJson(render).contains("economy")) throw new AssertionError("Map geometry leaked offscreen ledgers");
        int before = full.getBytes(StandardCharsets.UTF_8).length, after = small.getBytes(StandardCharsets.UTF_8).length;
        if (after * 4 >= before) throw new AssertionError("Light summary retained full world detail");
        var inventory = CityMapApi.inventory(registry.byId(1).harness().city, 1);
        var items = (List<?>) inventory.get("items");
        if (items.size() != 32 || !((Map<?, ?>) items.get(0)).get("slot").equals(32)) throw new AssertionError("Inventory page repeated page zero");
        if (!((List<?>) CityMapApi.inventory(registry.byId(1).harness().city, 4).get("items")).isEmpty()) throw new AssertionError("Inventory beyond capacity repeated items");
        for (int i = 0; i < 50; i++) { gson.toJson(legacy); gson.toJson(light); }
        long started = System.nanoTime();
        for (int i = 0; i < 100; i++) gson.toJson(legacy);
        long oldNanos = System.nanoTime() - started;
        started = System.nanoTime();
        for (int i = 0; i < 100; i++) gson.toJson(light);
        long newNanos = System.nanoTime() - started;
        System.out.printf(java.util.Locale.ROOT, "MAP TRANSPORT PASS: synthetic 64-city summary %d -> %d bytes, serialization %.2f -> %.2f ms/request, clipped geometry and 32-slot pagination%n",
                before, after, oldNanos / 1e8, newNanos / 1e8);
    }
}
