package dev.mcbridge.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Read-only file tools. Everything here reads files inside the instance folder. Nothing is written,
 * deleted, renamed or executed, and the game, its ports and the network are never contacted. Results
 * come straight from files. Config and script files can hold secrets, so the output is only masked
 * for IPv4 addresses.
 */
final class PackFiles {
    private static final int MAX_FILE_BYTES = 1024 * 1024;
    private static final int READ_MAX_LINES = 400;
    private static final int READ_MAX_CHARS = 40000;
    private static final int SEARCH_MAX_CHARS = 40000;
    private static final int RECIPE_MAX_CHARS = 20000;
    private static final int LINE_MAX_CHARS = 500;
    private static final int QUEST_EXCERPT_LINES = 30;

    private static final List<String> TEXT_EXTS = List.of(".cfg", ".js", ".json", ".json5", ".md", ".properties",
            ".snbt", ".toml", ".txt", ".yaml", ".yml");
    private static final Set<String> PROTECTED_DIRS =
            Set.of("saves", "journeymap", "mcbridge", "logs", "crash-reports");
    private static final Set<String> PROTECTED_FILES = Set.of("options.txt", "servers.dat", "usercache.json",
            ".mcp.json", "manifest.json", "minecraftinstance.json");
    private static final Pattern SECRET = Pattern.compile("token|secret|password|apikey", Pattern.CASE_INSENSITIVE);

    /** Area name to folder relative to the instance. */
    private static final Map<String, String> AREAS = new LinkedHashMap<>();

    static {
        AREAS.put("kubejs", "kubejs");
        AREAS.put("kubejs_assets", "kubejs/assets");
        AREAS.put("config", "config");
        AREAS.put("defaultconfigs", "defaultconfigs");
        AREAS.put("quests", "config/ftbquests");
        AREAS.put("books", "patchouli_books");
    }

