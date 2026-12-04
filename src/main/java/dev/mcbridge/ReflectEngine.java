package dev.mcbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.BufferedReader;
import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Reads, writes and calls Java members by name. Objects that are not plain values are answered as a
 * numbered reference that later requests can use. Uses nothing from Minecraft, so the caller supplies
 * the named starting objects. Not thread safe: use it from one thread.
 */
final class ReflectEngine {
    private static final int MAX_REFS = 1000;
    private static final int MAX_TEXT = 300;
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    private final ClassLoader loader;
    private final Function<String, Object> roots;
    /** Readable names for the members the running game knows only as m_123_ or f_123_. */
    private final Map<String, String> names = new HashMap<>();
    private final Map<Integer, Object> refs = new LinkedHashMap<>();
    private final Map<Object, Integer> ids = new IdentityHashMap<>();
    private int nextRef = 1;

    ReflectEngine(ClassLoader loader, Function<String, Object> roots) {
        this.loader = loader;
        this.roots = roots;
    }

    /** Reads a TSRG file from obfuscated names to readable ones, and returns how many it holds. */
    int loadNames(BufferedReader in) throws IOException {
        names.clear();
        for (String line = in.readLine(); line != null; line = in.readLine()) {
            // Members are indented by one tab; parameters, by two, are not needed.
            if (!line.startsWith("\t") || line.startsWith("\t\t")) continue;
            String[] part = line.substring(1).split(" ");
            if (part[0].startsWith("f_") && part.length >= 2) names.put(part[0], part[1]);
            else if (part[0].startsWith("m_") && part.length >= 3) names.put(part[0], part[2]);
        }
        return names.size();
    }

    boolean hasNames() {
        return !names.isEmpty();
    }

    JsonObject handle(JsonObject request) {
        String op = string(request, "op");
        try {
            return switch (op) {
                case "members" -> members(request);
                case "inspect" -> inspect(request);
                case "get" -> get(request);
                case "set" -> set(request);
                case "call" -> call(request);
                case "new" -> construct(request);
                case "release" -> release();
                default -> throw new IllegalArgumentException("op must be members, inspect, get, set, call, new or release");
            };
        } catch (InvocationTargetException e) {
            throw new IllegalArgumentException("the method threw " + describe(e.getCause()));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception | LinkageError | AssertionError e) {
            throw new IllegalArgumentException(describe(e));
        }
    }

    private static String describe(Throwable t) {
        StringBuilder text = new StringBuilder(String.valueOf(t));
        StackTraceElement[] trace = t.getStackTrace();
        for (int i = 0; i < Math.min(6, trace.length); i++) text.append("\n  at ").append(trace[i]);
        if (t.getCause() != null && t.getCause() != t) text.append("\ncaused by ").append(t.getCause());
        return text.toString();
    }

    /** The class and, for an instance, the object a request works on. */
    private record Target(Class<?> type, Object object) {}

    private Target target(JsonObject request) throws ClassNotFoundException {
        JsonElement t = request.get("target");
        if (t == null || !t.isJsonObject()) {
            throw new IllegalArgumentException("target must be {\"root\":name}, {\"ref\":number} or {\"class\":name}");
        }
        JsonObject o = t.getAsJsonObject();
        if (o.has("class")) return new Target(find(string(o, "class")), null);
        Object value = existing(o);
        return new Target(value.getClass(), value);
    }

    private Object existing(JsonObject o) {
        if (o.has("ref")) {
            int id = o.get("ref").getAsInt();
            Object value = refs.get(id);
            if (value == null) throw new IllegalArgumentException("no reference " + id + "; it may have been released");
            return value;
        }
        String root = string(o, "root");
        Object value = roots.apply(root);
        if (value == null) throw new IllegalArgumentException("there is no " + root + " at the moment");
        return value;
    }

