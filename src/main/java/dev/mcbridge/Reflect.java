package dev.mcbridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.loading.FMLPaths;
import org.lwjgl.glfw.GLFW;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Java reflection on the running client, for the java_reflect tool. It can use anything the game's Java
 * can, with the player's rights. Only the client's local bridge offers it, never the server mod.
 * Requests run on the client main thread; holding Backspace in the game refuses them, but a method
 * that is already running cannot be interrupted.
 */
final class Reflect {
    private static final int TIMEOUT_SECONDS = 20;
    private static ReflectEngine engine;

    private Reflect() {}

    /** Called from the HTTP thread. */
    static JsonObject run(Map<String, String> q) throws Exception {
        String text = q.get("request");
        if (text == null) throw new IllegalArgumentException("missing parameter: request");
        JsonObject request;
        try {
            request = JsonParser.parseString(text).getAsJsonObject();
        } catch (JsonParseException | IllegalStateException e) {
            throw new IllegalArgumentException("request must be a JSON object");
        }
        try {
            return Minecraft.getInstance().submit(() -> onMain(request)).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IllegalArgumentException iae) throw iae;
            throw e;
        } catch (TimeoutException e) {
            throw new IllegalArgumentException("no answer within " + TIMEOUT_SECONDS
                    + "s; the request may still run, or the game is busy");
        }
    }

    private static JsonObject onMain(JsonObject request) {
        Minecraft mc = Minecraft.getInstance();
        if (InputConstants.isKeyDown(mc.getWindow().getWindow(), GLFW.GLFW_KEY_BACKSPACE)) {
            throw new IllegalArgumentException("the player is holding Backspace");
        }
        if (engine == null) engine = create();
        JsonObject answer = engine.handle(request);
        if (!engine.hasNames()) {
            answer.addProperty("note", "Minecraft's own members show as m_123_ or f_123_; see mcbridge/names.tsrg");
        }
        return answer;
    }

    private static ReflectEngine create() {
        ReflectEngine made = new ReflectEngine(Reflect.class.getClassLoader(), name -> {
            Minecraft mc = Minecraft.getInstance();
            return switch (name) {
                case "minecraft" -> mc;
                case "player" -> mc.player;
                case "level" -> mc.level;
                case "screen" -> mc.screen;
                case "menu" -> mc.player == null ? null : mc.player.containerMenu;
                default -> throw new IllegalArgumentException("root must be minecraft, player, level, screen or menu");
            };
        });
        // Optional, and not shipped: an SRG-to-official TSRG file, as ForgeGradle makes one.
        Path file = FMLPaths.GAMEDIR.get().resolve("mcbridge").resolve("names.tsrg");
        if (Files.isRegularFile(file)) {
            try (BufferedReader in = Files.newBufferedReader(file)) {
                McBridge.LOGGER.info("MC Bridge: read {} member names from {}", made.loadNames(in), file);
            } catch (IOException e) {
                McBridge.LOGGER.warn("MC Bridge: could not read {}", file, e);
            }
        }
        return made;
    }
}
