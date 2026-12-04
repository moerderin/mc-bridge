package dev.mcbridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.network.chat.Component;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;
import org.lwjgl.glfw.GLFW;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Clicks, scrolls and types in the game's menus. Input goes into the same methods the window system
 * calls for the real mouse and keyboard, so screens, Forge events and other mods see ordinary input.
 * Steps run on the client tick, one request at a time. Backspace on the real keyboard stops them.
 * Held Shift, Ctrl and Alt are read from the real keyboard by the game, so they cannot be sent.
 * State is only touched on the client main thread.
 */
final class ScreenInput {
    private static final int MAX_STEPS = 50;
    private static final int MAX_TOTAL_TICKS = 600;
    private static final int MAX_TEXT = 256;
    /** Ticks left after a step, so a screen that waits for the server can appear. */
    private static final int SETTLE_TICKS = 5;

    private interface Input {
        void run(Minecraft mc, long window) throws Exception;
    }

    /** One tick's worth of input, then a pause. */
    private record Part(Input input, int pause, boolean needsScreen, boolean endsStep) {}

    private static final class Sequence {
        final CompletableFuture<JsonObject> done = new CompletableFuture<>();
        final Deque<Part> parts = new ArrayDeque<>();
        Input release;
        int steps;
        int stepsDone;
        int wait;
        boolean pauseOnLostFocus;
        boolean running;
    }

    private static Sequence current;

    private ScreenInput() {}

    static void register() {
        MinecraftForge.EVENT_BUS.addListener(ScreenInput::onTick);
    }

    static boolean isBusy() {
        return current != null;
    }

    /** Stops the running steps, if any. Client main thread only. */
    static boolean cancel(String reason) {
        boolean was = current != null;
        finish(reason);
        return was;
    }

