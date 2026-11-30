package dev.mcbridge.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.mcbridge.McBridge;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * The MCP server that Claude starts: newline-delimited JSON-RPC 2.0 on stdin and stdout (the MCP
 * stdio transport). It runs on its own, outside the game, from the copy of the mod jar that the mod
 * puts in the instance's mcbridge folder. It forwards tool calls to the mod's local HTTP endpoint and
 * reads some files of the instance itself. Unless the player switched approval off, the mod asks them
 * in the game before sending any command that is not on its read-only list.
 *
 * <p>The instance is found from where this jar lies; the MCBRIDGE_DIR environment variable (the
 * instance's mcbridge folder) overrides that.
 */
public final class McpServer {
    private static final String DEFAULT_PROTOCOL = "2024-11-05";
    private static final Gson COMPACT = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    private static final Gson PRETTY =
            new GsonBuilder().disableHtmlEscaping().serializeNulls().setPrettyPrinting().create();

    private final Tools tools;
    private final PrintStream out;

    private McpServer(Tools tools, PrintStream out) {
        this.tools = tools;
        this.out = out;
    }

    public static void main(String[] args) throws IOException, URISyntaxException {
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), false, StandardCharsets.UTF_8);
        // Only protocol messages may go to stdout.
        System.setOut(System.err);
        McpServer server = new McpServer(new Tools(bridgeDir()), out);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line = in.readLine(); line != null; line = in.readLine()) {
            if (line.startsWith("﻿")) line = line.substring(1);
            if (!line.isBlank()) server.receive(line.strip());
        }
    }

    private static Path bridgeDir() throws URISyntaxException {
        String override = System.getenv("MCBRIDGE_DIR");
        if (override != null && !override.isEmpty()) return Path.of(override).toAbsolutePath();
        return Path.of(McpServer.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toAbsolutePath().getParent();
    }

    private void receive(String line) {
        JsonObject message;
        try {
            message = JsonParser.parseString(line).getAsJsonObject();
        } catch (JsonParseException | IllegalStateException e) {
            replyError(JsonNull.INSTANCE, -32700, "parse error");
            return;
        }
        handle(message);
    }

    private void handle(JsonObject message) {
        String method = text(message.get("method"));
        JsonElement id = message.get("id");
        boolean wantsReply = id != null && !id.isJsonNull();
        if (id == null) id = JsonNull.INSTANCE;
        JsonObject params = message.get("params") instanceof JsonObject p ? p : new JsonObject();

        switch (method == null ? "" : method) {
            case "initialize" -> {
                JsonObject result = new JsonObject();
                JsonElement protocol = params.get("protocolVersion");
                if (protocol == null) result.addProperty("protocolVersion", DEFAULT_PROTOCOL);
                else result.add("protocolVersion", protocol);
                JsonObject capabilities = new JsonObject();
                capabilities.add("tools", new JsonObject());
                result.add("capabilities", capabilities);
                JsonObject info = new JsonObject();
                info.addProperty("name", "mc-bridge");
                info.addProperty("version", McBridge.VERSION); // a constant: the game classes are not loaded
                result.add("serverInfo", info);
                reply(id, result);
            }
            case "ping" -> reply(id, new JsonObject());
            case "tools/list" -> {
                JsonObject result = new JsonObject();
                result.add("tools", tools.definitions());
                reply(id, result);
            }
            case "tools/call" -> callTool(id, params);
            default -> {
                // Notifications (no id), such as notifications/initialized, need no reply.
                if (wantsReply) replyError(id, -32601, "method not found: " + method);
            }
        }
    }

    private void callTool(JsonElement id, JsonObject params) {
        String name = text(params.get("name"));
        Tools.Tool tool = tools.find(name);
        if (tool == null) {
            replyError(id, -32602, "unknown tool: " + name);
            return;
        }
        JsonArray content = new JsonArray();
        boolean failed = false;
        // Tool failures are reported to the model and never stop the server.
        try {
            JsonObject args = params.get("arguments") instanceof JsonObject a ? a : new JsonObject();
            JsonObject value = tool.call(args);
            if (value.has("image_base64")) {
                JsonObject image = new JsonObject();
                image.addProperty("type", "image");
                image.add("data", value.remove("image_base64"));
                JsonElement mime = value.remove("image_mime");
                image.addProperty("mimeType", mime == null ? "image/png" : mime.getAsString());
                content.add(image);
            }
            content.add(textContent(PRETTY.toJson(value)));
        } catch (Util.ToolError e) {
            failed = true;
            content.add(textContent("error: " + e.getMessage()));
        } catch (IOException | RuntimeException | StackOverflowError | OutOfMemoryError e) {
            failed = true;
            content.add(textContent("error: " + e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
        JsonObject result = new JsonObject();
        result.add("content", content);
        result.addProperty("isError", failed);
        reply(id, result);
    }

    private static String text(JsonElement e) {
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    private static JsonObject textContent(String text) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "text");
        o.addProperty("text", text);
        return o;
    }

    private void reply(JsonElement id, JsonObject result) {
        send(id, "result", result);
    }

    private void replyError(JsonElement id, int code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        send(id, "error", error);
    }

    private void send(JsonElement id, String field, JsonObject value) {
        JsonObject message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.add("id", id);
        message.add(field, value);
        out.print(COMPACT.toJson(message) + "\n");
        out.flush();
    }
}
