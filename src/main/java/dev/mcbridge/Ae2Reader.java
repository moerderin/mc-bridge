package dev.mcbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * AE2 values and patterns, read by reflection so the mod builds and loads without AE2. Both the client
 * and the server load this class, so it must not use client-only classes (see Ae2Screens).
 */
final class Ae2Reader {
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final int MAX_VALUE_CHARS = 500;

    static final String AE_SCREEN = "appeng.client.gui.AEBaseScreen";
    static final String AE_MENU = "appeng.menu.AEBaseMenu";

    private Ae2Reader() {}

    /** Paging and filtering shared by every list. */
    record Query(String section, String filter, int offset, int limit) {
        boolean wants(String name) {
            return section == null || section.equals(name);
        }

        boolean matches(String text) {
            return filter == null || text.toLowerCase().contains(filter);
        }
    }

    static Query query(String section, String filter, String offset, String limit) {
        return new Query(
                lower(section),
                lower(filter),
                Math.max(0, number("offset", offset, 0)),
                Math.max(1, Math.min(MAX_LIMIT, number("limit", limit, DEFAULT_LIMIT))));
    }

    /** An AE2 class, or null when AE2 is not installed. */
    static Class<?> type(String name) {
        try {
            return Class.forName(name, true, Ae2Reader.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    /** Adds one section. A failure is reported in that section and does not lose the others. */
    static void section(JsonObject o, Query q, String name, Supplier<JsonObject> body) {
        if (!q.wants(name)) return;
        try {
            o.add(name, body.get());
        } catch (Throwable t) {
            McBridge.LOGGER.warn("MC Bridge: reading AE2 section {} failed", name, t);
            JsonObject e = new JsonObject();
            e.addProperty("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            o.add(name, e);
        }
    }

    /** Everything the open terminal knows about: stored, requestable and craftable keys. */
    static JsonObject storage(Object screen, Query q) {
        Object repo = field(screen, "repo");
        List<JsonObject> all = new ArrayList<>();
        int total = 0;
        for (Object entry : (Iterable<?>) call(repo, "getAllEntries")) {
            Object what = call(entry, "getWhat");
            if (what == null) continue;
            total++;
            JsonObject e = key(what);
            if (!q.matches(text(e))) continue;
            e.addProperty("stored", (Long) call(entry, "getStoredAmount"));
            e.addProperty("requestable", (Long) call(entry, "getRequestableAmount"));
            e.addProperty("craftable", (Boolean) call(entry, "isCraftable"));
            all.add(e);
        }
        all.sort(Comparator.comparing((JsonObject e) -> e.get("id").getAsString()));
        JsonObject o = page(all, q);
        o.addProperty("total_keys_in_terminal", total);
        o.addProperty("powered", (Boolean) call(repo, "hasPower"));
        return o;
    }

    /** The crafting status screen: CPU list (terminal only) and the selected CPU's job. */
    static JsonObject crafting(Object screen, Object menu, Query q) {
        JsonObject o = new JsonObject();
        if (menu != null && hasField(menu, "cpuList")) {
            Object list = field(menu, "cpuList");
            if (list != null) {
                JsonArray cpus = new JsonArray();
                for (Object cpu : (Iterable<?>) call(list, "cpus")) {
                    JsonObject c = new JsonObject();
                    c.addProperty("serial", (Integer) call(cpu, "serial"));
                    Object name = call(cpu, "name");
                    if (name instanceof Component n) c.addProperty("name", n.getString());
                    c.addProperty("storage_bytes", (Long) call(cpu, "storage"));
                    c.addProperty("co_processors", (Integer) call(cpu, "coProcessors"));
                    c.addProperty("mode", String.valueOf(call(cpu, "mode")));
                    Object job = call(cpu, "currentJob");
                    if (job != null) {
                        c.add("current_job", stack(job));
                        c.addProperty("progress", (Float) call(cpu, "progress"));
                        c.addProperty("elapsed_seconds", (Long) call(cpu, "elapsedTimeNanos") / 1_000_000_000L);
                    }
                    cpus.add(c);
                }
                o.add("cpus", cpus);
                o.addProperty("selected_cpu_serial", (Integer) call(menu, "getSelectedCpuSerial"));
            }
        }
        if (menu != null && hasField(menu, "cantStoreItems")) {
            o.addProperty("cannot_store_items", (Boolean) field(menu, "cantStoreItems"));
        }
        Object status = field(screen, "status");
        if (status == null) {
            o.addProperty("job_note", "No job data received for the selected CPU.");
            return o;
        }
        o.addProperty("elapsed_time_raw", (Long) call(status, "getElapsedTime"));
        o.addProperty("start_item_count", (Long) call(status, "getStartItemCount"));
        o.addProperty("remaining_item_count", (Long) call(status, "getRemainingItemCount"));
        List<JsonObject> entries = new ArrayList<>();
        for (Object entry : (Iterable<?>) call(status, "getEntries")) {
            Object what = call(entry, "getWhat");
            if (what == null) continue;
            JsonObject e = key(what);
            if (!q.matches(text(e))) continue;
            e.addProperty("stored", (Long) call(entry, "getStoredAmount"));
            e.addProperty("crafting", (Long) call(entry, "getActiveAmount"));
            e.addProperty("scheduled", (Long) call(entry, "getPendingAmount"));
            entries.add(e);
        }
        o.add("job", page(entries, q));
        return o;
    }

    /** The crafting plan shown before a job is started. */
    static JsonObject plan(Object menu, Query q) {
        JsonObject o = new JsonObject();
        o.addProperty("no_cpu", (Boolean) field(menu, "noCPU"));
        o.addProperty("cpu_bytes_available", (Long) field(menu, "cpuBytesAvail"));
        Object plan = call(menu, "getPlan");
        if (plan == null) {
            o.addProperty("plan_note", "The plan is still being calculated.");
            return o;
        }
        o.addProperty("bytes_used", (Long) call(plan, "getUsedBytes"));
        o.addProperty("simulation_only_something_is_missing", (Boolean) call(plan, "isSimulation"));
        List<JsonObject> entries = new ArrayList<>();
        for (Object entry : (Iterable<?>) call(plan, "getEntries")) {
            JsonObject e = key(call(entry, "getWhat"));
            if (!q.matches(text(e))) continue;
            e.addProperty("missing", (Long) call(entry, "getMissingAmount"));
            e.addProperty("from_storage", (Long) call(entry, "getStoredAmount"));
            e.addProperty("to_craft", (Long) call(entry, "getCraftAmount"));
            entries.add(e);
        }
        o.add("entries", page(entries, q));
        return o;
    }

    /** One encoded pattern and where it sits. */
    record Found(String holder, long holderId, int slot, ItemStack stack) {}

    /** Pattern access terminals (AE2 and ExtendedAE). */
    static JsonObject providerPatterns(Object screen, Query q, Level level) {
        List<Found> found = new ArrayList<>();
        Map<?, ?> byId = (Map<?, ?>) field(screen, "byId");
        List<Object> records = new ArrayList<>(byId.values());
        records.sort(Comparator.comparingLong(r -> (Long) call(r, "getServerId")));
        for (Object record : records) {
            Object group = call(record, "getGroup");
            String holder = ((Component) call(group, "name")).getString();
            Object inv = call(record, "getInventory");
            collect(found, holder, (Long) call(record, "getServerId"), 0, inv);
        }
        JsonObject o = patterns(found, q, level);
        o.addProperty("providers", records.size());
        return o;
    }

    /** Assembler matrix screens (ExtendedAE and ExtendedAE Plus). */
    static JsonObject matrixPatterns(Object screen, Query q, Level level) {
        List<Found> found = new ArrayList<>();
        Map<?, ?> infos = (Map<?, ?>) field(screen, "infos");
        List<Map.Entry<?, ?>> sorted = new ArrayList<>(infos.entrySet());
        sorted.sort(Comparator.comparingLong(e -> (Long) e.getKey()));
        for (Map.Entry<?, ?> info : sorted) {
            for (Object row : (Iterable<?>) field(info.getValue(), "internalRows")) {
                collect(found, "assembler matrix", (Long) info.getKey(), (Integer) field(row, "offset"),
                        field(row, "inventory"));
            }
        }
        JsonObject o = patterns(found, q, level);
        o.addProperty("pattern_blocks", sorted.size());
        if (hasField(screen, "runningThreads")) {
            o.addProperty("running_threads", (Integer) field(screen, "runningThreads"));
        }
        if (hasField(screen, "concurrentExecutions")) {
            o.addProperty("concurrent_executions", (Long) field(screen, "concurrentExecutions"));
        }
        return o;
    }

    static void collect(List<Found> out, String holder, long id, int firstSlot, Object inventory) {
        int size = (Integer) call(inventory, "size");
        for (int i = 0; i < size; i++) {
            ItemStack s = (ItemStack) invoke(inventory, "getStackInSlot", new Class<?>[] {int.class}, i);
            if (!s.isEmpty()) out.add(new Found(holder, id, firstSlot + i, s));
        }
    }

    /** Pages the patterns, decoding only what the filter or the page needs. */
    static JsonObject patterns(List<Found> found, Query q, Level level) {
        JsonArray results = new JsonArray();
        int matched = 0;
        for (Found f : found) {
            JsonObject decoded = null;
            if (q.filter() != null) {
                decoded = pattern(f.stack(), level);
                if (!q.matches(f.holder() + " " + decoded)) continue;
            }
            if (matched >= q.offset() && results.size() < q.limit()) {
                JsonObject e = decoded != null ? decoded : pattern(f.stack(), level);
                e.addProperty("holder", f.holder());
                e.addProperty("holder_id", f.holderId());
                e.addProperty("slot", f.slot());
                results.add(e);
            }
            matched++;
        }
        JsonObject o = new JsonObject();
        o.addProperty("total_patterns", found.size());
        o.addProperty("total_matched", matched);
        o.addProperty("offset", q.offset());
        o.addProperty("returned", results.size());
        o.addProperty("truncated", q.offset() + results.size() < matched);
        o.add("items", results);
        return o;
    }

    /** What an encoded pattern takes and makes. */
    private static JsonObject pattern(ItemStack s, Level level) {
        JsonObject o = new JsonObject();
        o.addProperty("pattern_item", BuiltInRegistries.ITEM.getKey(s.getItem()).toString());
        try {
            Class<?> helper = Class.forName("appeng.api.crafting.PatternDetailsHelper", true,
                    s.getItem().getClass().getClassLoader());
            Method decode = helper.getMethod("decodePattern", ItemStack.class, Level.class);
            Object details = decode.invoke(null, s, level);
            if (details == null) {
                o.addProperty("invalid", "AE2 could not decode this pattern (its recipe may no longer exist).");
                return o;
            }
            JsonArray outputs = new JsonArray();
            for (Object out : (Object[]) call(details, "getOutputs")) {
                if (out != null) outputs.add(stack(out));
            }
            o.add("outputs", outputs);
            JsonArray inputs = new JsonArray();
            for (Object in : (Object[]) call(details, "getInputs")) {
                Object[] possible = (Object[]) call(in, "getPossibleInputs");
                if (possible.length == 0) continue;
                JsonObject i = stack(possible[0]);
                i.addProperty("amount", i.get("amount").getAsLong() * (Long) call(in, "getMultiplier"));
                if (possible.length > 1) i.addProperty("alternatives", possible.length - 1);
                inputs.add(i);
            }
            o.add("inputs", inputs);
        } catch (Throwable t) {
            o.addProperty("invalid", "decode failed: " + t.getClass().getSimpleName());
        }
        return o;
    }

    /** The network tool's overview: power, channels and device counts. */
    static JsonObject network(Object screen, Query q) {
        Object status = field(screen, "status");
        JsonObject o = new JsonObject();
        if (status == null) {
            o.addProperty("status_note", "No network data received yet.");
            return o;
        }
        o.addProperty("average_power_injection", (Double) call(status, "getAveragePowerInjection"));
        o.addProperty("average_power_usage", (Double) call(status, "getAveragePowerUsage"));
        o.addProperty("stored_power", (Double) call(status, "getStoredPower"));
        o.addProperty("max_stored_power", (Double) call(status, "getMaxStoredPower"));
        o.addProperty("channel_power", (Double) call(status, "getChannelPower"));
        o.addProperty("channels_used", (Integer) call(status, "getChannelsUsed"));
        List<JsonObject> machines = new ArrayList<>();
        for (Object group : (Iterable<?>) call(status, "getGroupedMachines")) {
            JsonObject e = key(call(group, "getDisplay"));
            if (!q.matches(text(e))) continue;
            e.addProperty("count", (Integer) call(group, "getCount"));
            e.addProperty("missing_channel", (Boolean) call(group, "isMissingChannel"));
            e.addProperty("idle_power_usage", (Double) call(group, "getIdlePowerUsage"));
            machines.add(e);
        }
        o.add("machines", page(machines, q));
        return o;
    }

    /** Filled slots of the open menu, without the player's own inventory. */
    static JsonObject slots(AbstractContainerMenu menu, Query q, Level level) {
        List<JsonObject> filled = new ArrayList<>();
        for (Slot slot : menu.slots) {
            if (slot.container instanceof Inventory) continue;
            Object semantic = invoke(menu, "getSlotSemantic", new Class<?>[] {Slot.class}, slot);
            String role = semantic == null ? "unknown"
                    : String.valueOf(hasMethod(semantic, "id") ? call(semantic, "id") : semantic);
            if (role.toLowerCase().contains("player")) continue;
            ItemStack s = slot.getItem();
            if (s.isEmpty()) continue;

            JsonObject e;
            Object wrapped = unwrap(s);
            if (wrapped != null) {
                e = stack(wrapped);
            } else {
                e = new JsonObject();
                e.addProperty("id", BuiltInRegistries.ITEM.getKey(s.getItem()).toString());
                e.addProperty("name", s.getHoverName().getString());
                e.addProperty("amount", s.getCount());
                if (isEncodedPattern(s)) e.add("pattern", pattern(s, level));
            }
            e.addProperty("role", role);
            e.addProperty("slot", slot.index);
            if (q.matches(e.toString())) filled.add(e);
        }
        return page(filled, q);
    }

    /** Values the menu syncs from the server (AE2 marks them with @GuiSync): modes, toggles, progress. */
    static JsonObject settings(Object menu) {
        JsonObject o = new JsonObject();
        for (Class<?> c = menu.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || o.has(f.getName())) continue;
                boolean synced = false;
                for (Annotation a : f.getDeclaredAnnotations()) {
                    if (a.annotationType().getSimpleName().equals("GuiSync")) synced = true;
                }
                // The CPU list and crafting plan have their own sections.
                if (!synced || f.getName().equals("cpuList") || f.getName().equals("plan")) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(menu);
                    if (v == null) continue;
                    String s = v instanceof Component text ? text.getString() : String.valueOf(v);
                    o.addProperty(f.getName(), s.length() > MAX_VALUE_CHARS ? s.substring(0, MAX_VALUE_CHARS) : s);
                } catch (Throwable ignored) {
                    // one unreadable value should not hide the rest
                }
            }
        }
        return o;
    }

    // ---- AE2 values ----

    /** An AEKey: item, fluid, chemical or another add-on type. */
    static JsonObject key(Object what) {
        JsonObject o = new JsonObject();
        o.addProperty("id", String.valueOf(call(what, "getId")));
        o.addProperty("name", ((Component) call(what, "getDisplayName")).getString());
        o.addProperty("type", String.valueOf(call(call(what, "getType"), "getId")));
        return o;
    }

    /** A GenericStack: a key and an amount (fluids and chemicals are in millibuckets). */
    static JsonObject stack(Object genericStack) {
        JsonObject o = key(call(genericStack, "what"));
        o.addProperty("amount", (Long) call(genericStack, "amount"));
        return o;
    }

    /** The fluid or other key wrapped in a display item, or null for a normal item. */
    private static Object unwrap(ItemStack s) {
        try {
            Class<?> c = Class.forName("appeng.api.stacks.GenericStack", true, s.getItem().getClass().getClassLoader());
            return c.getMethod("unwrapItemStack", ItemStack.class).invoke(null, s);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static boolean isEncodedPattern(ItemStack s) {
        try {
            Class<?> c = Class.forName("appeng.api.crafting.PatternDetailsHelper", true,
                    s.getItem().getClass().getClassLoader());
            return (Boolean) c.getMethod("isEncodedPattern", ItemStack.class).invoke(null, s);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    static String text(JsonObject key) {
        return key.get("id").getAsString() + " " + key.get("name").getAsString();
    }

    static JsonObject page(List<JsonObject> all, Query q) {
        JsonArray items = new JsonArray();
        for (int i = q.offset(); i < all.size() && items.size() < q.limit(); i++) items.add(all.get(i));
        JsonObject o = new JsonObject();
        o.addProperty("total_matched", all.size());
        o.addProperty("offset", q.offset());
        o.addProperty("returned", items.size());
        o.addProperty("truncated", q.offset() + items.size() < all.size());
        o.add("items", items);
        return o;
    }

    // ---- Reflection ----

    /** True if the object's class or a superclass has this name. */
    static boolean isA(Object o, String className) {
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            if (c.getName().equals(className)) return true;
        }
        return false;
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // look in the superclass
            }
        }
        return null;
    }

    static boolean hasField(Object o, String name) {
        return findField(o.getClass(), name) != null;
    }

    static Object field(Object o, String name) {
        Field f = findField(o.getClass(), name);
        if (f == null) throw new IllegalStateException("no field " + name + " on " + o.getClass().getName());
        try {
            f.setAccessible(true);
            return f.get(o);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("cannot read " + name, e);
        }
    }

    private static boolean hasMethod(Object o, String name) {
        try {
            o.getClass().getMethod(name);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    static Object call(Object o, String name) {
        return invoke(o, name, new Class<?>[0]);
    }

    static Object invoke(Object o, String name, Class<?>[] types, Object... args) {
        try {
            Method m = o.getClass().getMethod(name, types);
            m.setAccessible(true); // the implementing class may not be public
            return m.invoke(o, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot call " + name + " on " + o.getClass().getName(), e);
        }
    }

    // ---- Arguments ----

    private static String lower(String s) {
        return s == null || s.isBlank() ? null : s.trim().toLowerCase();
    }

    private static int number(String name, String v, int fallback) {
        if (v == null || v.isBlank()) return fallback;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("parameter " + name + " must be an integer");
        }
    }
}
