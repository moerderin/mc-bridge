package dev.mcbridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Helpers for the MCP server. This package runs both inside the game (setup) and on its own under a
 * plain Java, so it must use nothing from Minecraft or Forge: only the JDK and Gson.
 */
final class Util {
    private static final String OCTET = "(?:25[0-5]|2[0-4]\\d|[01]?\\d?\\d)";
    // Four numbers of 0-255, but not as part of a version or file name such as jei-1.20.1-forge-15.56.0.205.jar
    // or 1.2.3.4.5: no letter, digit, _, + or - on either side, no dot before and no dot and digit after.
    private static final Pattern IPV4 = Pattern.compile(
            "(?<![\\w.+-])(?:" + OCTET + "\\.){3}" + OCTET + "(?![\\w+-]|\\.\\d)", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern LINE_BREAK = Pattern.compile("\\R");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private Util() {}

    /** A failure whose message is meant for the model. */
    static final class ToolError extends RuntimeException {
        ToolError(String message) {
            super(message);
        }
    }

    /** Mask IPv4 addresses. Host names are not masked. */
    static String maskIps(String text) {
        return IPV4.matcher(text).replaceAll("x.x.x.x");
    }

    static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>(List.of(LINE_BREAK.split(text, -1)));
        // The text after the last line break is not a line of its own.
        if (lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
        return lines;
    }

    /** Whole file as UTF-8, with bad bytes replaced. */
    static String readText(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    static String formatTime(long millis) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault()).format(TIME);
    }

    /** An end position that does not split a surrogate pair. */
    static int boundary(String s, int i) {
        return i > 0 && i < s.length() && Character.isLowSurrogate(s.charAt(i))
                && Character.isHighSurrogate(s.charAt(i - 1)) ? i - 1 : i;
    }

    static String head(String s, int max) {
        return s.length() <= max ? s : s.substring(0, boundary(s, Math.max(max, 0)));
    }

    /** The argument, or null if it is absent or JSON null. */
    static JsonElement get(JsonObject args, String name) {
        JsonElement e = args.get(name);
        return e == null || e.isJsonNull() ? null : e;
    }

    /** A string argument, or null if absent. */
    static String string(JsonObject args, String name) {
        JsonElement e = get(args, name);
        if (e == null) return null;
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
            throw new ToolError(name + " must be a string");
        }
        return e.getAsString();
    }

    /** A whole number, also given as a string; fractions are cut off. */
    static long wholeNumber(JsonElement e, String name) {
        if (e != null && e.isJsonPrimitive()) {
            if (e.getAsJsonPrimitive().isBoolean()) return e.getAsBoolean() ? 1 : 0;
            String raw = e.getAsString().strip();
            try {
                if (e.getAsJsonPrimitive().isNumber()) return new BigDecimal(raw).longValue();
                return Long.parseLong(raw);
            } catch (NumberFormatException ignored) {
                // reported below
            }
        }
        throw new ToolError(name + " must be an integer");
    }

    static int clamp(JsonObject args, String name, int fallback, int lo, int hi) {
        JsonElement e = get(args, name);
        if (e == null || e.isJsonPrimitive() && e.getAsString().isEmpty()) return fallback;
        return (int) Math.max(lo, Math.min(hi, wholeNumber(e, name)));
    }

    /** Whether an optional switch is on: anything but absent, false, 0 or empty. */
    static boolean isOn(JsonObject args, String name) {
        JsonElement e = get(args, name);
        if (e == null) return false;
        if (e.isJsonArray()) return !e.getAsJsonArray().isEmpty();
        if (e.isJsonObject()) return e.getAsJsonObject().size() > 0;
        if (e.getAsJsonPrimitive().isBoolean()) return e.getAsBoolean();
        if (e.getAsJsonPrimitive().isNumber()) return e.getAsDouble() != 0;
        return !e.getAsString().isEmpty();
    }
}
