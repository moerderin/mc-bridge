package dev.mcbridge;

import com.google.gson.JsonElement;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Item inputs and outputs that some mods keep outside the vanilla Recipe.getIngredients and
 * Recipe.getResultItem. Read by reflection, so the mod builds and loads without those mods.
 *
 * <ul>
 *   <li>Mekanism machine recipes return no ingredients. Each item input is a Mekanism
 *       ItemStackIngredient behind a getter such as getInput or getMainInput, and outputs that
 *       getResultItem leaves empty are in getters ending in OutputDefinition. The sawmill's secondary
 *       output comes with getSecondaryChance.</li>
 *   <li>EnderIO machine recipes always return an empty result item and list their outputs in
 *       getResultStacks(RegistryAccess). The sag mill lists only its guaranteed outputs there; all
 *       of them, with their chances, are in getOutputs.</li>
 * </ul>
 */
final class ModRecipes {
    private static final Class<?> MEK_ITEM_INGREDIENT = type("mekanism.api.recipes.ingredients.ItemStackIngredient");
    private static final Method MEK_REPRESENTATIONS = method(MEK_ITEM_INGREDIENT, "getRepresentations");
    private static final Method MEK_SERIALIZE = method(MEK_ITEM_INGREDIENT, "serialize");
    // InputIngredient<TYPE>.testType(TYPE), erased to Object. test() also checks the amount, so a
    // single item would not match an input that needs 4.
    private static final Method MEK_TEST_TYPE = method(MEK_ITEM_INGREDIENT, "testType", Object.class);
    private static final Map<Class<?>, Getters> GETTERS = new ConcurrentHashMap<>();
    private static final Getters NONE = new Getters(List.of(), List.of(), null, null, null);

    private ModRecipes() {}

    /** The getters of one recipe class that hold item inputs or outputs. */
    private record Getters(List<Method> inputs, List<Method> outputLists, Method resultStacks,
                           Method chanceOutputs, Method secondaryChance) {}

    /** An item the recipe makes, and the chance that one run makes it (1 when it always does). */
    record Output(ItemStack stack, double chance) {}

    /** A Mekanism item input. */
    record Input(Object ingredient) {
        /** The items it accepts, as Mekanism lists them (tags expanded). */
        List<ItemStack> items() {
            List<ItemStack> items = new ArrayList<>();
            try {
                if (MEK_REPRESENTATIONS.invoke(ingredient) instanceof List<?> list) {
                    for (Object o : list) if (o instanceof ItemStack s && !s.isEmpty()) items.add(s);
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // an ingredient that cannot list its items gives none
            }
            return items;
        }

        /** Whether it accepts this item, whatever the stack's count. */
        boolean accepts(ItemStack stack) {
            try {
                return Boolean.TRUE.equals(MEK_TEST_TYPE.invoke(ingredient, stack));
            } catch (ReflectiveOperationException | RuntimeException e) {
                return false;
            }
        }

        /** Its JSON form as the recipe file writes it: item or tag, and amount. */
        JsonElement json() throws ReflectiveOperationException {
            return (JsonElement) MEK_SERIALIZE.invoke(ingredient);
        }
    }

    /**
     * Item inputs of a recipe whose getIngredients() is empty because the mod stores them elsewhere.
     * Only Mekanism does that among the mods handled here; for other recipes the list is empty.
     */
    static List<Input> extraInputs(Recipe<?> r) {
        List<Input> inputs = new ArrayList<>();
        for (Method m : getters(r.getClass()).inputs()) {
            try {
                Object ingredient = m.invoke(r);
                if (ingredient != null) inputs.add(new Input(ingredient));
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // a getter that fails gives no input
            }
        }
        return inputs;
    }