    /** Runs the steps and returns when they have finished. Called from the HTTP thread. */
    static JsonObject run(Map<String, String> q) throws Exception {
        Sequence[] started = new Sequence[1];
        BridgeServer.onMain(() -> {
            started[0] = start(q);
            return new JsonObject();
        });
        try {
            // Twice the longest sequence, in case the game runs slowly.
            return started[0].done.get(MAX_TOTAL_TICKS / 10, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return BridgeServer.onMain(() -> {
                if (current == started[0]) finish("timed out");
                return started[0].done.join();
            });
        }
    }

    private static Sequence start(Map<String, String> q) {
        Minecraft mc = Minecraft.getInstance();
        if (current != null || Controller.isBusy()) {
            throw new IllegalArgumentException("another action is running; stop it first");
        }
        String text = q.get("steps");
        if (text == null) throw new IllegalArgumentException("missing parameter: steps");
        Window window = mc.getWindow();
        // x and y are pixels of a screenshot; the cursor is measured in window coordinates.
        double imageWidth = q.get("image_width") == null ? window.getWidth() : parse(q.get("image_width"));
        if (imageWidth <= 0) throw new IllegalArgumentException("image_width must be positive");
        double imageHeight = imageWidth * window.getHeight() / window.getWidth();
        double scaleX = window.getScreenWidth() / imageWidth;
        double scaleY = window.getScreenHeight() / imageHeight;

        Sequence s = new Sequence();
        try {
            var steps = JsonParser.parseString(text).getAsJsonArray();
            if (steps.isEmpty() || steps.size() > MAX_STEPS) {
                throw new IllegalArgumentException("give 1 to " + MAX_STEPS + " steps");
            }
            for (JsonElement element : steps) add(s, element.getAsJsonObject(), scaleX, scaleY, imageWidth, imageHeight);
            s.steps = steps.size();
        } catch (JsonParseException | IllegalStateException | UnsupportedOperationException e) {
            throw new IllegalArgumentException("steps must be a list of step objects");
        }
        int ticks = s.parts.stream().mapToInt(p -> p.pause() + 1).sum();
        if (ticks > MAX_TOTAL_TICKS) throw new IllegalArgumentException("steps take more than " + MAX_TOTAL_TICKS + " ticks");

        // The game window is usually in the background while this runs: do not pause.
        s.pauseOnLostFocus = mc.options.pauseOnLostFocus;
        mc.options.pauseOnLostFocus = false;
        current = s;
        mc.gui.setOverlayMessage(Component.literal("MC Bridge is controlling you. Backspace stops it."), false);
        return s;
    }

    /** Checks one step and queues its input, so nothing runs unless every step is valid. */
    private static void add(Sequence s, JsonObject step, double scaleX, double scaleY, double width, double height) {
        String kind = string(step, "do");
        switch (kind) {
            case "click", "move", "scroll" -> {
                double x = number(step, "x");
                double y = number(step, "y");
                if (x < 0 || y < 0 || x >= width || y >= height) {
                    throw new IllegalArgumentException("point " + x + "," + y + " is outside the " + (int) width
                            + "x" + (int) height + " picture");
                }
                Input move = (mc, w) -> mouse("m_91561_", mc, w, x * scaleX, y * scaleY);
                if (kind.equals("move")) {
                    s.parts.add(new Part(move, SETTLE_TICKS, true, true));
                } else if (kind.equals("scroll")) {
                    double amount = number(step, "amount");
                    s.parts.add(new Part(move, 0, true, false));
                    s.parts.add(new Part((mc, w) -> mouse("m_91526_", mc, w, 0.0, amount), SETTLE_TICKS, true, true));
                } else {
                    int button = switch (step.has("button") ? string(step, "button") : "left") {
                        case "left" -> GLFW.GLFW_MOUSE_BUTTON_LEFT;
                        case "right" -> GLFW.GLFW_MOUSE_BUTTON_RIGHT;
                        case "middle" -> GLFW.GLFW_MOUSE_BUTTON_MIDDLE;
                        default -> throw new IllegalArgumentException("button must be left, right or middle");
                    };
                    Input release = (mc, w) -> press(mc, w, button, GLFW.GLFW_RELEASE);
                    s.parts.add(new Part(move, 0, true, false));
                    s.parts.add(new Part((mc, w) -> {
                        current.release = release;
                        press(mc, w, button, GLFW.GLFW_PRESS);
                    }, 0, true, false));
                    // The click itself may have closed the screen; the button is released all the same.
                    s.parts.add(new Part((mc, w) -> {
                        current.release = null;
                        release.run(mc, w);
                    }, SETTLE_TICKS, false, true));
                }
            }
            case "key" -> {
                String name = string(step, "key").toLowerCase();
                int code;
                try {
                    code = InputConstants.getKey("key.keyboard." + name.replace('_', '.')).getValue();
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("unknown key: " + name);
                }
                Input release = (mc, w) -> key(mc, w, code, GLFW.GLFW_RELEASE);
                s.parts.add(new Part((mc, w) -> {
                    current.release = release;
                    key(mc, w, code, GLFW.GLFW_PRESS);
                }, 0, false, false));
                s.parts.add(new Part((mc, w) -> {
                    current.release = null;
                    release.run(mc, w);
                }, SETTLE_TICKS, false, true));
            }
            case "text" -> {
                String value = string(step, "text");
                if (value.length() > MAX_TEXT) throw new IllegalArgumentException("text is longer than " + MAX_TEXT);
                s.parts.add(new Part((mc, w) -> {
                    Method typed = ObfuscationReflectionHelper.findMethod(KeyboardHandler.class, "m_90889_",
                            long.class, int.class, int.class);
                    for (int point : value.codePoints().toArray()) typed.invoke(mc.keyboardHandler, w, point, 0);
                }, SETTLE_TICKS, true, true));
            }
            case "wait" -> {
                int ticks = (int) number(step, "ticks");
                if (ticks < 1 || ticks > MAX_TOTAL_TICKS) {
                    throw new IllegalArgumentException("ticks must be 1-" + MAX_TOTAL_TICKS);
                }
                s.parts.add(new Part((mc, w) -> {}, ticks - 1, false, true));
            }
            default -> throw new IllegalArgumentException("do must be click, move, scroll, key, text or wait");
        }
    }

    /** m_91561_ is MouseHandler.onMove and m_91526_ is MouseHandler.onScroll. */
    private static void mouse(String name, Minecraft mc, long window, double a, double b) throws Exception {
        ObfuscationReflectionHelper.findMethod(MouseHandler.class, name, long.class, double.class, double.class)
                .invoke(mc.mouseHandler, window, a, b);
    }

    private static void press(Minecraft mc, long window, int button, int action) throws Exception {
        // m_91530_ is MouseHandler.onPress.
        ObfuscationReflectionHelper.findMethod(MouseHandler.class, "m_91530_",
                long.class, int.class, int.class, int.class).invoke(mc.mouseHandler, window, button, action, 0);
    }

    private static void key(Minecraft mc, long window, int code, int action) {
        mc.keyboardHandler.keyPress(window, code, GLFW.glfwGetKeyScancode(code), action, 0);
    }

    private static void onTick(TickEvent.ClientTickEvent event) {
        Sequence s = current;
        // A click such as Disconnect can make the game tick again before it returns.
        if (s == null || s.running || event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        long window = mc.getWindow().getWindow();
        if (InputConstants.isKeyDown(window, GLFW.GLFW_KEY_BACKSPACE)) {
            finish("the player pressed Backspace");
            return;
        }
        if (s.wait > 0) {
            s.wait--;
            return;
        }
        Part part = s.parts.poll();
        if (part == null) {
            finish("finished");
            return;
        }
        if (part.needsScreen() && mc.screen == null) {
            finish("no screen is open");
            return;
        }
        s.running = true;
        try {
            part.input().run(mc, window);
        } catch (Throwable t) {
            McBridge.LOGGER.warn("MC Bridge: screen input failed", t);
            Throwable cause = t.getCause() == null ? t : t.getCause();
            finish("failed: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
            return;
        } finally {
            s.running = false;
        }
        s.wait = part.pause();
        if (part.endsStep()) s.stepsDone++;
    }

    /** Releases anything still held and answers the waiting request. */
    private static void finish(String reason) {
        Sequence s = current;
        if (s == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (s.release != null) {
            try {
                s.release.run(mc, mc.getWindow().getWindow());
            } catch (Throwable t) {
                McBridge.LOGGER.warn("MC Bridge: could not release input", t);
            }
        }
        current = null;
        mc.options.pauseOnLostFocus = s.pauseOnLostFocus;
        JsonObject o = new JsonObject();
        o.addProperty("ended", reason);
        o.addProperty("steps_done", s.stepsDone);
        o.addProperty("steps", s.steps);
        if (mc.screen != null) {
            o.addProperty("open_screen", mc.screen.getTitle().getString());
            o.addProperty("screen_class", mc.screen.getClass().getName());
        }
        s.done.complete(o);
    }

    private static String string(JsonObject step, String name) {
        JsonElement v = step.get(name);
        if (v == null || !v.isJsonPrimitive()) throw new IllegalArgumentException("a step is missing " + name);
        return v.getAsString();
    }

    private static double number(JsonObject step, String name) {
        return parse(string(step, name));
    }

    private static double parse(String text) {
        try {
            double d = Double.parseDouble(text.trim());
            if (Double.isFinite(d)) return d;
        } catch (NumberFormatException ignored) {
            // reported below
        }
        throw new IllegalArgumentException("not a number: " + text);
    }
}
