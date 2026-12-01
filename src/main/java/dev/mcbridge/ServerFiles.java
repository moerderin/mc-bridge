package dev.mcbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraftforge.fml.loading.FMLPaths;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Reads the server's logs and crash reports, and nothing else: the file is picked from a fixed set of
 * names, never from a path the client sends. IPv4 addresses are masked. Runs off the server thread.
 */
final class ServerFiles {
    private static final int MAX_TAIL_BYTES = 8 * 1024 * 1024;
    private static final int MAX_TEXT_CHARS = 60_000;
    private static final int MAX_REPORTS = 20;
    private static final String OCTET = "(?:25[0-5]|2[0-4]\\d|[01]?\\d?\\d)";
    // Same rule as the MCP server's Util.maskIps: not inside a version number or file name.
    private static final Pattern IPV4 =
            Pattern.compile("(?<![\\w.+-])(?:" + OCTET + "\\.){3}" + OCTET + "(?![\\w+-]|\\.\\d)");
    private static final Pattern ENTRY_START = Pattern.compile("^\\[[^\\]]*\\d{2}:\\d{2}:\\d{2}[^\\]]*\\].*");
    private static final Pattern CRASH_NAME = Pattern.compile("crash-[A-Za-z0-9_.-]+\\.txt");

    private ServerFiles() {}

    /** The last matching entries of logs/latest.log or logs/debug.log. A stack trace is one entry. */
    static JsonObject log(JsonObject args) throws IOException {
        String which = ServerApi.string(args, "file");
        if (which == null) which = "latest";
        if (!which.equals("latest") && !which.equals("debug")) {
            throw new IllegalArgumentException("file must be latest or debug");
        }
        int wanted = ServerApi.optionalInt(args, "lines", 100, 1, 500);
        String contains = lower(ServerApi.string(args, "contains"));
        String level = ServerApi.string(args, "level");
        String marker = level == null || level.isBlank() ? null : "/" + level.trim().toUpperCase() + "]";

        Path file = FMLPaths.GAMEDIR.get().resolve("logs").resolve(which + ".log");
        if (!Files.isRegularFile(file)) throw new IllegalArgumentException("no logs/" + which + ".log on the server");

        long size;
        byte[] bytes;
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            size = in.length();
            bytes = new byte[(int) Math.min(size, MAX_TAIL_BYTES)];
            in.seek(size - bytes.length);
            in.readFully(bytes);
        }

        List<StringBuilder> entries = new ArrayList<>();
        for (String line : new String(bytes, StandardCharsets.UTF_8).split("\\r?\\n")) {
            if (entries.isEmpty() || ENTRY_START.matcher(line).matches()) {
                entries.add(new StringBuilder(line));
            } else {
                entries.get(entries.size() - 1).append('\n').append(line);
            }
        }
        List<String> matched = new ArrayList<>();
        for (StringBuilder entry : entries) {
            String text = entry.toString();
            int end = text.indexOf('\n');
            String header = end < 0 ? text : text.substring(0, end);
            if (marker != null && !header.contains(marker)) continue;
            if (contains != null && !text.toLowerCase().contains(contains)) continue;
            matched.add(text);
        }
        String text = mask(String.join("\n", matched.subList(Math.max(0, matched.size() - wanted), matched.size())));
        boolean cut = text.length() > MAX_TEXT_CHARS;

        JsonObject o = new JsonObject();
        o.addProperty("file", "logs/" + which + ".log");
        o.addProperty("size_bytes", size);
        o.addProperty("only_end_of_file_searched", size > bytes.length);
        o.addProperty("total_matching", matched.size());
        o.addProperty("text_truncated", cut);
        o.addProperty("text", cut ? text.substring(text.length() - MAX_TEXT_CHARS) : text);
        return o;
    }

    static JsonObject crashList() throws IOException {
        JsonArray reports = new JsonArray();
        for (Path p : crashFiles().stream().limit(MAX_REPORTS).toList()) {
            JsonObject e = new JsonObject();
            e.addProperty("name", p.getFileName().toString());
            e.addProperty("size_bytes", Files.size(p));
            e.addProperty("modified", Instant.ofEpochMilli(p.toFile().lastModified()).toString());
            reports.add(e);
        }
        JsonObject o = new JsonObject();
        o.add("reports", reports);
        return o;
    }

    /** One crash report (default: the newest), from the given character offset. */
    static JsonObject crashRead(JsonObject args) throws IOException {
        String name = ServerApi.string(args, "name");
        List<Path> files = crashFiles();
        if (files.isEmpty()) throw new IllegalArgumentException("no crash reports on the server");
        String wanted = name;
        // Only a name that is already in the listing can be read.
        Path file = wanted == null || wanted.isBlank() ? files.get(0)
                : files.stream().filter(p -> p.getFileName().toString().equals(wanted.trim())).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("no such crash report"));
        if (Files.size(file) > MAX_TAIL_BYTES) throw new IllegalArgumentException("crash report is too large to read");
        String full = mask(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        int offset = ServerApi.optionalInt(args, "offset", 0, 0, full.length());
        int end = Math.min(full.length(), offset + MAX_TEXT_CHARS);

        JsonObject o = new JsonObject();
        o.addProperty("name", file.getFileName().toString());
        o.addProperty("total_chars", full.length());
        o.addProperty("offset", offset);
        o.addProperty("text_truncated", end < full.length());
        o.addProperty("text", full.substring(offset, end));
        return o;
    }

    /** Newest first. Links are skipped so a report cannot point somewhere else. */
    private static List<Path> crashFiles() throws IOException {
        Path dir = FMLPaths.GAMEDIR.get().resolve("crash-reports");
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> CRASH_NAME.matcher(p.getFileName().toString()).matches())
                    .sorted(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed())
                    .toList();
        }
    }

    private static String mask(String text) {
        return IPV4.matcher(text).replaceAll("x.x.x.x");
    }

    private static String lower(String s) {
        return s == null || s.isBlank() ? null : s.toLowerCase();
    }
}
