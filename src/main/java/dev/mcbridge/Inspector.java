package dev.mcbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodProperties;
import net.minecraftforge.common.ForgeHooks;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Map;
import java.util.TreeMap;

/** Read-only views of client-side game state. Must only be called on the client main thread. */
final class Inspector {
    private static final double PICK_RANGE = 64.0;
    private static final int MAX_NBT_CHARS = 20000;
    private static final int MAX_REGION_VOLUME = 4096;
    private static final int MAX_REGION_BLOCK_ENTITIES = 100;
    private static final int MAX_RECIPES = 50;
    private static final int MAX_ALTERNATIVES = 8;
    private static final int MAX_HOW_TO_MAKE = 60;
    private static final int DEFAULT_WHAT_USES = 60;
    private static final int MAX_WHAT_USES = 200;
    private static final int MAX_STACK_NBT_CHARS = 2000;
    private static final int MAX_TOOLTIP_LINES = 40;
    private static final int MAX_INFO_TAGS = 30;

    private Inspector() {}

    private static ClientLevel level() {
        ClientLevel lvl = Minecraft.getInstance().level;
        if (lvl == null) throw new IllegalArgumentException("not in a world");
        return lvl;
    }

    /** Where the player is, what they stand on and what the crosshair is on. */
    static JsonObject player() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        ClientLevel lvl = level();
        if (p == null) throw new IllegalArgumentException("not in a world");

        JsonObject o = new JsonObject();
        o.addProperty("dimension", lvl.dimension().location().toString());
        o.add("position", vec(p.position()));
        o.add("block_pos", pos(p.blockPosition()));
        o.addProperty("facing", p.getDirection().getName());
        o.addProperty("yaw", p.getYRot());
        o.addProperty("pitch", p.getXRot());
        o.add("standing_on", describe(lvl, p.getOnPos()));

