package dev.mcbridge.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.mcbridge.McBridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Run by the mod when the game starts, so that Claude can start the MCP server. In the instance's
 * mcbridge folder it puts:
 * <ul>
 * <li>a copy of the mod jar, named after its version and content (the MCP server);</li>
 * <li>the Gson library that is packed in the jar;</li>
 * <li>mcp-current.txt, which names those two;</li>
 * <li>mcp-launcher.jar, which Claude starts and which starts the server named there.</li>
 * </ul>
 * A running server holds its jars open and Windows cannot replace them, so an update adds new files
 * and removes old ones once nothing uses them. Setup also adds the "mc-bridge" entry to the instance's
 * .mcp.json (used by Claude Code), and writes the same entry to a file that Claude Desktop users can
 * copy from.
 */
public final class McpSetup {
    private static final String NAME = "mc-bridge";
    private static final String LAUNCHER = "mcp-launcher.jar";
    private static final String LAUNCHER_CLASS = "dev/mcbridge/mcp/Launcher.class";
    private static final String CURRENT = "mcp-current.txt";
    private static final String PACKED_GSON = "mcbridge-lib/gson.jar";
    /** Server and Gson copies, also those of the first test build (mcp.jar, gson.jar). */
    private static final Pattern COPY = Pattern.compile("(mcp-.+-[0-9a-f]{8}|gson-[0-9a-f]{8}|mcp|gson)\\.jar");
    /** Ends an argument of entries that earlier versions installed: the Python script, a class name. */
    private static final String[] OLD_ENTRIES = {"mcbridge_mcp.py", "dev.mcbridge.mcp.McpServer"};
    private static final Gson PRETTY = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    private McpSetup() {}

    /**
     * @param instance the game folder
     * @param modJar   the jar this mod was loaded from
     * @param java     the Java program that is to run the server
     * @param register whether to write the entry into .mcp.json
     * @return messages for the log; those starting with "!" are problems
     */
    public static List<String> run(Path instance, Path modJar, Path java, boolean register) {
        List<String> messages = new ArrayList<>();
        Path dir = instance.toAbsolutePath().normalize().resolve("mcbridge");
        Path launcher = dir.resolve(LAUNCHER);
        try {
            Files.createDirectories(dir);
            install(dir, modJar, messages);
        } catch (IOException e) {
            messages.add("!could not set up the MCP server in " + dir + ": " + e);
        }
        if (!Files.isRegularFile(launcher) || !Files.isRegularFile(dir.resolve(CURRENT))) return messages;

        // Java cannot be started with a jar path that holds the class path separator, or characters
        // outside the system's code page. A path relative to the instance avoids both, but only works
        // for a program that starts the server from the instance folder, as Claude Code does.
        boolean relative = !startable(launcher.toString());
        String jar = relative ? "mcbridge/" + LAUNCHER : launcher.toString();
        JsonObject entry = new JsonObject();
        entry.addProperty("command", java.toString());
        JsonArray args = new JsonArray();
        args.add("-Xmx512m");
        args.add("-jar");
        args.add(jar);
        entry.add("args", args);
        if (relative) {
            messages.add("!Java cannot take the path of this instance, so the MCP server only works with Claude "
                    + "Code opened in the instance folder. For Claude Desktop, use a folder with a simpler name.");
        }

        try {
            JsonObject servers = new JsonObject();
            servers.add(NAME, entry);
            JsonObject snippet = new JsonObject();
            snippet.add("mcpServers", servers);
            writeIfChanged(dir.resolve("claude_desktop_config_snippet.json"),
                    PRETTY.toJson(snippet).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            messages.add("!could not write the Claude Desktop snippet: " + e);
        }
        if (register) register(instance.resolve(".mcp.json"), entry, messages);
        return messages;
    }

    private static boolean startable(String path) {
        if (path.indexOf(java.io.File.pathSeparatorChar) >= 0) return false;
        String encoding = System.getProperty("sun.jnu.encoding");
        return encoding == null || !Charset.isSupported(encoding)
                || Charset.forName(encoding).newEncoder().canEncode(path);
    }

    private static void install(Path dir, Path modJar, List<String> messages) throws IOException {
        byte[] server = Files.readAllBytes(modJar);
        byte[] gson;
        byte[] launcherClass;
        try (JarFile jar = new JarFile(modJar.toFile())) {
            gson = packed(jar, PACKED_GSON);
            launcherClass = packed(jar, LAUNCHER_CLASS);
        }
        String serverName = "mcp-" + McBridge.VERSION + "-" + hash(server) + ".jar"; // a constant, inlined
        String gsonName = "gson-" + hash(gson) + ".jar";
        writeIfChanged(dir.resolve(serverName), server);
        writeIfChanged(dir.resolve(gsonName), gson);
        try {
            writeIfChanged(dir.resolve(LAUNCHER), launcherJar(launcherClass));
        } catch (IOException e) {
            // The one that is there still does its job.
            messages.add("!could not replace " + dir.resolve(LAUNCHER) + " (close Claude, then start the game "
                    + "again): " + e);
        }
        byte[] current = (serverName + "\n" + gsonName + "\n").getBytes(StandardCharsets.UTF_8);
        if (writeIfChanged(dir.resolve(CURRENT), current)) {
            messages.add("installed MCP server " + serverName + "; restart Claude if it is open");
        }
        List<Path> old;
        try (Stream<Path> files = Files.list(dir)) {
            old = files.filter(p -> {
                String name = p.getFileName().toString();
                return COPY.matcher(name).matches() && !name.equals(serverName) && !name.equals(gsonName);
            }).toList();
        }
        for (Path p : old) {
            try {
                Files.delete(p);
            } catch (IOException stillInUse) {
                // removed at a later start
            }
        }
    }

    private static byte[] packed(JarFile jar, String name) throws IOException {
        ZipEntry entry = jar.getEntry(name);
        if (entry == null) throw new IOException(name + " is missing from " + jar.getName());
        try (InputStream in = jar.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }

    private static String hash(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content), 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java has SHA-256
        }
    }

