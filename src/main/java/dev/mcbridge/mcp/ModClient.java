package dev.mcbridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;

/** Calls the local HTTP endpoint of the mod running in the game. */
final class ModClient {
    /** The mod binds to whichever loopback address Java reports (IPv4 or IPv6), so try both. */
    private static final String[] HOSTS = {"127.0.0.1", "[::1]"};

    private final Path dir;

    /** @param dir the instance's mcbridge folder, where the mod writes its port and token */
    ModClient(Path dir) {
        this.dir = dir;
    }

    /** Request parameters in order; null values are left out. */
    static final class Params {
        private final Map<String, String> values = new LinkedHashMap<>();

        Params put(String name, String value) {
            if (value != null) values.put(name, value);
            return this;
        }

        Params put(String name, JsonElement value) {
            if (value == null || value.isJsonNull()) return this;
            return put(name, value.isJsonPrimitive() ? value.getAsString() : value.toString());
        }

        /** Copies these arguments, as far as they are given. */
        Params copy(JsonObject args, String... names) {
            for (String name : names) put(name, args.get(name));
            return this;
        }

        private String encode() {
            StringJoiner joined = new StringJoiner("&");
            values.forEach((k, v) -> joined.add(URLEncoder.encode(k, StandardCharsets.UTF_8) + "="
                    + URLEncoder.encode(v, StandardCharsets.UTF_8)));
            return joined.toString();
        }
    }

    JsonObject get(String path, Params params, int timeoutSeconds) throws IOException {
        return call(path, params, timeoutSeconds, false);
    }

    /**
     * Sends the parameters as a form body: for text too long for a URL, and for everything that does
     * something in the game, because Java may send a GET a second time by itself.
     */
    JsonObject post(String path, Params params, int timeoutSeconds) throws IOException {
        return call(path, params, timeoutSeconds, true);
    }

    private JsonObject call(String path, Params params, int timeoutSeconds, boolean post) throws IOException {
        int port;
        String token;
        try {
            port = JsonParser.parseString(Util.readText(dir.resolve("info.json")))
                    .getAsJsonObject().get("port").getAsInt();
            token = Util.readText(dir.resolve("token.txt")).strip();
        } catch (NoSuchFileException e) {
            throw new Util.ToolError("MC Bridge files not found in " + dir
                    + ". Start the game with the MC Bridge mod installed.");
        }
        String query = params.encode();
        IOException unreachable = null;
        for (String host : HOSTS) {
            String url = "http://" + host + ":" + port + path + (!post && !query.isEmpty() ? "?" + query : "");
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(timeoutSeconds * 1000);
            c.setReadTimeout(timeoutSeconds * 1000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Authorization", "Bearer " + token);
            c.setRequestProperty("Connection", "close"); // no reused connections, which can lead to resending
            byte[] body = null;
            if (post) {
                body = query.getBytes(StandardCharsets.US_ASCII);
                c.setRequestMethod("POST");
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                c.setDoOutput(true);
                // A streamed body is never sent a second time by itself, which matters for file changes.
                c.setFixedLengthStreamingMode(body.length);
            }
            try {
                c.connect();
            } catch (ConnectException | SocketTimeoutException e) {
                unreachable = e; // nothing was sent, so the other address may be tried
                continue;
            }
            try {
                if (body != null) {
                    try (OutputStream out = c.getOutputStream()) {
                        out.write(body);
                    }
                }
                int code = c.getResponseCode();
                if (code >= 300) throw new Util.ToolError(errorText(c, code));
                try (InputStream in = c.getInputStream()) {
                    return JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                            .getAsJsonObject();
                }
            } catch (SocketTimeoutException e) {
                throw new Util.ToolError("timed out waiting for the game");
            } finally {
                c.disconnect();
            }
        }
        throw new Util.ToolError("Cannot reach the game (is it running with a world loaded?): "
                + (unreachable == null ? "no answer" : unreachable.getMessage()));
    }

    private static String errorText(HttpURLConnection c, int code) {
        try (InputStream in = c.getErrorStream()) {
            if (in != null) {
                JsonElement error = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                        .getAsJsonObject().get("error");
                if (error != null) return error.getAsString();
            }
        } catch (IOException | JsonParseException | IllegalStateException | UnsupportedOperationException ignored) {
            // not the mod's usual error body
        }
        return "HTTP " + code;
    }
}