        HitResult hit = p.pick(PICK_RANGE, 1.0F, false);
        if (hit.getType() == HitResult.Type.BLOCK && hit instanceof BlockHitResult b) {
            o.add("looking_at", describe(lvl, b.getBlockPos()));
            o.addProperty("looking_at_face", b.getDirection().getName());
            o.addProperty("looking_at_distance", p.getEyePosition().distanceTo(hit.getLocation()));
        } else {
            o.add("looking_at", null);
        }
        return o;
    }

    /** One block at x,y,z in the player's current dimension. */
    static JsonObject block(Map<String, String> q) {
        BlockPos pos = new BlockPos(intArg(q, "x"), intArg(q, "y"), intArg(q, "z"));
        return describe(level(), pos);
    }

    /** Block counts and block entities in a box, capped so it cannot stall the game. */
    static JsonObject region(Map<String, String> q) {
        int x1 = intArg(q, "x1"), y1 = intArg(q, "y1"), z1 = intArg(q, "z1");
        int x2 = intArg(q, "x2"), y2 = intArg(q, "y2"), z2 = intArg(q, "z2");
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        // In long: an int span wraps around for a box wider than 2^31 and would pass the cap.
        // Each axis is checked first, or three spans of 2^32 multiply to 0 in a long too.
        long xSpan = (long) maxX - minX + 1, ySpan = (long) maxY - minY + 1, zSpan = (long) maxZ - minZ + 1;
        if (xSpan > MAX_REGION_VOLUME || ySpan > MAX_REGION_VOLUME || zSpan > MAX_REGION_VOLUME) {
            throw new IllegalArgumentException("region too large: max " + MAX_REGION_VOLUME + " blocks");
        }
        long volume = xSpan * ySpan * zSpan;
        if (volume > MAX_REGION_VOLUME) {
            throw new IllegalArgumentException("region too large: " + volume + " blocks, max " + MAX_REGION_VOLUME);
        }
        ClientLevel lvl = level();
        Map<String, Integer> counts = new TreeMap<>();
        JsonArray blockEntities = new JsonArray();
        int unloaded = 0;
        boolean beTruncated = false;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        // long counters: with maxX == Integer.MAX_VALUE an int x <= maxX never turns false.
        for (long x = minX; x <= maxX; x++) {
            for (long y = minY; y <= maxY; y++) {
                for (long z = minZ; z <= maxZ; z++) {
                    m.set((int) x, (int) y, (int) z);
                    if (!isLoaded(lvl, m)) {
                        unloaded++;
                        continue;
                    }
                    BlockState st = lvl.getBlockState(m);
                    if (st.isAir()) continue;
                    counts.merge(BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString(), 1, Integer::sum);
                    BlockEntity be = lvl.getBlockEntity(m);
                    if (be != null) {
                        if (blockEntities.size() < MAX_REGION_BLOCK_ENTITIES) {
                            JsonObject e = new JsonObject();
                            e.add("pos", pos(m));
                            e.addProperty("block", BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString());
                            blockEntities.add(e);
                        } else {
                            beTruncated = true;
                        }
                    }
                }
            }
        }
        JsonObject o = new JsonObject();
        JsonObject c = new JsonObject();
        counts.forEach(c::addProperty);
        o.add("block_counts", c);
        o.add("block_entities", blockEntities);
        o.addProperty("block_entities_truncated", beTruncated);
        o.addProperty("unloaded_positions", unloaded);
        return o;
    }

    /**
     * Search the recipes the client currently holds. Filters are substrings:
     * output, input, type. With summary=1, return the count per recipe type instead.
     */
    static JsonObject recipes(Map<String, String> q) {
        ClientLevel lvl = level();
        RecipeManager rm = lvl.getRecipeManager();
        RegistryAccess ra = lvl.registryAccess();

        if ("1".equals(q.get("summary"))) {
            Map<String, Integer> byType = new TreeMap<>();
            int total = 0;
            for (Recipe<?> r : rm.getRecipes()) {
                total++;
                byType.merge(String.valueOf(BuiltInRegistries.RECIPE_TYPE.getKey(r.getType())), 1, Integer::sum);
            }
            JsonObject o = new JsonObject();
            o.addProperty("total", total);
            JsonObject t = new JsonObject();
            byType.forEach(t::addProperty);
            o.add("by_type", t);
            return o;
        }

        String outputFilter = lower(q.get("output"));
        String inputFilter = lower(q.get("input"));
        String typeFilter = lower(q.get("type"));
        int limit = 25;
        if (q.get("limit") != null) limit = Math.max(1, Math.min(MAX_RECIPES, intArg(q, "limit")));

        JsonArray results = new JsonArray();
        boolean truncated = false;
        int skipped = 0;
        for (Recipe<?> r : rm.getRecipes()) {
            String type = String.valueOf(BuiltInRegistries.RECIPE_TYPE.getKey(r.getType()));
            if (typeFilter != null && !type.contains(typeFilter)) continue;

            java.util.List<ModRecipes.Output> outputs = ModRecipes.outputs(r, ra);
            if (outputFilter != null && outputs.stream().noneMatch(out -> itemId(out.stack()).contains(outputFilter))) continue;

            boolean inputMatch = inputFilter == null;
            JsonArray ingredients = new JsonArray();
            java.util.List<Ingredient> ingList;
            try {
                ingList = r.getIngredients();
            } catch (Throwable t) {
                // some modded recipes throw here (seen live: ArrayIndexOutOfBoundsException); skip them
                skipped++;
                continue;
            }
            java.util.List<ItemStack[]> inputs = new java.util.ArrayList<>();
            for (Ingredient ing : ingList) {
                try {
                    inputs.add(ing.getItems());
                } catch (Throwable t) {
                    inputs.add(new ItemStack[0]);
                }
            }
            if (ingList.isEmpty()) {
                // Mekanism keeps its item inputs out of getIngredients().
                for (ModRecipes.Input in : ModRecipes.extraInputs(r)) inputs.add(in.items().toArray(new ItemStack[0]));
            }
            for (ItemStack[] items : inputs) {
                JsonArray alts = new JsonArray();
                for (int i = 0; i < items.length; i++) {
                    String id = itemId(items[i]);
                    if (inputFilter != null && id.contains(inputFilter)) inputMatch = true;
                    if (i < MAX_ALTERNATIVES) alts.add(id);
                }
                ingredients.add(alts);
            }
            if (!inputMatch) continue;

            if (results.size() >= limit) {
                truncated = true;
                break;
            }
            JsonObject e = new JsonObject();
            e.addProperty("id", String.valueOf(r.getId()));
            e.addProperty("type", type);
            putOutputs(e, outputs);
            e.add("ingredients", ingredients);
            results.add(e);
        }
        JsonObject o = new JsonObject();
        o.add("recipes", results);
        o.addProperty("truncated", truncated);
        o.addProperty("skipped_unreadable_recipes", skipped);
        o.addProperty("note", "Client-side view. Fluid, chemical and other non-item inputs of modded recipe types are not included.");
        return o;
    }

    /**
     * Find registered items by id or display name substring (query), by tag (tag, e.g. minecraft:swords),
     * or by mod namespace (mod). Filters combine; at least one is required.
     */
    static JsonObject searchItems(Map<String, String> q) {
        String query = lower(q.get("query"));
        String mod = lower(q.get("mod"));
        String tagArg = q.get("tag") == null || q.get("tag").isBlank() ? null : q.get("tag").trim();
        if (query == null && mod == null && tagArg == null) {
            throw new IllegalArgumentException("give at least one of query, tag or mod");
        }
        TagKey<Item> tag = null;
        if (tagArg != null) {
            try {
                tag = ItemTags.create(new ResourceLocation(tagArg));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("bad tag id: " + tagArg);
            }
        }
        int limit = q.get("limit") == null ? 50 : Math.max(1, Math.min(200, intArg(q, "limit")));
        int offset = q.get("offset") == null ? 0 : Math.max(0, intArg(q, "offset"));

        java.util.List<JsonObject> matched = new java.util.ArrayList<>();
        int unreadable = 0;
        for (Item item : BuiltInRegistries.ITEM) {
            try {
                ResourceLocation rl = BuiltInRegistries.ITEM.getKey(item);
                String id = rl.toString();
                if (mod != null && !rl.getNamespace().equals(mod)) continue;
                ItemStack st = new ItemStack(item);
                String name = st.getHoverName().getString();
                if (query != null && !id.toLowerCase().contains(query) && !name.toLowerCase().contains(query)) continue;
                if (tag != null && !st.is(tag)) continue;

                JsonObject e = new JsonObject();
                e.addProperty("id", id);
                e.addProperty("name", name);
                e.addProperty("mod", rl.getNamespace());
                e.addProperty("max_stack", item.getMaxStackSize());
                e.addProperty("max_durability", item.getMaxDamage());
                JsonArray tags = new JsonArray();
                st.getTags().limit(15).forEach(t -> tags.add(t.location().toString()));
                e.add("tags", tags);
                matched.add(e);
            } catch (Throwable t) {
                unreadable++; // some modded items throw when asked for their name or tags
            }
        }
        matched.sort(java.util.Comparator.comparing(e -> e.get("id").getAsString()));

        JsonArray page = new JsonArray();
        for (int i = offset; i < matched.size() && page.size() < limit; i++) page.add(matched.get(i));
        JsonObject o = new JsonObject();
        o.addProperty("total_matched", matched.size());
        o.addProperty("offset", offset);
        o.addProperty("returned", page.size());
        o.addProperty("truncated", offset + page.size() < matched.size());
        o.addProperty("unreadable_items", unreadable);
        o.add("items", page);
        return o;
    }

    /**
     * Every recipe the client's recipe list holds that produces the given item, with its ingredients as
     * the recipe JSON writes them (item or tag), so the ingredients can be looked up again.
     */
    static JsonObject howToMake(Map<String, String> q) {
        String raw = q.get("item");
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("missing parameter: item");
        raw = raw.trim();
        ResourceLocation rl;
        try {
            rl = new ResourceLocation(raw.contains(":") ? raw : "minecraft:" + raw);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("bad item id: " + raw);
        }
        if (!BuiltInRegistries.ITEM.containsKey(rl)) {
            throw new IllegalArgumentException("unknown item; use search_items to find the id");
        }
        Item target = BuiltInRegistries.ITEM.get(rl);
        ClientLevel lvl = level();
        RegistryAccess ra = lvl.registryAccess();

        JsonArray recipes = new JsonArray();
        Map<String, Integer> byType = new TreeMap<>();
        boolean truncated = false;
        int skipped = 0;
        for (Recipe<?> r : lvl.getRecipeManager().getRecipes()) {
            ModRecipes.Output result = null;
            for (ModRecipes.Output out : ModRecipes.outputs(r, ra)) {
                if (out.stack().getItem() == target) {
                    result = out;
                    break;
                }
            }
            if (result == null) continue;
            if (recipes.size() >= MAX_HOW_TO_MAKE) {
                truncated = true;
                break;
            }

            java.util.List<Ingredient> ingList;
            try {
                ingList = r.getIngredients();
            } catch (Throwable t) {
                skipped++; // some modded recipes throw here
                continue;
            }
            String type = String.valueOf(BuiltInRegistries.RECIPE_TYPE.getKey(r.getType()));
            JsonArray ingredients = new JsonArray();
            int readable = 0;
            for (Ingredient ing : ingList) {
                try {
                    if (ing.isEmpty()) continue;
                    ingredients.add(ing.toJson());
                    readable++;
                } catch (Throwable t) {
                    JsonArray alts = new JsonArray();
                    try {
                        ItemStack[] items = ing.getItems();
                        for (int i = 0; i < items.length && i < MAX_ALTERNATIVES; i++) alts.add(itemId(items[i]));
                    } catch (Throwable ignored) {
                        // no expansion either
                    }
                    ingredients.add(alts);
                    if (alts.size() > 0) readable++;
                }
            }
            if (ingList.isEmpty()) {
                // Mekanism keeps its item inputs out of getIngredients(); its JSON form has the amount.
                for (ModRecipes.Input in : ModRecipes.extraInputs(r)) {
                    try {
                        ingredients.add(in.json());
                        readable++;
                    } catch (Throwable t) {
                        java.util.List<ItemStack> items = in.items();
                        JsonArray alts = new JsonArray();
                        for (int i = 0; i < items.size() && i < MAX_ALTERNATIVES; i++) alts.add(itemId(items.get(i)));
                        ingredients.add(alts);
                        if (alts.size() > 0) readable++;
                    }
                }
            }

            JsonObject e = new JsonObject();
            e.addProperty("id", r.getId().toString());
            e.addProperty("type", type);
            e.addProperty("output_count", result.stack().getCount());
            if (result.chance() < 1) e.addProperty("output_chance", result.chance());
            e.add("ingredients", ingredients);
            if (readable == 0) {
                e.addProperty("inputs_incomplete", true);
                e.addProperty("json_location_hint", "data/" + r.getId().getNamespace() + "/recipes/" + r.getId().getPath()
                        + ".json inside the mod jar, or a KubeJS script");
            }
            recipes.add(e);
            byType.merge(type, 1, Integer::sum);
        }
        JsonObject t = new JsonObject();
        byType.forEach(t::addProperty);
        JsonObject o = new JsonObject();
        o.addProperty("item", rl.toString());
        o.addProperty("name", new ItemStack(target).getHoverName().getString());
        o.addProperty("recipe_count", recipes.size());
        o.addProperty("truncated", truncated);
        o.addProperty("skipped_unreadable_recipes", skipped);
        o.add("by_type", t);
        o.add("recipes", recipes);
        o.addProperty("note", "Only recipes the game's recipe list holds. Machines with their own recipe system (for example Masterful Machinery), loot drops, trades and world generation are not included.");
        return o;
    }

    /** The local player, or an error when no world is loaded. */
    private static LocalPlayer localPlayer() {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) throw new IllegalArgumentException("not in a world");
        return p;
    }

    /** Resolve a registry id (minecraft: is assumed when no namespace is given) to a registered item. */
    private static Item resolveItem(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("missing parameter: item");
        raw = raw.trim();
        ResourceLocation rl;
        try {
            rl = new ResourceLocation(raw.contains(":") ? raw : "minecraft:" + raw);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("bad item id: " + raw);
        }
        if (!BuiltInRegistries.ITEM.containsKey(rl)) {
            throw new IllegalArgumentException("unknown item; use search_items to find the id");
        }
        return BuiltInRegistries.ITEM.get(rl);
    }

    /** Adds the stack's NBT as SNBT, capped. */
    private static void putNbt(JsonObject o, ItemStack s) {
        CompoundTag tag = s.getTag();
        if (tag == null) return;
        String snbt = tag.toString();
        boolean cut = snbt.length() > MAX_STACK_NBT_CHARS;
        o.addProperty("nbt", cut ? snbt.substring(0, MAX_STACK_NBT_CHARS) : snbt);
        o.addProperty("nbt_truncated", cut);
    }

    private static JsonObject stackJson(ItemStack s) {
        JsonObject o = new JsonObject();
        o.addProperty("id", itemId(s));
        o.addProperty("count", s.getCount());
        o.addProperty("name", s.getHoverName().getString());
        if (s.isDamageableItem()) {
            o.addProperty("damage", s.getDamageValue());
            o.addProperty("max_damage", s.getMaxDamage());
        }
        putNbt(o, s);
        return o;
    }

    /**
     * Recipes in the client's recipe list that accept the given item (tags included) as an input,
     * sorted by recipe id and paged with offset and limit. by_type counts every match, not just the page.
     */
    static JsonObject whatUses(Map<String, String> q) {
        Item target = resolveItem(q.get("item"));
        ItemStack want = new ItemStack(target);
        int limit = q.get("limit") == null ? DEFAULT_WHAT_USES : Math.max(1, Math.min(MAX_WHAT_USES, intArg(q, "limit")));
        int offset = q.get("offset") == null ? 0 : Math.max(0, intArg(q, "offset"));
        ClientLevel lvl = level();
        RegistryAccess ra = lvl.registryAccess();

        java.util.List<Recipe<?>> matched = new java.util.ArrayList<>();
        Map<String, Integer> byType = new TreeMap<>();
        int skipped = 0;
        for (Recipe<?> r : lvl.getRecipeManager().getRecipes()) {
            boolean uses;
            try {
                uses = false;
                java.util.List<Ingredient> ingList = r.getIngredients();
                for (Ingredient ing : ingList) {
                    if (ing.test(want)) {
                        uses = true;
                        break;
                    }
                }
                if (ingList.isEmpty()) {
                    // Mekanism keeps its item inputs out of getIngredients().
                    for (ModRecipes.Input in : ModRecipes.extraInputs(r)) {
                        if (in.accepts(want)) {
                            uses = true;
                            break;
                        }
                    }
                }
            } catch (Throwable t) {
                skipped++; // some modded recipes throw here
                continue;
            }
            if (!uses) continue;
            matched.add(r);
            byType.merge(String.valueOf(BuiltInRegistries.RECIPE_TYPE.getKey(r.getType())), 1, Integer::sum);
        }
        // The recipe list has no fixed order; sort so pages do not overlap.
        matched.sort(java.util.Comparator.comparing(r -> r.getId().toString()));

        JsonArray recipes = new JsonArray();
        for (int i = offset; i < matched.size() && recipes.size() < limit; i++) {
            Recipe<?> r = matched.get(i);
            JsonObject e = new JsonObject();
            e.addProperty("id", r.getId().toString());
            e.addProperty("type", String.valueOf(BuiltInRegistries.RECIPE_TYPE.getKey(r.getType())));
            putOutputs(e, ModRecipes.outputs(r, ra));
            recipes.add(e);
        }
        JsonObject t = new JsonObject();
        byType.forEach(t::addProperty);
        JsonObject o = new JsonObject();
        o.addProperty("item", BuiltInRegistries.ITEM.getKey(target).toString());
        o.addProperty("total_matched", matched.size());
        o.addProperty("offset", offset);
        o.addProperty("returned", recipes.size());
        o.addProperty("truncated", offset + recipes.size() < matched.size());
        o.addProperty("skipped_unreadable_recipes", skipped);
        o.add("by_type", t);
        o.add("recipes", recipes);
        o.addProperty("note", "Only recipes the game's recipe list holds. Machines with their own recipe system (for example Masterful Machinery), fluid and chemical inputs, loot drops, trades and world generation are not included.");
        return o;
    }

    /** The player's held item, offhand, armor and main inventory. held_only=1 returns just the hands. */
    static JsonObject inventory(Map<String, String> q) {
        boolean heldOnly = "1".equals(q.get("held_only"));
        LocalPlayer p = localPlayer();
        Inventory inv = p.getInventory();
        JsonObject o = new JsonObject();
        o.addProperty("selected_hotbar_slot", inv.selected);

        ItemStack held = inv.getSelected();
        o.add("held", held.isEmpty() ? null : stackJson(held));
        ItemStack off = inv.offhand.get(0);
        o.add("offhand", off.isEmpty() ? null : stackJson(off));

        if (!heldOnly) {
            String[] armorNames = {"feet", "legs", "chest", "head"};
            JsonArray armor = new JsonArray();
            for (int i = 0; i < inv.armor.size(); i++) {
                ItemStack s = inv.armor.get(i);
                if (s.isEmpty()) continue;
                JsonObject e = stackJson(s);
                e.addProperty("slot", armorNames[i]);
                armor.add(e);
            }
            o.add("armor", armor);

            JsonArray main = new JsonArray();
            for (int i = 0; i < inv.items.size(); i++) {
                ItemStack s = inv.items.get(i);
                if (s.isEmpty()) continue;
                JsonObject e = stackJson(s);
                e.addProperty("slot", i); // 0-8 are the hotbar
                main.add(e);
            }
            o.add("main_inventory", main);
        }
        return o;
    }

    /** Default stats and tooltip of an item by id, or of the held main-hand stack (held=1) with its NBT. */
    static JsonObject itemInfo(Map<String, String> q) {
        boolean held = "1".equals(q.get("held")) || "true".equalsIgnoreCase(q.get("held"));
        LocalPlayer p = localPlayer();
        ItemStack st;
        if (held) {
            st = p.getMainHandItem();
            if (st.isEmpty()) throw new IllegalArgumentException("main hand is empty");
        } else {
            st = new ItemStack(resolveItem(q.get("item")));
        }
        Item item = st.getItem();
        ResourceLocation rl = BuiltInRegistries.ITEM.getKey(item);

        JsonObject o = new JsonObject();
        o.addProperty("id", rl.toString());
        o.addProperty("name", st.getHoverName().getString());
        o.addProperty("mod", rl.getNamespace());
        o.addProperty("rarity", st.getRarity().name());
        o.addProperty("max_stack", item.getMaxStackSize());
        o.addProperty("max_durability", item.getMaxDamage());

        JsonArray tags = new JsonArray();
        st.getTags().limit(MAX_INFO_TAGS).forEach(t -> tags.add(t.location().toString()));
        o.add("tags", tags);

        JsonArray tip = new JsonArray();
        try {
            for (var c : st.getTooltipLines(p, TooltipFlag.NORMAL)) {
                if (tip.size() >= MAX_TOOLTIP_LINES) break;
                tip.add(c.getString());
            }
        } catch (Throwable t) {
            o.addProperty("tooltip_error", t.getClass().getSimpleName()); // mods can throw here
        }
        o.add("tooltip", tip);

        if (item.isEdible()) {
            try {
                FoodProperties fp = item.getFoodProperties();
                JsonObject f = new JsonObject();
                f.addProperty("nutrition", fp.getNutrition());
                f.addProperty("saturation_modifier", fp.getSaturationModifier());
                o.add("food", f);
            } catch (Throwable ignored) {
                // no food data
            }
        }
        try {
            o.addProperty("burn_time_ticks", ForgeHooks.getBurnTime(st, null));
        } catch (Throwable ignored) {
            // omitted when the game cannot report it
        }
        if (held) putNbt(o, st);
        return o;
    }

    /** Entities the client currently knows about, which is only those near the player. */
    static JsonObject entities(Map<String, String> q) {
        JsonObject args = new JsonObject();
        q.forEach(args::addProperty);
        JsonObject o = Probe.entities(level().entitiesForRendering(), args, false);
        o.addProperty("note", "Client-side view: only entities the server sends to this player.");
        return o;
    }

    /** Frame rate, memory and ping on this computer. */
    static JsonObject performance() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = localPlayer();
        JsonObject o = new JsonObject();
        o.addProperty("fps", mc.getFps());
        o.add("memory", Probe.memory());
        int entities = 0;
        for (var ignored : level().entitiesForRendering()) entities++;
        o.addProperty("entities_known", entities);
        o.addProperty("render_distance_chunks", mc.options.getEffectiveRenderDistance());
        var info = mc.getConnection() == null ? null : mc.getConnection().getPlayerInfo(p.getUUID());
        if (info != null) o.addProperty("ping_ms", info.getLatency());
        return o;
    }

    /** Block state plus whatever block entity data the client holds for that position. */
    static JsonObject describe(Level lvl, BlockPos pos) {
        JsonObject o = new JsonObject();
        o.add("pos", pos(pos));
        if (!isLoaded(lvl, pos)) {
            o.addProperty("loaded", false);
            return o;
        }
        o.addProperty("loaded", true);
        BlockState st = lvl.getBlockState(pos);
        o.addProperty("block", BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString());

        JsonObject props = new JsonObject();
        for (Map.Entry<Property<?>, Comparable<?>> e : st.getValues().entrySet()) {
            props.addProperty(e.getKey().getName(), propValue(e.getKey(), e.getValue()));
        }
        o.add("properties", props);

        BlockEntity be = lvl.getBlockEntity(pos);
        if (be != null) {
            JsonObject b = new JsonObject();
            b.addProperty("type", String.valueOf(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType())));
            CompoundTag tag = be.saveWithoutMetadata();
            String snbt = tag.toString();
            boolean cut = snbt.length() > MAX_NBT_CHARS;
            b.addProperty("nbt", cut ? snbt.substring(0, MAX_NBT_CHARS) : snbt);
            b.addProperty("nbt_truncated", cut);
            b.addProperty("source", "client-side copy; the server may hold more. Use /data get block for the full data.");
            o.add("block_entity", b);
        }
        return o;
    }

    /**
     * True only if the client really holds that chunk. Level#hasChunkAt reported far-away chunks as
     * loaded in testing, so look the chunk up directly (without asking for it to be created).
     */
    private static boolean isLoaded(Level lvl, BlockPos pos) {
        if (lvl.isOutsideBuildHeight(pos)) return false;
        return lvl.getChunk(pos.getX() >> 4, pos.getZ() >> 4, ChunkStatus.FULL, false) != null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String propValue(Property p, Comparable v) {
        return p.getName(v);
    }

    private static String itemId(ItemStack s) {
        return BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
    }

    /**
     * The first item output as output and the rest as other_outputs, each with item and count, and
     * chance when a run makes it only sometimes. Nothing when the recipe makes no item.
     */
    private static void putOutputs(JsonObject e, java.util.List<ModRecipes.Output> outputs) {
        JsonArray others = new JsonArray();
        for (int i = 0; i < outputs.size(); i++) {
            ModRecipes.Output out = outputs.get(i);
            JsonObject o = new JsonObject();
            o.addProperty("item", itemId(out.stack()));
            o.addProperty("count", out.stack().getCount());
            if (out.chance() < 1) o.addProperty("chance", out.chance());
            if (i == 0) e.add("output", o);
            else others.add(o);
        }
        if (others.size() > 0) e.add("other_outputs", others);
    }

    private static String lower(String s) {
        return s == null || s.isBlank() ? null : s.toLowerCase();
    }

    private static int intArg(Map<String, String> q, String key) {
        String v = q.get(key);
        if (v == null) throw new IllegalArgumentException("missing parameter: " + key);
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("parameter " + key + " must be an integer");
        }
    }

    private static JsonObject pos(BlockPos p) {
        JsonObject o = new JsonObject();
        o.addProperty("x", p.getX());
        o.addProperty("y", p.getY());
        o.addProperty("z", p.getZ());
        return o;
    }

    private static JsonObject vec(Vec3 v) {
        JsonObject o = new JsonObject();
        o.addProperty("x", v.x);
        o.addProperty("y", v.y);
        o.addProperty("z", v.z);
        return o;
    }
}
