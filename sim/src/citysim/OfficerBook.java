package citysim;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntFunction;

/** Appointments are identities in the world ledger, independent of Minecraft entity spawning. */
public final class OfficerBook {
    public enum Role { KING, MAYOR, GENERAL }
    public record Officer(int id, Role role, int seat, long appointed) {}
    public record Equipment(int officer, String item, long acquired) {}
    public record State(int nextId, List<Officer> officers, List<Equipment> equipment) {
        public State(int nextId,List<Officer> officers){this(nextId,officers,List.of());}
    }
    public record Marker(int id, Role role, int nation, int city, int x, int z, long appointed, String equipment) {}

    private final Map<Long, Officer> officers = new TreeMap<>();
    private final Map<Long, WarSimulation.Town> posts = new TreeMap<>();
    private int nextId = 1;
    private final Map<Integer,Equipment> equipment = new TreeMap<>();

    void reconcile(WarSimulation.World world, Collection<WarSimulation.Town> towns, long cycle) {
        posts.clear();
        for (var town : towns) {
            post(Role.MAYOR, town.id(), town, cycle);
            post(Role.GENERAL, town.id(), town, cycle);
            if (town.id() == world.capital(town.nation())) post(Role.KING, town.nation(), town, cycle);
        }
        officers.keySet().retainAll(posts.keySet());
        var living=officers.values().stream().map(Officer::id).collect(java.util.stream.Collectors.toSet());
        equipment.keySet().retainAll(living);
        describe();
    }

    private void post(Role role, int seat, WarSimulation.Town town, long cycle) {
        long key = key(role, seat);
        officers.computeIfAbsent(key, ignored -> new Officer(nextId++, role, seat, cycle));
        posts.put(key, town);
    }

    List<Marker> markers(IntFunction<Long> armyPosition) {
        return posts.entrySet().stream().map(entry -> {
            var officer = officers.get(entry.getKey());
            var town = entry.getValue();
            Long location = officer.role() == Role.GENERAL ? armyPosition.apply(town.id()) : null;
            if (location == null) location = town.hall();
            return new Marker(officer.id(), officer.role(), town.nation(), town.id(),
                    CityFrontier.x(location), CityFrontier.z(location), officer.appointed(),
                    equipment.containsKey(officer.id())?equipment.get(officer.id()).item():"");
        }).toList();
    }

    void supply(long cycle) {
        for(var entry:posts.entrySet()) {
            var officer=officers.get(entry.getKey());
            if(officer.role()==Role.GENERAL)continue;
            var ledger=entry.getValue().ledger();if(!ledger.economy.enabled)continue;
            String item=officer.role()==Role.KING?"minecraft:diamond_chestplate":"minecraft:golden_helmet";
            if(!equipment.containsKey(officer.id()) && ledger.economy.stock.take(item,1)) {
                equipment.put(officer.id(),new Equipment(officer.id(),item,cycle));ledger.economy.refresh(ledger);
                ledger.chronicle.log(ledger.dayCount,(officer.role()==Role.KING?"国王":"市长")+" #"+officer.id()+" 获得 "+item);
            }
        }
        describe();
    }
    private void describe() {
        var byCity=new TreeMap<Integer,java.util.ArrayList<CityEconomy.Court>>();
        for(var entry:posts.entrySet()) {
            var officer=officers.get(entry.getKey());if(officer.role()==Role.GENERAL)continue;
            byCity.computeIfAbsent(entry.getValue().id(),k->new java.util.ArrayList<>()).add(new CityEconomy.Court(officer.id(),
                    officer.role().name(),officer.role()==Role.KING?20:10,
                    officer.role()==Role.KING?"minecraft:diamond_chestplate":"minecraft:golden_helmet",
                    equipment.containsKey(officer.id())?equipment.get(officer.id()).item():""));
        }
        for(var town:posts.values())town.ledger().economy.court=List.copyOf(byCity.getOrDefault(town.id(),new java.util.ArrayList<>()));
    }
    State save() { return new State(nextId, List.copyOf(officers.values()),List.copyOf(equipment.values())); }

    void restore(State state, long cycle) {
        if (state == null) return;
        if (state.nextId() <= 0) throw new IllegalArgumentException("官员档案编号无效");
        var ids = new HashSet<Integer>();
        for (Officer officer : state.officers()) {
            if (officer.role() == null || officer.seat() <= 0 || officer.id() <= 0 || officer.id() >= state.nextId()
                    || officer.appointed() < 0 || officer.appointed() > cycle || !ids.add(officer.id())
                    || officers.putIfAbsent(key(officer.role(), officer.seat()), officer) != null) {
                throw new IllegalArgumentException("官员档案数据无效");
            }
        }
        nextId = state.nextId();
        if(state.equipment()!=null)for(var gear:state.equipment()) {
            if(!ids.contains(gear.officer()) || gear.acquired()<0 || gear.acquired()>cycle || equipment.putIfAbsent(gear.officer(),gear)!=null)
                throw new IllegalArgumentException("官员装备档案无效");
        }
    }

    private static long key(Role role, int seat) { return CityFrontier.key(role.ordinal(), seat); }
}
