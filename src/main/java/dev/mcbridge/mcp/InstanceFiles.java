package dev.mcbridge.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Local file readers: logs/ and crash-reports/ of the instance only. No game contact. */
final class InstanceFiles {
    private static final Set<String> LOG_LEVELS =
            new TreeSet<>(List.of("INFO", "WARN", "ERROR", "FATAL", "DEBUG", "TRACE"));
    private static final int TEXT_CAP = 60000;
    private static final Pattern TIMESTAMP = Pattern.compile("^\\[(\\d{2}:\\d{2}:\\d{2})\\]");
    private static final Pattern LEVEL = Pattern.compile("/(INFO|WARN|ERROR|FATAL|DEBUG|TRACE)\\]");
    private static final Pattern SINCE = Pattern.compile("\\d{2}:\\d{2}:\\d{2}");
    private static final Pattern CRASH_NAME = Pattern.compile("crash-[A-Za-z0-9_.-]+\\.txt");

    private static final int CONT_LIMIT = 12;    // entries with more continuation lines than this get shortened
    private static final int CONT_HEAD = 6;      // continuation lines always kept from the top
    private static final int CONT_MATCH_MAX = 6; // extra continuation lines kept because they match the filter

    private final Path instance;

    InstanceFiles(Path instance) {
        this.instance = instance;
    }

    /**
     * One log entry, taken in line by line. Only what can be printed is kept, so a log of any size can be
     * read: all of a short entry, otherwise the top lines and the first further lines that match the filter.
     */
    private static final class Entry {
        final String time;
        final String level;
        private final String header;
        private final String contains;
        /** The first continuation lines, as many as a short entry has. */
        private final List<String> first = new ArrayList<>();
        /** Positions and texts of the matching continuation lines that are kept besides the top ones. */
        private final Map<Integer, String> found = new LinkedHashMap<>();
        private int continuations;
        boolean matches;

        Entry(String header, String time, String level, String contains) {
            this.header = header;
            this.time = time;
            this.level = level;
            this.contains = contains;
            this.matches = contains == null || matchesFilter(header);
        }

        private boolean matchesFilter(String line) {
            return line.toLowerCase(Locale.ROOT).contains(contains);
        }

        void add(String line) {
            boolean hit = contains != null && matchesFilter(line);
            matches |= hit;
            if (continuations < CONT_LIMIT) first.add(line);
            if (hit && continuations >= CONT_HEAD && found.size() < CONT_MATCH_MAX) found.put(continuations, line);
            continuations++;
        }

        /** The entry as printed. Short entries (stack traces) stay whole; long blocks are shortened. */
        List<String> render() {
            List<String> out = new ArrayList<>();
            out.add(header);
            if (continuations <= CONT_LIMIT) {
                out.addAll(first);
                return out;
            }
            out.addAll(first.subList(0, CONT_HEAD));
            int next = CONT_HEAD;
            for (Map.Entry<Integer, String> line : found.entrySet()) {
                omitted(out, line.getKey() - next);
                out.add(line.getValue());
                next = line.getKey() + 1;
            }
            omitted(out, continuations - next);
            return out;
        }

        private static void omitted(List<String> out, int lines) {
            if (lines > 0) out.add("\t[... " + lines + " more lines omitted ...]");
        }
    }

    private static String trimmed(JsonObject args, String name) {
        String value = Util.string(args, name);
        return value == null || value.isBlank() ? null : value.strip();
    }

