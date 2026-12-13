package com.livingcity.sensor;

import com.livingcity.data.CityData;
import com.livingcity.stage.MaterializationManager;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.text.Text;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;

/**
 * 城市时钟按完整周期消费传感输入、推进账本并扩充市民池。
 * 1000× 下实际实体按服务器刻限频，仍使用最近一次周期结算的结果。
 */
public final class CitySimTicker {

    private static final Logger LOGGER = LoggerFactory.getLogger("livingcity-sim");
    private static final CityWorkRotation work = new CityWorkRotation();

    private CitySimTicker() {
    }

    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(CitySimTicker::onEndServerTick);
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(server ->
                com.livingcity.data.CityRegistry.get(server).construction().close(server.getOverworld()));
    }

    private static void onEndServerTick(MinecraftServer server) {
        CityData data = CityData.get(server);
        CityClock clock = data.clock();
        clock.sampleWallTime();
        boolean due = clock.decisionDue();
        boolean running = clock.running();
        boolean simulating = running || due;
        data.markDirty();
        var registry=com.livingcity.data.CityRegistry.get(server);
        var world = server.getOverworld();
        boolean writes = registry.rules().construction() > 0;
        boolean budget = server.getTickTime() < registry.rules().map().guardMs();
        var delivery = registry.deliveryCycle();
        registry.admissions().tick(server.getOverworld(), registry, running);
        if (server.getTicks()%20==0) {
            for(var city:registry.cities()) {
                if(city.isFounded() && world.isChunkLoaded(city.townHallPos()))
                    city.land.hallMissing=!world.getBlockState(city.townHallPos()).isOf(com.livingcity.block.LivingCityBlocks.TOWN_HALL);
            }
        }
        if (server.getTicks()%10==0) {
            var cities=java.util.List.copyOf(registry.cities());
            var city=cities.get(Math.floorMod(server.getTicks()/10,cities.size()));
            city.land.surveyNext(server.getOverworld(),city);
        }
        var cities = List.copyOf(registry.cities());
        for(var city:cities)com.livingcity.warehouse.CityRecipes.apply(server.getOverworld(),city);
        if(server.getTicks()%2==0) {
            var city=cities.get(Math.floorMod(server.getTicks()/2,cities.size()));
            city.warehouse.tick(server.getOverworld(),city);
        }
        registry.construction().tick(world, registry, running && writes, budget);
        if (simulating) {
            // Discovery has no world writes or chunk tickets. It must keep working even
            // when every funded order is waiting for its first timber and stone.
            var city = cities.get(work.nextResource(cities.size()));
            city.land.tickResources(server.getOverworld(), city);
            city.land.tickVirtual(server.getOverworld(), city);
        }
        if (budget) {
            if (simulating && (clock.speed() >= 100 || clock.speed() == 0 || server.getTicks() % 20 == 0)) {
                registry.roadNetwork().tick(world);
            }
            long deadline = com.livingcity.web.CityMapTerrain.workDeadline(server, 4);
            int remaining = registry.rules().construction() * 4;
            // Logical planning must keep advancing even when physical writes are paused: a paused
            // writer must not freeze the decision layer (tickPlanning runs with budget 0).
            if (running) {
                var city = server.getTicks() % 2 == 0 ? registry.construction().planningCity() : null;
                if (city == null) city = cities.get(work.nextPlanner(cities.size()));
                city.land.tickPlanning(world, city, Math.min(deadline, System.nanoTime() + 2_000_000));
                registry.construction().retainBuild(world, city);
            }
            for (int checked = 0; checked < Math.max(4, cities.size()) && remaining > 0 && System.nanoTime() < deadline; checked++) {
                var city = cities.get(work.nextWriter(cities.size()));
                int slice = Math.min(192, remaining);
                if (!city.land.tickDemolition(world, city, slice) && running) {
                    if (city.land.hasActiveConstruction()) {
                        // Roads get a small share of the same writer turn so a long
                        // building site cannot starve an entrance road indefinitely.
                        int building = Math.max(1, slice * 3 / 4);
                        city.land.tickSites(world, city, building, deadline);
                        registry.roadWorks().tick(world, city, Math.max(1, slice - building), deadline);
                    } else {
                        registry.roadWorks().tick(world, city, slice, deadline);
                    }
                }
                remaining -= slice;
            }
        }
        registry.nations().tickLanding(world, registry, running && writes && budget);
        if (server.getTicks() % 10 == 0 && server.getTickTime() < registry.rules().map().guardMs()) {
            registry.trade().syncShips(server.getOverworld(), registry.worldCycle());
        }
        long now = System.nanoTime();
        long cycleAllowance = Math.max(2_000_000L, (long) (Math.min(8,
                (registry.rules().map().guardMs() - server.getTickTime()) / 4.0) * 1_000_000));
        long cycleDeadline = now + cycleAllowance;
        long plotDeadline = budget ? Math.min(cycleDeadline, now + 1_000_000) : 0;
        due = due && delivery.prepare(cities, world.getTime(), plotDeadline, world.getWorldBorder()::contains);
        if (simulating && budget) {
            var city = cities.get(work.nextBackfill(cities.size()));
            delivery.backfill(city, world.getTime(), System.nanoTime() + 1_000_000, world.getWorldBorder()::contains);
        }
        boolean committed = false;
        while (due) {
            long started = System.nanoTime();
            registry.advanceWorldCycle();
            registry.trade().advance(world, registry);
            for (var city : registry.cities()) {
                advanceCycle(server, city, delivery);
                registry.tickExpansion(world, city);
            }
            registry.stepCampaign(world);
            registry.nations().advance(world, registry, server.getTickTime() < registry.rules().map().guardMs());
            clock.finishDecision();
            clock.recordCycleCost(System.nanoTime() - started, cycleAllowance);
            committed = true;
            if (!budget || clock.speed() != 0 || clock.stepsRemaining() == 0
                    || System.nanoTime() >= cycleDeadline) break;
            due = clock.decisionDue()
                    && delivery.prepare(cities, world.getTime(), cycleDeadline, world.getWorldBorder()::contains);
        }
        // 高速下每秒投影一次最新实体状态；常速与低倍速仍在原周期边界同步。
        int cap = registry.rules().entities();
        boolean second = server.getTicks() % 20 == 0;
        boolean regular = clock.speed() == 1000 ? second : committed;
        boolean trim = second && registry.cities().stream().mapToInt(CityData::citizenEntityCount).sum() > cap;
        if (regular || trim) {
            for (var city : registry.cities()) MaterializationManager.sync(server, city, cap, regular && running);
        }
    }

    public static String siteStatus(MinecraftServer server, CityData city) {
        var registry = com.livingcity.data.CityRegistry.get(server);
        String logical = registry.deliveryCycle().status(city);
        if (registry.rules().construction() == 0) return logical + " · 实体方块写入已暂停";
        String remote = registry.construction().cityStatus(city.id);
        if (!remote.isEmpty()) return logical + " · " + remote + " · " + city.land.siteStatus();
        if (city.land.pendingSync(city) > 0) {
            if (CityData.get(server).clock().speed() == 0) return "城市时钟已暂停";
            if (server.getTickTime() >= com.livingcity.data.CityRegistry.get(server).rules().map().guardMs()) {
                return String.format(Locale.ROOT, "服务器每刻 %.1f 毫秒 · 暂缓施工", server.getTickTime());
            }
        }
        return logical + " · " + city.land.siteStatus();
    }

    private static void advanceCycle(MinecraftServer server, CityData data, com.livingcity.data.CityDeliveryCycle delivery) {
        List<String> echo = CitySensorBus.drainAndApply(data.harness(), data, server.getOverworld());
        delivery.commit(data);
        data.land.tickVirtual(server.getOverworld(), data);
        data.harness().materializeUpTo(MaterializationManager.ENTITY_CAP);

        for (String line : echo) {
            LOGGER.info("[LivingCity] {}", line);
            server.getPlayerManager().broadcast(Text.literal("[城市 #" + data.id + "] " + line), false);
        }
    }

    public static boolean setSpeed(CityData data, int value) {
        if (!data.clock().setSpeed(value)) return false;
        data.markDirty();
        return true;
    }

    public static Text speedStatus(CityClock clock) {
        if (clock.speed() == 0) return Text.translatable("message.livingcity.paused");
        if (!clock.sampled()) return Text.translatable("message.livingcity.speed_pending", clock.speed());
        return Text.translatable("message.livingcity.speed", clock.speed(),
                String.format(Locale.ROOT, "%.1f", clock.effectiveSpeed()));
    }
}