    /**
     * Every item the recipe makes: its vanilla result item, or when that is empty the items the mod
     * lists instead, main outputs first. Empty when the recipe makes no item (for example a gas only).
     */
    static List<Output> outputs(Recipe<?> r, RegistryAccess ra) {
        List<Output> out = new ArrayList<>();
        try {
            ItemStack result = r.getResultItem(ra);
            if (result != null && !result.isEmpty()) {
                out.add(new Output(result, 1));
                return out;
            }
        } catch (Throwable ignored) {
            // some modded recipe types cannot report a result item
        }
        Getters g = getters(r.getClass());
        if (g.chanceOutputs() != null) {
            try {
                if (g.chanceOutputs().invoke(r) instanceof List<?> list) {
                    // EnderIO sag mill OutputItem: getItemStack() (empty when its tag has no item) and
                    // chance(), before any grinding ball bonus.
                    for (Object o : list) {
                        Object chance = invoke(o, "chance");
                        add(out, invoke(o, "getItemStack"), chance instanceof Number n ? n.doubleValue() : 1);
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // no outputs from this getter
            }
        } else if (g.resultStacks() != null) {
            try {
                if (g.resultStacks().invoke(r, ra) instanceof List<?> list) {
                    // EnderIO OutputStack: getItem() is empty for a fluid output.
                    for (Object o : list) add(out, invoke(o, "getItem"), 1);
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // no outputs from this getter
            }
        }
        for (Method m : g.outputLists()) {
            double chance = m.getName().startsWith("getSecondary") ? secondaryChance(r, g) : 1;
            try {
                if (!(m.invoke(r) instanceof List<?> list)) continue;
                for (Object o : list) {
                    if (o instanceof Record rec) {
                        // Mekanism output records, such as the pressurized reaction's item and gas.
                        for (RecordComponent c : rec.getClass().getRecordComponents()) {
                            if (c.getType() == ItemStack.class) add(out, c.getAccessor().invoke(rec), chance);
                        }
                    } else {
                        add(out, o, chance);
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // no outputs from this getter
            }
        }
        return out;
    }

    /** Mekanism sawmill: the chance of the secondary output, or 1 when the recipe does not say. */
    private static double secondaryChance(Recipe<?> r, Getters g) {
        if (g.secondaryChance() == null) return 1;
        try {
            return g.secondaryChance().invoke(r) instanceof Number n ? n.doubleValue() : 1;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return 1;
        }
    }

    private static void add(List<Output> out, Object o, double chance) {
        // Rounded: EnderIO chances are floats, and 0.7f reads back as 0.699999988 in a double.
        if (o instanceof ItemStack s && !s.isEmpty() && chance > 0) {
            out.add(new Output(s, Math.round(Math.min(1, chance) * 10000) / 10000.0));
        }
    }

    private static Object invoke(Object target, String name) throws ReflectiveOperationException {
        return target.getClass().getMethod(name).invoke(target);
    }

    private static Getters getters(Class<?> c) {
        return GETTERS.computeIfAbsent(c, k -> {
            try {
                return findGetters(k);
            } catch (LinkageError e) {
                // getMethods() fails when a public method names a class from a mod that is not installed
                return NONE;
            }
        });
    }

    private static Getters findGetters(Class<?> c) {
        List<Method> inputs = new ArrayList<>();
        List<Method> outputLists = new ArrayList<>();
        Method resultStacks = null;
        Method chanceOutputs = null;
        Method secondaryChance = null;
        for (Method m : c.getMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.isBridge()) continue;
            Class<?> ret = m.getReturnType();
            String name = m.getName();
            if (m.getParameterCount() == 0) {
                if (MEK_ITEM_INGREDIENT != null && MEK_ITEM_INGREDIENT.isAssignableFrom(ret)) inputs.add(m);
                else if (List.class.isAssignableFrom(ret) && name.endsWith("OutputDefinition")) outputLists.add(m);
                else if (List.class.isAssignableFrom(ret) && name.equals("getOutputs")) chanceOutputs = m;
                else if (ret == double.class && name.equals("getSecondaryChance")) secondaryChance = m;
            } else if (m.getParameterCount() == 1 && name.equals("getResultStacks")
                    && m.getParameterTypes()[0] == RegistryAccess.class && List.class.isAssignableFrom(ret)) {
                resultStacks = m;
            }
        }
        // getOutputs() is only trusted on EnderIO machine recipes, which also have getResultStacks.
        if (resultStacks == null) chanceOutputs = null;
        // getMethods() has no fixed order: sort so main inputs and outputs come before extra ones.
        Comparator<Method> order = Comparator.comparing((Method m) -> rank(m.getName())).thenComparing(Method::getName);
        inputs.sort(order);
        outputLists.sort(order);
        return new Getters(List.copyOf(inputs), List.copyOf(outputLists), resultStacks, chanceOutputs, secondaryChance);
    }

    /** Main and plain getters (getMainInput, getInput, getOutputDefinition) first, secondary ones after. */
    private static int rank(String name) {
        if (name.startsWith("getMain")) return 0;
        if (name.startsWith("getSecondary") || name.startsWith("getExtra")) return 2;
        return 1;
    }

    private static Class<?> type(String name) {
        try {
            return Class.forName(name, true, ModRecipes.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    private static Method method(Class<?> c, String name, Class<?>... params) {
        if (c == null) return null;
        try {
            return c.getMethod(name, params);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }
}