    private static final Pattern RECIPE_ENTRY = Pattern.compile("data/([^/]+)/recipes/(.+)\\.json");
    private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9_.-]+");
    private static final Pattern RECIPE_PATH = Pattern.compile("[a-z0-9_./-]+");
    private static final Pattern QUESTS_KEY = unicode("(?<![\\w.])quests:\\s*\\[");
    private static final Pattern LANG_KEY = Pattern.compile("\\{([A-Za-z0-9_.\\-]+)\\}");
    private static final Pattern TITLE = stringValue("title");
    private static final Pattern ID = stringValue("id");

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    private final Path instance;

    // Caches for the recipe index and the lang map. Both are per process.
    private String recipeStamp;
    private Map<String, List<String[]>> recipeIndex = new HashMap<>();
    private Set<String> recipeNamespaces = new HashSet<>();
    private List<String> jarErrors = new ArrayList<>();
    private int jarsIndexed;
    private int entriesIndexed;
    private double indexSeconds;
    private String langKey;
    private Map<String, String> lang = new HashMap<>();
    private List<String> langSources = new ArrayList<>();

    PackFiles(Path instance) {
        this.instance = instance;
    }

    private static Pattern unicode(String regex) {
        return Pattern.compile(regex, Pattern.UNICODE_CHARACTER_CLASS);
    }

    private static Pattern stringValue(String key) {
        return unicode("(?<![\\w.])" + key + ":\\s*\"((?:[^\"\\\\]|\\\\.)*+)\"");
    }

    // ---- helpers ----

    /** The length of the value as JSON with a space after every comma and colon, for the output caps. */
    private static int size(JsonElement e) {
        if (e.isJsonArray()) {
            int total = 2 + 2 * Math.max(0, e.getAsJsonArray().size() - 1);
            for (JsonElement item : e.getAsJsonArray()) total += size(item);
            return total;
        }
        if (e.isJsonObject()) {
            int total = 2 + 2 * Math.max(0, e.getAsJsonObject().size() - 1);
            for (Map.Entry<String, JsonElement> field : e.getAsJsonObject().entrySet()) {
                total += field.getKey().length() + 4 + size(field.getValue()); // two quotes, colon, space
            }
            return total;
        }
        return GSON.toJson(e).length();
    }

    private static String clip(String s) {
        return s.length() <= LINE_MAX_CHARS ? s : Util.head(s, LINE_MAX_CHARS) + " ...[line cut]";
    }

    /** The path with every link followed, as far as it exists. */
    private static Path real(Path p) throws IOException {
        Path absolute = p.toAbsolutePath().normalize();
        if (Files.exists(absolute)) return absolute.toRealPath();
        Path parent = absolute.getParent();
        return parent == null ? absolute : real(parent).resolve(absolute.getFileName());
    }

    private Path root() throws IOException {
        return real(instance);
    }

    private String rel(Path p) throws IOException {
        return root().relativize(real(p)).toString().replace('\\', '/');
    }

    private static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }

    private static String fileName(Path p) {
        return p.getFileName().toString();
    }

    private static String suffix(Path p) {
        String name = fileName(p);
        int dot = name.lastIndexOf('.');
        return dot > 0 && dot < name.length() - 1 ? lower(name.substring(dot)) : "";
    }

    private static void checkName(String name) {
        String low = lower(name);
        if (PROTECTED_DIRS.contains(low) || PROTECTED_FILES.contains(low)) {
            throw new Util.ToolError("'" + name + "' is a protected name and is never read");
        }
        if (SECRET.matcher(name).find()) {
            throw new Util.ToolError("'" + name + "' has a token/secret/password/apikey name and is never read");
        }
    }

    private record Area(String key, Path base) {
        boolean prunesAssets() {
            return key.equals("kubejs");
        }
    }

    private Area area(JsonObject args) throws IOException {
        JsonElement given = Util.get(args, "area");
        String name = given != null && given.isJsonPrimitive() ? given.getAsString() : null;
        String key = name == null ? "" : lower(name.strip());
        if (PROTECTED_DIRS.contains(key)) throw new Util.ToolError("area '" + key + "' is protected and is never read");
        String folder = AREAS.get(key);
        if (folder == null) {
            throw new Util.ToolError("unknown area " + (name == null ? "None" : "'" + name + "'") + "; use one of: "
                    + String.join(", ", AREAS.keySet()));
        }
        Path base = real(instance.resolve(folder));
        if (!base.startsWith(root()) || !Files.isDirectory(base)) {
            throw new Util.ToolError("area folder not found in the instance: " + folder);
        }
        return new Area(key, base);
    }

    /** Resolves a caller-supplied relative path and proves that it stays inside base. */
    private static Path resolveInside(Path base, String rel) throws IOException {
        if (rel == null || rel.isBlank()) throw new Util.ToolError("path is required");
        if (rel.indexOf('\0') >= 0) throw new Util.ToolError("invalid path");
        String raw = rel.strip();
        if (raw.matches("(?s)[A-Za-z]:.*") || raw.startsWith("/") || raw.startsWith("\\") || raw.startsWith("~")) {
            throw new Util.ToolError(
                    "absolute and drive-letter paths are not allowed; give a path relative to the area");
        }
        List<String> parts = new ArrayList<>();
        for (String part : raw.replace('\\', '/').split("/")) {
            if (!part.isEmpty() && !part.equals(".")) parts.add(part);
        }
        if (parts.contains("..")) throw new Util.ToolError("'..' is not allowed");
        if (parts.isEmpty()) throw new Util.ToolError("path is empty");
        Path current = base;
        for (String part : parts) {
            if (part.contains(":")) throw new Util.ToolError("':' is not allowed in path names");
            // Windows drops trailing dots and spaces, which would get a name past the checks.
            if (part.endsWith(".") || part.endsWith(" ")) throw new Util.ToolError("invalid path");
            checkName(part);
            try {
                current = current.resolve(part);
            } catch (InvalidPathException e) {
                throw new Util.ToolError("invalid path");
            }
            if (Files.isSymbolicLink(current)) throw new Util.ToolError("symlinks are not followed");
        }
        Path target = real(current);
        if (!target.startsWith(base)) throw new Util.ToolError("path resolves outside its area");
        // The real names can differ from the given ones (Windows short names, junctions): check them too.
        for (Path part : base.relativize(target)) {
            if (!part.toString().isEmpty()) checkName(part.toString());
        }
        return target;
    }

    /** Readable text files under base, skipping protected and secret-named items and links. */
    private static List<Path> textFiles(Path base, boolean pruneAssets) throws IOException {
        List<Path> out = new ArrayList<>();
        walk(base, base, pruneAssets, out, new HashSet<>());
        return out;
    }

    private static void walk(Path base, Path folder, boolean pruneAssets, List<Path> out, Set<Path> seen) {
        List<Path> children;
        try (Stream<Path> list = Files.list(folder)) {
            if (!seen.add(folder.toRealPath())) return; // a link back to a folder already walked
            children = new ArrayList<>(list.toList());
        } catch (IOException e) {
            return; // an unreadable folder is skipped
        }
        children.sort(Comparator.comparing(PackFiles::fileName));
        for (Path p : children) {
            String name = fileName(p);
            if (Files.isDirectory(p) || Files.isSymbolicLink(p)) continue;
            if (!TEXT_EXTS.contains(suffix(p))) continue;
            if (PROTECTED_FILES.contains(lower(name)) || SECRET.matcher(name).find()) continue;
            if (inside(base, p)) out.add(p);
        }
        for (Path p : children) {
            String name = fileName(p);
            if (!Files.isDirectory(p) || Files.isSymbolicLink(p)) continue;
            if (PROTECTED_DIRS.contains(lower(name)) || SECRET.matcher(name).find()) continue;
            if (pruneAssets && lower(name).equals("assets")) continue;
            if (inside(base, p)) walk(base, p, pruneAssets, out, seen);
        }
    }

    private static boolean inside(Path base, Path p) {
        try {
            return p.toRealPath().startsWith(base);
        } catch (IOException e) {
            return false;
        }
    }

    private static byte[] readLimited(Path p) throws IOException {
        long size = Files.size(p);
        if (size > MAX_FILE_BYTES) {
            throw new Util.ToolError(String.format(Locale.ROOT, "file is %,d bytes; the limit is 1 MB", size));
        }
        return Files.readAllBytes(p);
    }

    private static List<String> readLines(Path p) throws IOException {
        byte[] data = readLimited(p);
        for (byte b : data) {
            if (b == 0) throw new Util.ToolError("file looks binary");
        }
        return Util.splitLines(new String(data, StandardCharsets.UTF_8));
    }

    private static String numbered(List<String> lines, int index) {
        return (index + 1) + ": " + clip(Util.maskIps(lines.get(index)));
    }

    private static String requiredText(JsonObject args) {
        JsonElement e = Util.get(args, "text");
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString() || e.getAsString().isBlank()) {
            throw new Util.ToolError("text is required");
        }
        return e.getAsString().strip();
    }

    // ---- read_pack_file ----

    JsonObject readPackFile(JsonObject args) throws IOException {
        Area area = area(args);
        String path = Util.string(args, "path");
        Path target = resolveInside(area.base, path);
        if (area.prunesAssets()) {
            for (Path part : area.base.relativize(target)) {
                if (part.toString().equalsIgnoreCase("assets")) {
                    throw new Util.ToolError("files under kubejs/assets are read with area 'kubejs_assets'");
                }
            }
        }
        if (!Files.isRegularFile(target)) {
            throw new Util.ToolError("no such file in area " + area.key + ": " + path);
        }
        if (!TEXT_EXTS.contains(suffix(target))) {
            throw new Util.ToolError("only text files can be read: " + String.join(", ", TEXT_EXTS));
        }

        int start = Util.clamp(args, "start_line", 1, 1, 1_000_000_000);
        int end = Util.clamp(args, "end_line", start + 199, 1, 1_000_000_000);
        if (end < start) throw new Util.ToolError("end_line must be >= start_line");
        boolean lineCapped = false;
        if (end - start + 1 > READ_MAX_LINES) {
            end = start + READ_MAX_LINES - 1;
            lineCapped = true;
        }

        List<String> lines = readLines(target);
        List<String> out = new ArrayList<>();
        int used = 0;
        boolean charCapped = false;
        Integer last = null;
        for (int n = start; n <= Math.min(end, lines.size()); n++) {
            String row = String.format(Locale.ROOT, "%6d: %s", n, clip(Util.maskIps(lines.get(n - 1))));
            if (used + row.length() + 1 > READ_MAX_CHARS) {
                charCapped = true;
                break;
            }
            out.add(row);
            used += row.length() + 1;
            last = n;
        }
        JsonObject o = new JsonObject();
        o.addProperty("area", area.key);
        o.addProperty("file", rel(target));
        o.addProperty("total_lines", lines.size());
        o.addProperty("start_line", start);
        o.addProperty("returned_through_line", last);
        o.addProperty("lines_returned", out.size());
        o.addProperty("line_cap_applied", lineCapped);
        o.addProperty("char_cap_applied", charCapped);
        o.addProperty("text", String.join("\n", out));
        o.addProperty("note", "Read straight from the file, which may hold secrets (config and scripts). "
                + "IPv4 addresses are masked as x.x.x.x.");
        return o;
    }

    // ---- search_pack_files ----

    JsonObject searchPackFiles(JsonObject args) throws IOException {
        String text = requiredText(args);
        String needle = lower(text);
        if (needle.length() > 200) throw new Util.ToolError("text must be 200 characters or fewer");
        Area area = area(args);
        int maxResults = Util.clamp(args, "max_results", 30, 1, 200);
        int context = Util.clamp(args, "context", 2, 0, 10);

        JsonArray hits = new JsonArray();
        int used = 0;
        int totalHits = 0;
        int scanned = 0;
        int skippedLarge = 0;
        int skippedBinary = 0;
        boolean truncated = false;
        for (Path p : textFiles(area.base, area.prunesAssets())) {
            if (Files.size(p) > MAX_FILE_BYTES) {
                skippedLarge++;
                continue;
            }
            List<String> lines;
            try {
                lines = readLines(p);
            } catch (Util.ToolError e) {
                skippedBinary++;
                continue;
            }
            scanned++;
            for (int i = 0; i < lines.size(); i++) {
                if (!lower(lines.get(i)).contains(needle)) continue;
                totalHits++;
                if (truncated || hits.size() >= maxResults) continue;
                JsonObject hit = new JsonObject();
                hit.addProperty("file", rel(p));
                hit.addProperty("line", i + 1);
                hit.addProperty("match", clip(Util.maskIps(lines.get(i))));
                JsonArray before = new JsonArray();
                for (int n = Math.max(0, i - context); n < i; n++) before.add(numbered(lines, n));
                hit.add("before", before);
                JsonArray after = new JsonArray();
                for (int n = i + 1; n < Math.min(lines.size(), i + context + 1); n++) after.add(numbered(lines, n));
                hit.add("after", after);
                int size = size(hit);
                if (used + size > SEARCH_MAX_CHARS) {
                    truncated = true;
                    continue;
                }
                hits.add(hit);
                used += size;
            }
        }

        JsonObject o = new JsonObject();
        o.addProperty("area", area.key);
        o.addProperty("folder", rel(area.base));
        o.addProperty("query", text);
        o.addProperty("total_hits", totalHits);
        o.addProperty("returned_hits", hits.size());
        o.addProperty("files_scanned", scanned);
        o.addProperty("files_skipped_over_1mb", skippedLarge);
        o.addProperty("files_skipped_binary", skippedBinary);
        o.addProperty("output_truncated", truncated);
        o.add("hits", hits);
        o.addProperty("note", "Case-insensitive substring search. Results come straight from files, including "
                + "config and script files that can hold secrets. IPv4 addresses are masked. Protected folders and "
                + "names containing token, secret, password or apikey are skipped.");
        return o;
    }

    // ---- read_recipe_source ----

    private static List<Path> jars(Path mods) throws IOException {
        if (!Files.isDirectory(mods)) return List.of();
        try (Stream<Path> list = Files.list(mods)) {
            return list.filter(p -> lower(fileName(p)).endsWith(".jar"))
                    .sorted(Comparator.comparing((Path p) -> lower(fileName(p))))
                    .toList();
        }
    }

    /** Changes whenever a jar is added, removed or replaced. */
    private static String modsStamp(Path mods) throws IOException {
        if (!Files.isDirectory(mods)) return null;
        List<Path> jars = jars(mods);
        FileTime newest = Files.getLastModifiedTime(mods);
        for (Path jar : jars) {
            try {
                FileTime time = Files.getLastModifiedTime(jar);
                if (time.compareTo(newest) > 0) newest = time;
            } catch (IOException ignored) {
                // gone since it was listed
            }
        }
        return newest + " " + jars.size();
    }

    private void indexMods(Path mods, String stamp) throws IOException {
        long started = System.nanoTime();
        Map<String, List<String[]>> index = new HashMap<>();
        Set<String> namespaces = new HashSet<>();
        List<String> errors = new ArrayList<>();
        int jarCount = 0;
        int entries = 0;
        for (Path jar : jars(mods)) {
            jarCount++;
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                for (ZipEntry entry : Collections.list(zip.entries())) {
                    Matcher m = RECIPE_ENTRY.matcher(entry.getName());
                    if (!m.matches()) continue;
                    index.computeIfAbsent(m.group(1) + ":" + m.group(2), k -> new ArrayList<>())
                            .add(new String[] {fileName(jar), entry.getName()});
                    namespaces.add(m.group(1));
                    entries++;
                }
            } catch (IOException | IllegalArgumentException e) {
                errors.add(fileName(jar) + ": " + e.getMessage());
            }
        }
        recipeStamp = stamp;
        recipeIndex = index;
        recipeNamespaces = namespaces;
        jarErrors = errors;
        jarsIndexed = jarCount;
        entriesIndexed = entries;
        indexSeconds = (System.nanoTime() - started) / 1e9;
    }

    private String recipeHint(String ns) {
        String base = "Not found as a file in mods/ or kubejs/data. Recipes made by KubeJS scripts or custom "
                + "registries (for example the pack's Masterful Machinery recipes) are not files: use "
                + "search_pack_files with the item id in area 'kubejs'.";
        if (!recipeNamespaces.contains(ns)) {
            return base + " No jar in mods/ has data/" + ns + "/recipes/ at all."
                    + (ns.equals("minecraft") ? " Vanilla minecraft: recipes ship in the game jar, not in mods/." : "");
        }
        return base + " Namespace '" + ns + "' does exist in mods/, but has no recipe at this path.";
    }

    JsonObject readRecipeSource(JsonObject args) throws IOException {
        JsonElement raw = Util.get(args, "recipe_id");
        if (raw == null || !raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isString()
                || raw.getAsString().isBlank()) {
            throw new Util.ToolError("recipe_id is required, e.g. mekanism:crushing/iron");
        }
        String id = raw.getAsString().strip();
        if (id.endsWith(".json")) id = id.substring(0, id.length() - 5);
        int colon = id.indexOf(':');
        String ns = colon < 0 ? "minecraft" : id.substring(0, colon);
        String path = colon < 0 ? id : id.substring(colon + 1);
        if (!NAMESPACE.matcher(ns).matches() || !RECIPE_PATH.matcher(path).matches() || path.contains("..")
                || path.startsWith("/") || path.endsWith("/") || path.contains("//")) {
            throw new Util.ToolError("recipe_id must look like namespace:path, e.g. mekanism:crushing/iron");
        }

        Path mods = instance.resolve("mods");
        String stamp = modsStamp(mods);
        boolean rebuilt = false;
        if (stamp != null && !stamp.equals(recipeStamp) || stamp == null && recipeStamp != null) {
            indexMods(mods, stamp);
            rebuilt = true;
        }

        JsonArray matches = new JsonArray();
        int budget = RECIPE_MAX_CHARS;
        for (String[] found : recipeIndex.getOrDefault(ns + ":" + path, List.of())) {
            JsonObject match = new JsonObject();
            match.addProperty("source", "mods/" + found[0]);
            match.addProperty("entry", found[1]);
            matches.add(match);
            if (budget <= 0) {
                match.addProperty("omitted", "output cap reached");
                continue;
            }
            try (ZipFile zip = new ZipFile(mods.resolve(found[0]).toFile())) {
                ZipEntry entry = zip.getEntry(found[1]);
                if (entry == null) throw new IOException("entry is gone");
                try (InputStream in = zip.getInputStream(entry)) {
                    String data = new String(in.readNBytes(MAX_FILE_BYTES), StandardCharsets.UTF_8);
                    String shown = Util.maskIps(Util.head(data, budget));
                    budget -= shown.length();
                    match.addProperty("chars", data.length());
                    match.addProperty("text_truncated", data.length() > shown.length());
                    match.addProperty("text", shown);
                }
            } catch (IOException e) {
                match.addProperty("error", String.valueOf(e.getMessage()));
            }
        }

        Path data = real(instance.resolve("kubejs").resolve("data"));
        if (Files.isDirectory(data) && data.startsWith(root())) {
            Path file;
            try {
                file = resolveInside(data, ns + "/recipes/" + path + ".json");
            } catch (Util.ToolError e) {
                file = null;
            }
            if (file != null && Files.isRegularFile(file)) {
                String text = Util.maskIps(new String(readLimited(file), StandardCharsets.UTF_8));
                String shown = Util.head(text, Math.max(budget, 0));
                JsonObject match = new JsonObject();
                match.addProperty("source", "kubejs/data");
                match.addProperty("entry", rel(file));
                match.addProperty("chars", text.length());
                match.addProperty("text_truncated", text.length() > shown.length());
                match.addProperty("text", shown);
                matches.add(match);
            }
        }

        JsonObject index = new JsonObject();
        index.addProperty("jars_indexed", jarsIndexed);
        index.addProperty("recipe_entries_indexed", entriesIndexed);
        index.addProperty("index_rebuilt_this_call", rebuilt);
        index.addProperty("index_build_seconds", Math.round(indexSeconds * 1000) / 1000.0);
        JsonArray errors = new JsonArray();
        jarErrors.stream().limit(10).forEach(errors::add);
        index.add("jar_read_errors", errors);

        JsonObject o = new JsonObject();
        o.addProperty("recipe_id", ns + ":" + path);
        o.addProperty("found", !matches.isEmpty());
        o.addProperty("match_count", matches.size());
        o.add("matches", matches);
        o.add("index", index);
        if (matches.isEmpty()) o.addProperty("hint", recipeHint(ns));
        return o;
    }

    // ---- search_quests ----

    /** Per character: brace and bracket depth before it, and whether it is inside a quoted string. */
    private static final class Scan {
        final int[] depth;
        final boolean[] quoted;

        Scan(String s) {
            depth = new int[s.length()];
            quoted = new boolean[s.length()];
            int level = 0;
            boolean inString = false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                depth[i] = level;
                if (inString) {
                    quoted[i] = true;
                    if (c == '\\' && i + 1 < s.length()) {
                        depth[i + 1] = level;
                        quoted[i + 1] = true;
                        i++;
                    } else if (c == '"') {
                        inString = false;
                    }
                } else if (c == '"') {
                    inString = true;
                } else if (c == '{' || c == '[') {
                    level++;
                } else if (c == '}' || c == ']') {
                    level--;
                }
            }
        }

        String valueAt(String s, Pattern key, int level) {
            Matcher m = key.matcher(s);
            while (m.find()) {
                if (depth[m.start()] == level && !quoted[m.start()]) return m.group(1);
            }
            return null;
        }
    }

    /** Start and end of each quest {...} inside the chapter's top-level quests: [ ... ] list. */
    private static List<int[]> questBlocks(String s, Scan scan) {
        List<int[]> blocks = new ArrayList<>();
        Matcher m = QUESTS_KEY.matcher(s);
        int j = -1;
        while (m.find()) {
            if (scan.depth[m.start()] == 1 && !scan.quoted[m.start()]) {
                j = m.end();
                break;
            }
        }
        if (j < 0) return blocks;
        int n = s.length();
        while (j < n) {
            if (scan.quoted[j]) {
                j++;
                continue;
            }
            char c = s.charAt(j);
            if (c == ']' && scan.depth[j] == 2) break;
            if (c == '{' && scan.depth[j] == 2) {
                int k = j + 1;
                while (k < n && !(s.charAt(k) == '}' && scan.depth[k] == 3 && !scan.quoted[k])) k++;
                if (k >= n) break;
                blocks.add(new int[] {j, k + 1});
                j = k + 1;
                continue;
            }
            j++;
        }
        return blocks;
    }

    private Map<String, String> langMap() throws IOException {
        List<Path> files = new ArrayList<>();
        Path assets = instance.resolve("kubejs").resolve("assets");
        if (Files.isDirectory(assets)) {
            try (Stream<Path> namespaces = Files.list(assets)) {
                for (Path namespace : namespaces.toList()) {
                    Path file = namespace.resolve("lang").resolve("en_us.json");
                    if (Files.isRegularFile(file)) files.add(file);
                }
            }
        }
        // The quest localizer's file goes last, so its texts win.
        files.sort(Comparator
                .comparing((Path f) -> fileName(f.getParent().getParent()).equals("ftbquestlocalizer"))
                .thenComparing(f -> lower(f.toString())));
        StringBuilder key = new StringBuilder();
        for (Path f : files) key.append(f).append('|').append(Files.getLastModifiedTime(f)).append('\n');
        if (!key.toString().equals(langKey)) {
            Map<String, String> merged = new HashMap<>();
            List<String> sources = new ArrayList<>();
            for (Path f : files) {
                if (Files.isSymbolicLink(f)) continue;
                try {
                    JsonElement data = JsonParser.parseString(new String(readLimited(f), StandardCharsets.UTF_8));
                    if (!data.isJsonObject()) continue;
                    for (Map.Entry<String, JsonElement> e : data.getAsJsonObject().entrySet()) {
                        if (e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isString()) {
                            merged.put(e.getKey(), e.getValue().getAsString());
                        }
                    }
                    sources.add(rel(f));
                } catch (IOException | JsonParseException | Util.ToolError ignored) {
                    // an unreadable lang file is left out
                }
            }
            langKey = key.toString();
            lang = merged;
            langSources = sources;
        }
        return lang;
    }

    private static String translate(String s, Map<String, String> lang) {
        return LANG_KEY.matcher(s)
                .replaceAll(m -> Matcher.quoteReplacement(lang.getOrDefault(m.group(1), m.group())));
    }

    JsonObject searchQuests(JsonObject args) throws IOException {
        String needle = lower(requiredText(args));
        int maxResults = Util.clamp(args, "max_results", 20, 1, 100);

        Path chapters = real(instance.resolve("config/ftbquests/quests/chapters"));
        if (!Files.isDirectory(chapters) || !chapters.startsWith(root())) {
            JsonObject o = new JsonObject();
            o.addProperty("found", false);
            JsonArray looked = new JsonArray();
            looked.add("config/ftbquests/quests/chapters (not found)");
            o.add("looked_in", looked);
            o.addProperty("message", "No FTB Quests chapter folder at config/ftbquests/quests/chapters, so quests "
                    + "were not searched. Nothing was guessed from other folders.");
            return o;
        }

        Map<String, String> lang = langMap();
        List<Path> files;
        try (Stream<Path> list = Files.list(chapters)) {
            files = list.filter(p -> lower(fileName(p)).endsWith(".snbt"))
                    .sorted(Comparator.comparing((Path p) -> lower(fileName(p))))
                    .toList();
        }
        JsonArray hits = new JsonArray();
        int used = 0;
        boolean truncated = false;
        int totalHits = 0;
        int questsScanned = 0;
        int chaptersScanned = 0;
        int chaptersSkipped = 0;
        for (Path p : files) {
            if (Files.isSymbolicLink(p) || PROTECTED_FILES.contains(lower(fileName(p)))
                    || SECRET.matcher(fileName(p)).find() || Files.size(p) > MAX_FILE_BYTES) {
                chaptersSkipped++;
                continue;
            }
            String s = Util.readText(p).replace("\r\n", "\n").replace('\r', '\n');
            chaptersScanned++;
            Scan scan = new Scan(s);
            String chapterTitle = scan.valueAt(s, TITLE, 1);
            if (chapterTitle != null) chapterTitle = translate(chapterTitle, lang);
            for (int[] block : questBlocks(s, scan)) {
                questsScanned++;
                String quest = s.substring(block[0], block[1]);
                Scan inner = new Scan(quest);
                String questId = inner.valueAt(quest, ID, 1);
                String questTitle = inner.valueAt(quest, TITLE, 1);
                if (questTitle != null) questTitle = translate(questTitle, lang);
                List<String> resolved = Util.splitLines(quest).stream().map(line -> translate(line, lang)).toList();
                int first = -1;
                int matching = 0;
                for (int i = 0; i < resolved.size(); i++) {
                    if (!lower(resolved.get(i)).contains(needle)) continue;
                    if (first < 0) first = i;
                    matching++;
                }
                if (matching == 0) continue;
                totalHits++;
                if (truncated || hits.size() >= maxResults) continue;
                int from = Math.max(0, first - 8);
                JsonArray excerpt = new JsonArray();
                for (int i = from; i < Math.min(resolved.size(), from + QUEST_EXCERPT_LINES); i++) {
                    excerpt.add(clip(Util.maskIps(resolved.get(i).strip())));
                }
                JsonObject hit = new JsonObject();
                hit.addProperty("chapter_file", rel(p));
                hit.addProperty("chapter_title", chapterTitle);
                hit.addProperty("quest_id", questId);
                hit.addProperty("quest_title", questTitle);
                hit.addProperty("matching_lines", matching);
                hit.add("excerpt", excerpt);
                int size = size(hit);
                if (used + size > SEARCH_MAX_CHARS) {
                    truncated = true;
                    continue;
                }
                hits.add(hit);
                used += size;
            }
        }

        JsonObject o = new JsonObject();
        o.addProperty("found", true);
        o.addProperty("data_folder", "config/ftbquests/quests/chapters");
        o.addProperty("chapters_scanned", chaptersScanned);
        o.addProperty("chapters_skipped", chaptersSkipped);
        o.addProperty("quests_scanned", questsScanned);
        o.addProperty("total_hits", totalHits);
        o.addProperty("returned_hits", hits.size());
        o.addProperty("output_truncated", truncated);
        JsonArray sources = new JsonArray();
        langSources.forEach(sources::add);
        o.add("lang_files_used", sources);
        o.add("hits", hits);
        o.addProperty("note", "Quest data is read from SNBT files. Translation keys are resolved from "
                + "kubejs/assets/*/lang/en_us.json where a key exists; unresolved keys stay as they are. Only "
                + "quests/chapters is searched (not reward_tables or chapter_groups). Matching is a case-insensitive "
                + "substring over each quest block, so an item id such as botania:lexicon matches reward and task "
                + "lines. Results come straight from files; IPv4 addresses are masked.");
        return o;
    }
}
