package dev.mcbridge.mcp;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * What Claude starts. The mod puts this one class into mcbridge/mcp-launcher.jar, whose path and content
 * stay the same across updates. It starts the server named in mcbridge/mcp-current.txt. Every version of
 * the server gets its own file names, so an update never has to replace a file that a running server
 * holds open.
 *
 * <p>This class is alone in its jar: it must not use any other class of the mod, and no nested or
 * anonymous classes.
 */
public final class Launcher {
    private Launcher() {}

    public static void main(String[] args) throws Exception {
        Path dir = ownFolder();
        // Two lines: the server jar and the Gson jar.
        List<String> files = Files.readAllLines(dir.resolve("mcp-current.txt"), StandardCharsets.UTF_8);
        URL[] jars = {dir.resolve(files.get(0)).toUri().toURL(), dir.resolve(files.get(1)).toUri().toURL()};
        // Left open: the server uses it until the process ends.
        URLClassLoader loader = new URLClassLoader(jars, ClassLoader.getPlatformClassLoader());
        Thread.currentThread().setContextClassLoader(loader);
        loader.loadClass("dev.mcbridge.mcp.McpServer")
                .getMethod("main", String[].class)
                .invoke(null, (Object) args);
    }

    private static Path ownFolder() throws IOException, URISyntaxException {
        return Path.of(Launcher.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toAbsolutePath().getParent();
    }
}