    JsonObject readLog(JsonObject args) throws IOException {
        int wanted = Util.clamp(args, "lines", 100, 1, 500);
        String contains = trimmed(args, "contains");
        if (contains != null) contains = contains.toLowerCase(Locale.ROOT);
        String level = trimmed(args, "level");
        if (level != null) level = level.toUpperCase(Locale.ROOT);
        if (level != null && !LOG_LEVELS.contains(level)) {
            throw new Util.ToolError("level must be one of " + String.join(", ", LOG_LEVELS));
        }
        String since = trimmed(args, "since");
        if (since != null && !SINCE.matcher(since).matches()) throw new Util.ToolError("since must be HH:MM:SS");

        Path path = instance.resolve("logs").resolve("latest.log");
        if (!Files.isRegularFile(path)) throw new Util.ToolError("no logs/latest.log in the instance");
        long size = Files.size(path);
        long modified = Files.getLastModifiedTime(path).toMillis();

        // Group physical lines into entries: a timestamped line starts an entry, other lines
        // (stack trace continuations) stay attached to the entry before them. "lines" counts matching
        // entries, and only the last of those are held on to.
        Deque<Entry> matched = new ArrayDeque<>();
        long totalLines = 0;
        long totalMatching = 0;
        Entry entry = null;
        // This reader replaces bad UTF-8 instead of failing on it.
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(Files.newInputStream(path), StandardCharsets.UTF_8))) {
            String line;
            do {
                line = in.readLine();
                Matcher time = line == null ? null : TIMESTAMP.matcher(line);
                boolean timed = time != null && time.find();
                if (line != null) totalLines++;
                if (entry != null && (line == null || timed)) {
                    // The entry is complete: keep it if it passes the filters.
                    if (entry.matches && (level == null || level.equals(entry.level))
                            && (since == null || entry.time != null && entry.time.compareTo(since) >= 0)) {
                        totalMatching++;
                        matched.add(entry);
                        if (matched.size() > wanted) matched.remove();
                    }
                    entry = null;
                }
                if (line == null) break;
                if (entry == null) {
                    Matcher lvl = LEVEL.matcher(line);
                    entry = new Entry(line, timed ? time.group(1) : null, lvl.find() ? lvl.group(1) : null, contains);
                } else {
                    entry.add(line);
                }
            } while (true);
        }

        List<String> out = new ArrayList<>();
        for (Entry e : matched) out.addAll(e.render());
        String text = Util.maskIps(String.join("\n", out));
        boolean cut = text.length() > TEXT_CAP;
        if (cut) text = text.substring(Util.boundary(text, text.length() - TEXT_CAP)); // keep the most recent part

        JsonObject o = new JsonObject();
        o.addProperty("file", "logs/latest.log");
        o.addProperty("size_bytes", size);
        o.addProperty("last_modified", Util.formatTime(modified));
        o.addProperty("total_lines_in_file", totalLines);
        o.addProperty("total_matching", totalMatching);
        o.addProperty("returned_lines", out.size());
        o.addProperty("text_truncated", cut);
        o.addProperty("text", text);
        o.addProperty("note",
                "IPv4 addresses are masked as x.x.x.x. Host names are NOT masked. Timestamps are the game's local time.");
        return o;
    }

    private Path crashDir() {
        return instance.resolve("crash-reports");
    }

    private List<Path> crashFilesNewestFirst() throws IOException {
        record Report(Path path, FileTime modified) {}
        List<Report> reports = new ArrayList<>();
        try (Stream<Path> files = Files.list(crashDir())) {
            for (Path p : files.toList()) {
                if (Files.isRegularFile(p) && CRASH_NAME.matcher(p.getFileName().toString()).matches()) {
                    reports.add(new Report(p, Files.getLastModifiedTime(p)));
                }
            }
        }
        reports.sort(Comparator.comparing(Report::modified).reversed());
        return reports.stream().map(Report::path).toList();
    }

    JsonObject listCrashReports() throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("folder", "crash-reports");
        if (!Files.isDirectory(crashDir())) {
            o.addProperty("exists", false);
            o.addProperty("message", "no crash-reports folder in the instance");
            return o;
        }
        List<Path> files = crashFilesNewestFirst();
        JsonArray items = new JsonArray();
        for (Path p : files.subList(0, Math.min(20, files.size()))) {
            JsonObject item = new JsonObject();
            item.addProperty("name", p.getFileName().toString());
            item.addProperty("size_bytes", Files.size(p));
            item.addProperty("modified", Util.formatTime(Files.getLastModifiedTime(p).toMillis()));
            items.add(item);
        }
        o.addProperty("exists", true);
        o.addProperty("total", files.size());
        o.addProperty("returned", items.size());
        o.add("reports", items);
        o.addProperty("note", "Only files named crash-*.txt are listed.");
        return o;
    }

    JsonObject readCrashReport(JsonObject args) throws IOException {
        int maxChars = Util.clamp(args, "max_chars", 20000, 1, 60000);
        String name = trimmed(args, "name");
        Path dir = crashDir();
        if (!Files.isDirectory(dir)) throw new Util.ToolError("no crash-reports folder in the instance");
        Path path;
        if (name == null) {
            List<Path> files = crashFilesNewestFirst();
            if (files.isEmpty()) throw new Util.ToolError("no crash reports found");
            path = files.get(0);
        } else {
            if (name.contains("..") || !CRASH_NAME.matcher(name).matches()) {
                throw new Util.ToolError("name must look like crash-<text>.txt and must not contain paths or '..'");
            }
            path = dir.resolve(name);
            if (!Files.isRegularFile(path)) throw new Util.ToolError("no such crash report: " + name);
            path = path.toRealPath();
            if (!dir.toRealPath().equals(path.getParent())) {
                throw new Util.ToolError("name resolves outside crash-reports");
            }
        }

        String full = Util.maskIps(Util.readText(path));
        JsonObject o = new JsonObject();
        o.addProperty("name", path.getFileName().toString());
        o.addProperty("size_bytes", Files.size(path));
        o.addProperty("modified", Util.formatTime(Files.getLastModifiedTime(path).toMillis()));
        o.addProperty("total_chars", full.length());
        o.addProperty("text_truncated", full.length() > maxChars);
        o.addProperty("text", Util.head(full, maxChars));
        o.addProperty("note", "IPv4 addresses are masked as x.x.x.x. Host names are NOT masked.");
        return o;
    }
}
