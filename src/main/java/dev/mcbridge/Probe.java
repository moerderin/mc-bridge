package dev.mcbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Entity and memory readings shared by the client and the server. Uses no client-only classes. */
final class Probe {
    private static final int MAX_TYPES = 40;
    private static final int MAX_DATA_CHARS = 60_000;

    private Probe() {}

    /**
     * Counts entities by type and lists the matching ones. Filters: filter (type id or name substring),
     * x,y,z with radius. Listed nearest first when a position is given. uuid returns one entity, with its
     * saved data when includeData is true (paged with data_offset).
     */
    static JsonObject entities(Iterable<? extends Entity> all, JsonObject args, boolean includeData) {
        String filter = ServerApi.string(args, "filter");
        filter = filter == null || filter.isBlank() ? null : filter.toLowerCase();
        String uuid = ServerApi.string(args, "uuid");
        Vec3 center = null;
        double radius = 0;
        if (ServerApi.string(args, "x") != null) {
            center = new Vec3(ServerApi.optionalInt(args, "x", 0, -30_000_000, 30_000_000) + 0.5,
                    ServerApi.optionalInt(args, "y", 0, -2048, 2048) + 0.5,
                    ServerApi.optionalInt(args, "z", 0, -30_000_000, 30_000_000) + 0.5);
            radius = ServerApi.optionalInt(args, "radius", 16, 1, 512);
        }
        int offset = ServerApi.optionalInt(args, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = ServerApi.optionalInt(args, "limit", 50, 1, 200);

        Map<String, Integer> counts = new HashMap<>();
        List<Entity> matched = new ArrayList<>();
        for (Entity e : all) {
            if (uuid != null) {
                if (e.getUUID().toString().equalsIgnoreCase(uuid.trim())) return one(e, args, includeData);
                continue;
            }
            if (center != null && e.position().distanceToSqr(center) > radius * radius) continue;
            String type = type(e);
            if (filter != null && !type.contains(filter) && !name(e).toLowerCase().contains(filter)) continue;
            counts.merge(type, 1, Integer::sum);
            matched.add(e);
        }
        if (uuid != null) throw new IllegalArgumentException("no loaded entity with that uuid here");
        if (center != null) {
            Vec3 from = center;
            matched.sort(Comparator.comparingDouble((Entity e) -> e.position().distanceToSqr(from)));
        } else {
            matched.sort(Comparator.comparing((Entity e) -> e.getUUID()));
        }

        JsonObject o = new JsonObject();
        o.addProperty("total_matched", matched.size());
        JsonObject byType = new JsonObject();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(MAX_TYPES)
                .forEach(c -> byType.addProperty(c.getKey(), c.getValue()));
        o.add("count_by_type", byType);
        o.addProperty("types_total", counts.size());
        JsonArray list = new JsonArray();
        for (int i = offset; i < matched.size() && list.size() < limit; i++) list.add(summary(matched.get(i)));
        o.addProperty("offset", offset);
        o.addProperty("truncated", offset + list.size() < matched.size());
        o.add("entities", list);
        return o;
    }

    static JsonObject memory() {
        Runtime r = Runtime.getRuntime();
        JsonObject o = new JsonObject();
        o.addProperty("used_mb", (r.totalMemory() - r.freeMemory()) >> 20);
        o.addProperty("allocated_mb", r.totalMemory() >> 20);
        o.addProperty("max_mb", r.maxMemory() >> 20);
        return o;
    }

    private static JsonObject one(Entity e, JsonObject args, boolean includeData) {
        JsonObject o = summary(e);
        if (!includeData) {
            o.addProperty("data_note", "Saved entity data is not available here.");
            return o;
        }
        String data = e.saveWithoutId(new net.minecraft.nbt.CompoundTag()).toString();
        int offset = ServerApi.optionalInt(args, "data_offset", 0, 0, data.length());
        int end = Math.min(data.length(), offset + MAX_DATA_CHARS);
        o.addProperty("data_total_chars", data.length());
        o.addProperty("data_truncated", end < data.length());
        o.addProperty("data", data.substring(offset, end));
        return o;
    }

    private static JsonObject summary(Entity e) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type(e));
        o.addProperty("name", name(e));
        o.addProperty("uuid", e.getUUID().toString());
        o.addProperty("pos", String.format("%.1f %.1f %.1f", e.getX(), e.getY(), e.getZ()));
        o.addProperty("age_ticks", e.tickCount);
        if (e instanceof LivingEntity living) {
            o.addProperty("health", living.getHealth());
            o.addProperty("max_health", living.getMaxHealth());
        }
        if (e instanceof ItemEntity item) {
            o.addProperty("item", BuiltInRegistries.ITEM.getKey(item.getItem().getItem()).toString());
            o.addProperty("count", item.getItem().getCount());
        }
        return o;
    }

    private static String type(Entity e) {
        return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
    }

    private static String name(Entity e) {
        try {
            return e.getName().getString();
        } catch (Throwable t) {
            return "?"; // some modded entities throw when asked for their name
        }
    }
}