    /** The same bytes for the same class: stored uncompressed, with a fixed time. */
    private static byte[] launcherJar(byte[] launcherClass) throws IOException {
        String manifest = "Manifest-Version: 1.0\r\nMain-Class: "
                + LAUNCHER_CLASS.replace(".class", "").replace('/', '.') + "\r\n\r\n";
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            store(zip, "META-INF/MANIFEST.MF", manifest.getBytes(StandardCharsets.US_ASCII));
            store(zip, LAUNCHER_CLASS, launcherClass);
        }
        return bytes.toByteArray();
    }

    private static void store(ZipOutputStream zip, String name, byte[] content) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(content.length);
        CRC32 crc = new CRC32();
        crc.update(content);
        entry.setCrc(crc.getValue());
        entry.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0));
        zip.putNextEntry(entry);
        zip.write(content);
        zip.closeEntry();
    }

    /** Writes through a temporary file, so the target is never left half written. */
    private static boolean writeIfChanged(Path target, byte[] content) throws IOException {
        if (Files.isRegularFile(target) && Files.size(target) == content.length
                && Arrays.equals(Files.readAllBytes(target), content)) {
            return false;
        }
        Path temp = Files.createTempFile(target.toAbsolutePath().getParent(), target.getFileName() + ".", ".tmp");
        try {
            Files.write(temp, content);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        return true;
    }

    /**
     * Adds our entry, or repairs it, and keeps everything else, including what the player changed in
     * the entry. A file that cannot be understood, and an "mc-bridge" entry that someone else wrote,
     * are left alone. The old file is saved as .mcp.json.bak.
     */
    private static void register(Path file, JsonObject entry, List<String> messages) {
        try {
            boolean exists = Files.exists(file);
            JsonObject config = new JsonObject();
            if (exists) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                if (text.startsWith("﻿")) text = text.substring(1);
                if (!text.isBlank()) config = JsonParser.parseString(text).getAsJsonObject();
            }
            JsonElement servers = config.get("mcpServers");
            if (servers == null || servers.isJsonNull()) {
                servers = new JsonObject();
                config.add("mcpServers", servers);
            }
            JsonElement current = servers.getAsJsonObject().get(NAME);
            JsonObject wanted;
            if (current == null || isOld(current)) {
                wanted = entry;
            } else if (launcherArgument(current) >= 0) {
                wanted = repaired(current.getAsJsonObject(), entry);
            } else {
                messages.add("left the \"" + NAME + "\" entry in " + file + " as it is: MC Bridge did not write it");
                return;
            }
            if (wanted.equals(current)) return;
            servers.getAsJsonObject().add(NAME, wanted);
            if (exists) {
                Files.copy(file, file.resolveSibling(".mcp.json.bak"), StandardCopyOption.REPLACE_EXISTING);
            }
            writeIfChanged(file, PRETTY.toJson(config).getBytes(StandardCharsets.UTF_8));
            messages.add("registered the MCP server in " + file + "; restart Claude to use it");
        } catch (JsonParseException | IllegalStateException e) {
            messages.add("!" + file + " is not valid JSON, so it was left as it is. Fix or rename it, or set up "
                    + "Claude from mcbridge/claude_desktop_config_snippet.json");
        } catch (IOException e) {
            messages.add("!could not update " + file + ": " + e);
        }
    }

    private static List<String> arguments(JsonElement entry) {
        List<String> out = new ArrayList<>();
        if (entry instanceof JsonObject o && o.get("args") instanceof JsonArray args) {
            // Anything that is not text keeps its place as an empty string.
            for (JsonElement a : args) out.add(a.isJsonPrimitive() ? a.getAsString() : "");
        }
        return out;
    }

    private static boolean isOld(JsonElement entry) {
        return arguments(entry).stream().anyMatch(a -> Arrays.stream(OLD_ENTRIES).anyMatch(a::endsWith));
    }

    /** Where the entry names our launcher after -jar, or -1. */
    private static int launcherArgument(JsonElement entry) {
        List<String> args = arguments(entry);
        for (int i = 1; i < args.size(); i++) {
            String name = args.get(i).replace('\\', '/');
            if (args.get(i - 1).equals("-jar") && (name.equals(LAUNCHER) || name.endsWith("/" + LAUNCHER))) return i;
        }
        return -1;
    }

    /** The player's entry with the launcher path set right, and the Java program if theirs is gone. */
    private static JsonObject repaired(JsonObject current, JsonObject entry) {
        JsonObject o = current.deepCopy();
        int at = launcherArgument(o);
        o.getAsJsonArray("args").set(at, entry.getAsJsonArray("args").get(2));
        if (isMissingProgram(o.get("command"))) o.add("command", entry.get("command"));
        return o;
    }

    /** A bare name such as "java" is looked up when it runs, so only a full path can be seen to be gone. */
    private static boolean isMissingProgram(JsonElement command) {
        if (command == null || !command.isJsonPrimitive()) return true;
        String text = command.getAsString();
        if (text.indexOf('/') < 0 && text.indexOf('\\') < 0) return false;
        try {
            return !Files.exists(Path.of(text));
        } catch (InvalidPathException e) {
            return false;
        }
    }
}