    private Class<?> find(String name) throws ClassNotFoundException {
        // Accept both a.b.Outer$Inner and a.b.Outer.Inner.
        String tried = name;
        while (true) {
            try {
                return Class.forName(tried, false, loader);
            } catch (ClassNotFoundException e) {
                int dot = tried.lastIndexOf('.');
                if (dot < 0) throw new ClassNotFoundException("no class " + name);
                tried = tried.substring(0, dot) + '$' + tried.substring(dot + 1);
            }
        }
    }

    /** The class, its superclasses and every interface, nearest first. */
    private static List<Class<?>> hierarchy(Class<?> type) {
        Set<Class<?>> seen = new LinkedHashSet<>();
        for (Class<?> c = type; c != null; c = c.getSuperclass()) seen.add(c);
        Deque<Class<?>> queue = new ArrayDeque<>(seen);
        while (!queue.isEmpty()) {
            for (Class<?> i : queue.poll().getInterfaces()) {
                if (seen.add(i)) queue.add(i);
            }
        }
        return new ArrayList<>(seen);
    }

    private String readable(String name) {
        return names.getOrDefault(name, name);
    }

    private boolean named(String member, String wanted) {
        return member.equals(wanted) || wanted.equals(names.get(member));
    }

    private JsonObject members(JsonObject request) throws ClassNotFoundException {
        Class<?> type = target(request).type();
        String filter = request.has("filter") ? string(request, "filter").toLowerCase() : "";
        List<String> lines = new ArrayList<>();
        for (Class<?> c : hierarchy(type)) {
            // Every class has these; they only crowd the list.
            if (c == Object.class && type != Object.class) continue;
            String owner = c == type ? "" : "  [from " + c.getName() + "]";
            if (c == type) {
                for (Constructor<?> k : c.getDeclaredConstructors()) lines.add("new" + parameters(k) + owner);
            }
            for (Field f : c.getDeclaredFields()) {
                lines.add(modifiers(f.getModifiers()) + "field " + label(f.getName()) + " : " + f.getType().getTypeName() + owner);
            }
            for (Method m : c.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge()) continue;
                lines.add(modifiers(m.getModifiers()) + "method " + label(m.getName()) + parameters(m) + " : "
                        + m.getReturnType().getTypeName() + owner);
            }
        }
        lines.removeIf(line -> !line.toLowerCase().contains(filter));
        JsonObject o = new JsonObject();
        o.addProperty("class", type.getName());
        page(o, request, "members", lines.size(), i -> new JsonPrimitive(lines.get(i)));
        return o;
    }

    private String label(String name) {
        String readable = readable(name);
        return readable.equals(name) ? name : readable + " (" + name + ")";
    }

    private static String modifiers(int m) {
        return (Modifier.isStatic(m) ? "static " : "") + (Modifier.isFinal(m) ? "final " : "");
    }

    private static String parameters(Executable e) {
        return "(" + String.join(", ", Arrays.stream(e.getParameterTypes()).map(Class::getTypeName).toList()) + ")";
    }

    private JsonObject inspect(JsonObject request) throws Exception {
        Target t = target(request);
        JsonObject o = new JsonObject();
        o.addProperty("class", t.type().getName());
        Object value = t.object();
        if (value != null) o.add("value", answer(value));
        if (value != null && value.getClass().isArray()) {
            page(o, request, "elements", Array.getLength(value), i -> answer(Array.get(value, i)));
        } else if (value instanceof Collection<?> c) {
            List<?> list = new ArrayList<>(c);
            page(o, request, "elements", list.size(), i -> answer(list.get(i)));
        } else if (value instanceof Map<?, ?> m) {
            List<Map.Entry<?, ?>> entries = new ArrayList<>(m.entrySet());
            page(o, request, "entries", entries.size(), i -> {
                JsonObject entry = new JsonObject();
                entry.add("key", answer(entries.get(i).getKey()));
                entry.add("value", answer(entries.get(i).getValue()));
                return entry;
            });
        } else {
            // The fields: of an object, or with a class as the target, its static ones.
            String filter = request.has("filter") ? string(request, "filter").toLowerCase() : "";
            List<Field> fields = new ArrayList<>();
            for (Class<?> c : hierarchy(t.type())) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) != (value == null) || f.isSynthetic()) continue;
                    if (label(f.getName()).toLowerCase().contains(filter)) fields.add(f);
                }
            }
            page(o, request, "fields", fields.size(), i -> {
                Field f = fields.get(i);
                JsonObject field = new JsonObject();
                field.addProperty("name", label(f.getName()));
                try {
                    open(f);
                    field.add("value", answer(f.get(value)));
                } catch (Exception | LinkageError e) {
                    field.addProperty("error", String.valueOf(e));
                }
                return field;
            });
        }
        return o;
    }

    private interface Item {
        JsonElement at(int index);
    }

    private static void page(JsonObject o, JsonObject request, String name, int total, Item item) {
        int offset = request.has("offset") ? Math.max(0, request.get("offset").getAsInt()) : 0;
        int limit = request.has("limit") ? Math.max(1, Math.min(MAX_LIMIT, request.get("limit").getAsInt())) : DEFAULT_LIMIT;
        JsonArray list = new JsonArray();
        for (int i = offset; i < total && i - offset < limit; i++) list.add(item.at(i));
        o.addProperty("total", total);
        o.add(name, list);
    }

    private Field field(Target t, String name) {
        for (Class<?> c : hierarchy(t.type())) {
            for (Field f : c.getDeclaredFields()) {
                if (!named(f.getName(), name)) continue;
                if (t.object() == null && !Modifier.isStatic(f.getModifiers())) {
                    throw new IllegalArgumentException(name + " is not static; give an object as the target");
                }
                open(f);
                return f;
            }
        }
        throw new IllegalArgumentException("no field " + name + " in " + t.type().getName() + "; use op members");
    }

    private static void open(java.lang.reflect.AccessibleObject member) {
        // If Java refuses, the access itself reports it; public members work either way.
        member.trySetAccessible();
    }

    private JsonObject get(JsonObject request) throws Exception {
        Target t = target(request);
        return result(field(t, string(request, "name")).get(t.object()));
    }

    private JsonObject set(JsonObject request) throws Exception {
        Target t = target(request);
        Field f = field(t, string(request, "name"));
        if (!request.has("value")) throw new IllegalArgumentException("missing value");
        Converted value = convert(request.get("value"), f.getType());
        if (value == null) throw new IllegalArgumentException("the value does not fit " + f.getType().getTypeName());
        f.set(t.object(), value.value());
        return result(f.get(t.object()));
    }

    private JsonObject call(JsonObject request) throws Exception {
        Target t = target(request);
        String name = string(request, "name");
        List<Method> candidates = new ArrayList<>();
        Set<String> signatures = new LinkedHashSet<>();
        for (Class<?> c : hierarchy(t.type())) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.isBridge() || !named(m.getName(), name)) continue;
                if (t.object() == null && !Modifier.isStatic(m.getModifiers())) continue;
                // An overridden method appears once, as the nearest class declares it.
                if (signatures.add(parameters(m))) candidates.add(m);
            }
        }
        Match<Method> match = choose(candidates, request, t.type().getName() + "." + name);
        open(match.member());
        Object returned = match.member().invoke(t.object(), match.arguments());
        if (match.member().getReturnType() == void.class) {
            JsonObject o = new JsonObject();
            o.addProperty("returned", "void");
            return o;
        }
        return result(returned);
    }

    private JsonObject construct(JsonObject request) throws Exception {
        Class<?> type = target(request).type();
        Match<Constructor<?>> match = choose(new ArrayList<>(Arrays.asList(type.getDeclaredConstructors())), request,
                "new " + type.getName());
        open(match.member());
        return result(match.member().newInstance(match.arguments()));
    }

    private record Match<E extends Executable>(E member, Object[] arguments) {}

    private <E extends Executable> Match<E> choose(List<E> candidates, JsonObject request, String what)
            throws ClassNotFoundException {
        JsonArray args = request.has("args") ? request.getAsJsonArray("args") : new JsonArray();
        JsonArray types = request.has("types") ? request.getAsJsonArray("types") : null;
        List<Match<E>> best = new ArrayList<>();
        int bestCost = Integer.MAX_VALUE;
        for (E candidate : candidates) {
            Class<?>[] wanted = candidate.getParameterTypes();
            if (wanted.length != args.size() || types != null && !sameTypes(wanted, types)) continue;
            Object[] values = new Object[wanted.length];
            int cost = 0;
            boolean fits = true;
            for (int i = 0; i < wanted.length && fits; i++) {
                Converted c = convert(args.get(i), wanted[i]);
                if (c == null) fits = false;
                else {
                    values[i] = c.value();
                    cost += c.cost();
                }
            }
            if (!fits || cost > bestCost) continue;
            if (cost < bestCost) best.clear();
            bestCost = cost;
            best.add(new Match<>(candidate, values));
        }
        if (best.size() == 1) return best.get(0);
        List<String> shown = (best.isEmpty() ? candidates : best.stream().map(Match::member).toList()).stream()
                .map(e -> parameters(e)).toList();
        if (candidates.isEmpty()) throw new IllegalArgumentException("nothing called " + what + "; use op members");
        throw new IllegalArgumentException((best.isEmpty() ? "no signature of " + what + " fits the args"
                : "several signatures of " + what + " fit; give types") + ": " + String.join(" ", shown));
    }

    private static boolean sameTypes(Class<?>[] wanted, JsonArray given) {
        if (wanted.length != given.size()) return false;
        for (int i = 0; i < wanted.length; i++) {
            String name = given.get(i).getAsString();
            if (!name.equals(wanted[i].getTypeName()) && !name.equals(wanted[i].getSimpleName())) return false;
        }
        return true;
    }

    /** A value ready to pass, and how far it is from what was written: lower is a better fit. */
    private record Converted(Object value, int cost) {}

    /** @return the JSON value as the given type, or null if it cannot be one */
    private Converted convert(JsonElement json, Class<?> type) throws ClassNotFoundException {
        if (json == null || json.isJsonNull()) return type.isPrimitive() ? null : new Converted(null, 1);
        if (json.isJsonObject()) {
            JsonObject o = json.getAsJsonObject();
            Object value;
            if (o.has("class")) value = find(string(o, "class"));
            else if (o.has("ref") || o.has("root")) value = existing(o);
            else return null;
            if (!boxed(type).isInstance(value)) return null;
            return new Converted(value, value.getClass() == boxed(type) ? 0 : 1);
        }
        if (json.isJsonArray()) {
            JsonArray array = json.getAsJsonArray();
            if (type.isArray()) {
                Object made = Array.newInstance(type.getComponentType(), array.size());
                int cost = 1;
                for (int i = 0; i < array.size(); i++) {
                    Converted c = convert(array.get(i), type.getComponentType());
                    if (c == null) return null;
                    Array.set(made, i, c.value());
                    cost += c.cost();
                }
                return new Converted(made, cost);
            }
            List<Object> list = new ArrayList<>();
            for (JsonElement e : array) {
                Converted c = convert(e, Object.class);
                if (c == null) return null;
                list.add(c.value());
            }
            if (type.isInstance(list)) return new Converted(list, 2);
            Set<Object> set = new LinkedHashSet<>(list);
            return type.isInstance(set) ? new Converted(set, 3) : null;
        }
        return primitive(json.getAsJsonPrimitive(), boxed(type));
    }

    private static Converted primitive(JsonPrimitive json, Class<?> type) {
        if (json.isBoolean()) {
            return type.isAssignableFrom(Boolean.class) ? new Converted(json.getAsBoolean(), type == Boolean.class ? 0 : 5) : null;
        }
        if (json.isString()) {
            String text = json.getAsString();
            if (type == String.class) return new Converted(text, 0);
            if (type == Character.class) return text.length() == 1 ? new Converted(text.charAt(0), 1) : null;
            if (type.isEnum()) {
                for (Object constant : type.getEnumConstants()) {
                    if (((Enum<?>) constant).name().equals(text)) return new Converted(constant, 1);
                }
                return null;
            }
            return type.isAssignableFrom(String.class) ? new Converted(text, 5) : null;
        }
        BigDecimal number = json.getAsBigDecimal();
        try {
            if (type == Integer.class) return new Converted(number.intValueExact(), 0);
            if (type == Long.class) return new Converted(number.longValueExact(), 1);
            if (type == Short.class) return new Converted(number.shortValueExact(), 3);
            if (type == Byte.class) return new Converted(number.byteValueExact(), 4);
            if (type == BigInteger.class) return new Converted(number.toBigIntegerExact(), 3);
        } catch (ArithmeticException e) {
            return null; // has a fraction, or is too large
        }
        if (type == Double.class) return new Converted(number.doubleValue(), 2);
        if (type == Float.class) return new Converted(number.floatValue(), 3);
        if (type == BigDecimal.class) return new Converted(number, 3);
        Object plain;
        try {
            plain = number.intValueExact();
        } catch (ArithmeticException notInt) {
            try {
                plain = number.longValueExact();
            } catch (ArithmeticException notLong) {
                plain = number.doubleValue();
            }
        }
        return type.isInstance(plain) ? new Converted(plain, 6) : null;
    }

    private static Class<?> boxed(Class<?> type) {
        return type.isPrimitive() ? Array.get(Array.newInstance(type, 1), 0).getClass() : type;
    }

    private JsonObject result(Object value) {
        JsonObject o = new JsonObject();
        o.add("result", answer(value));
        return o;
    }

    /** Plain values as themselves; anything else as a reference with its class and text. */
    private JsonElement answer(Object value) {
        if (value == null) return JsonNull.INSTANCE;
        if (value instanceof Boolean b) return new JsonPrimitive(b);
        if (value instanceof Number n && (n instanceof Integer || n instanceof Long || n instanceof Short
                || n instanceof Byte || n instanceof BigInteger || n instanceof BigDecimal)) {
            return new JsonPrimitive(n);
        }
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            return Double.isFinite(d) ? new JsonPrimitive((Number) value) : new JsonPrimitive(value.toString());
        }
        if (value instanceof Character c) return new JsonPrimitive(String.valueOf(c));
        if (value instanceof String s && s.length() <= MAX_TEXT) return new JsonPrimitive(s);
        JsonObject o = new JsonObject();
        o.addProperty("ref", remember(value));
        o.addProperty("class", value.getClass().getName());
        if (value instanceof Collection<?> c) o.addProperty("size", c.size());
        else if (value instanceof Map<?, ?> m) o.addProperty("size", m.size());
        else if (value.getClass().isArray()) o.addProperty("size", Array.getLength(value));
        else {
            try {
                String text = String.valueOf(value);
                o.addProperty("text", text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) + "..." : text);
            } catch (Throwable t) {
                o.addProperty("text", "(toString failed: " + t.getClass().getSimpleName() + ")");
            }
        }
        return o;
    }

    private int remember(Object value) {
        Integer known = ids.get(value);
        if (known != null) return known;
        if (refs.size() >= MAX_REFS) {
            var oldest = refs.entrySet().iterator();
            ids.remove(oldest.next().getValue());
            oldest.remove();
        }
        int id = nextRef++;
        refs.put(id, value);
        ids.put(value, id);
        return id;
    }

    private JsonObject release() {
        JsonObject o = new JsonObject();
        o.addProperty("released", refs.size());
        refs.clear();
        ids.clear();
        return o;
    }

    private static String string(JsonObject o, String name) {
        JsonElement v = o.get(name);
        if (v == null || !v.isJsonPrimitive()) throw new IllegalArgumentException("missing " + name);
        return v.getAsString();
    }
}
