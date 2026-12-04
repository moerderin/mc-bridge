package dev.mcbridge;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;
import org.lwjgl.glfw.GLFW;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Plays the local player the way their own keyboard and mouse would: it holds the game's key bindings,
 * turns the view and picks hotbar slots, so the server applies its normal rules. One action runs at a
 * time and always ends: after its ticks, when a screen opens, on death, when the player presses
 * Backspace in the game, or on a stop request. State is only touched on the client main thread.
 */
final class Controller {
    private static final int MAX_TICKS = 600;
    private static final int DEFAULT_WALK_TICKS = 200;
    private static final double ARRIVED = 0.6;
    private static final int STUCK_TICKS = 40;

    private static final class Action {
        final CompletableFuture<JsonObject> done = new CompletableFuture<>();
        final List<KeyMapping> held = new ArrayList<>();
        int ticksLeft;
        Vec3 walkTo;
        Vec3 lastPos;
        int stillTicks;
        boolean clickAttack;
        boolean clickUse;
        boolean started;
        boolean pauseOnLostFocus;
        Boolean mouseGrabbed;
    }

    private static Action current;

    private Controller() {}

    static void register() {
        MinecraftForge.EVENT_BUS.addListener(Controller::onTick);
    }

    static boolean isBusy() {
        return current != null;
    }

    /** Runs one action and returns when it has finished. Called from the HTTP thread. */
    static JsonObject run(Map<String, String> q) throws Exception {
        if ("1".equals(q.get("stop"))) {
            return BridgeServer.onMain(() -> {
                boolean was = ScreenInput.cancel("stopped by request") | current != null;
                finish("stopped by request");
                JsonObject o = state();
                o.addProperty("stopped_an_action", was);
                return o;
            });
        }
        Action[] started = new Action[1];
        BridgeServer.onMain(() -> {
            started[0] = start(q);
            return new JsonObject();
        });
        try {
            // Twice the longest action, in case the game runs slowly.
            return started[0].done.get(MAX_TICKS / 10, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return BridgeServer.onMain(() -> {
                if (current == started[0]) finish("timed out");
                return started[0].done.join();
            });
        }
    }

    private static Action start(Map<String, String> q) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) throw new IllegalArgumentException("not in a world");
        if (current != null || ScreenInput.isBusy()) {
            throw new IllegalArgumentException("another action is running; stop it first");
        }
        if (mc.screen instanceof PauseScreen) mc.setScreen(null);
        if (mc.screen != null) throw new IllegalArgumentException("close the open screen in the game first");
        if (!p.isAlive()) throw new IllegalArgumentException("the player is dead");

        Options keys = mc.options;
        Action a = new Action();
        String held = q.get("keys");
        if (held != null) {
            for (String name : held.split(",")) {
                if (name.isBlank()) continue;
                a.held.add(switch (name.trim().toLowerCase()) {
                    case "forward" -> keys.keyUp;
                    case "back" -> keys.keyDown;
                    case "left" -> keys.keyLeft;
                    case "right" -> keys.keyRight;
                    case "jump" -> keys.keyJump;
                    case "sneak" -> keys.keyShift;
                    case "sprint" -> keys.keySprint;
                    case "attack" -> keys.keyAttack;
                    case "use" -> keys.keyUse;
                    default -> throw new IllegalArgumentException("unknown key: " + name);
                });
            }
        }
        String click = q.get("click");
        if (click != null) {
            if (click.equals("attack")) a.clickAttack = true;
            else if (click.equals("use")) a.clickUse = true;
            else throw new IllegalArgumentException("click must be attack or use");
        }
        if (q.get("walk_x") != null || q.get("walk_z") != null) {
            a.walkTo = new Vec3(decimal(q, "walk_x"), 0, decimal(q, "walk_z"));
        }
        int ticks = q.get("ticks") == null ? (a.walkTo != null ? DEFAULT_WALK_TICKS : a.held.isEmpty() ? 2 : 20)
                : (int) decimal(q, "ticks");
        a.ticksLeft = Math.max(1, Math.min(MAX_TICKS, ticks));

        Integer slot = null;
        if (q.get("slot") != null) {
            slot = (int) decimal(q, "slot");
            if (slot < 0 || slot > 8) throw new IllegalArgumentException("slot must be 0-8");
        }
        Float yaw = q.get("yaw") == null ? null : (float) decimal(q, "yaw");
        Float pitch = q.get("pitch") == null ? null : (float) decimal(q, "pitch");
        Vec3 lookAt = null;
        if (q.get("look_x") != null || q.get("look_y") != null || q.get("look_z") != null) {
            lookAt = new Vec3(decimal(q, "look_x"), decimal(q, "look_y"), decimal(q, "look_z"));
        }

        // Everything is valid, so change the player now.
        if (slot != null) p.getInventory().selected = slot;
        if (yaw != null) p.setYRot(yaw);
        if (pitch != null) p.setXRot(Mth.clamp(pitch, -90, 90));
        if (lookAt != null) look(p, lookAt);

        // The game window is usually in the background while this runs: do not pause, and let held
        // attack keep breaking, which the game only does while it thinks it has the mouse.
        a.pauseOnLostFocus = keys.pauseOnLostFocus;
        keys.pauseOnLostFocus = false;
        if (a.held.contains(keys.keyAttack) && !mc.mouseHandler.isMouseGrabbed()) {
            a.mouseGrabbed = false;
            setGrabbed(true);
        }
        current = a;
        mc.gui.setOverlayMessage(Component.literal("MC Bridge is controlling you. Backspace stops it."), false);
        return a;
    }

    private static void onTick(TickEvent.ClientTickEvent event) {
        Action a = current;
        if (a == null) return;
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) {
            finish("left the world");
        } else if (InputConstants.isKeyDown(mc.getWindow().getWindow(), GLFW.GLFW_KEY_BACKSPACE)) {
            finish("the player pressed Backspace");
        } else if (!p.isAlive()) {
            finish("the player died");
        } else if (mc.screen != null) {
            finish("a screen opened");
        } else if (event.phase == TickEvent.Phase.START) {
            if (a.ticksLeft <= 0) {
                finish(a.walkTo == null ? "finished" : "ran out of ticks before arriving");
                return;
            }
            a.ticksLeft--;
            if (a.walkTo != null && !walk(a, mc, p)) return;
            for (KeyMapping key : a.held) {
                if (!key.isDown()) key.setDown(true);
            }
            if (!a.started) {
                a.started = true;
                // One press, the same as clicking the bound button once.
                if (a.clickAttack || a.held.contains(mc.options.keyAttack)) KeyMapping.click(mc.options.keyAttack.getKey());
                if (a.clickUse || a.held.contains(mc.options.keyUse)) KeyMapping.click(mc.options.keyUse.getKey());
            }
        }
    }

    /** Heads straight for the target, jumping at obstacles. There is no path finding. */
    private static boolean walk(Action a, Minecraft mc, LocalPlayer p) {
        double dx = a.walkTo.x - p.getX();
        double dz = a.walkTo.z - p.getZ();
        if (dx * dx + dz * dz <= ARRIVED * ARRIVED) {
            finish("arrived");
            return false;
        }
        p.setYRot((float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90.0F);
        if (a.lastPos != null && p.position().distanceToSqr(a.lastPos) < 0.0004) a.stillTicks++;
        else a.stillTicks = 0;
        a.lastPos = p.position();
        if (a.stillTicks >= STUCK_TICKS) {
            finish("stuck: something is in the way");
            return false;
        }
        if (!a.held.contains(mc.options.keyUp)) a.held.add(mc.options.keyUp);
        if (p.horizontalCollision && p.onGround()) p.jumpFromGround();
        return true;
    }

    /** Releases everything and answers the waiting request. */
    private static void finish(String reason) {
        Action a = current;
        if (a == null) return;
        current = null;
        Options options = Minecraft.getInstance().options;
        for (KeyMapping key : a.held) {
            key.setDown(false);
            // A toggle key ignores release; pressing it again switches it off.
            if (key == options.keyShift && options.toggleCrouch().get()
                    || key == options.keySprint && options.toggleSprint().get()) {
                if (key.isDown()) key.setDown(true);
            }
        }
        options.pauseOnLostFocus = a.pauseOnLostFocus;
        if (a.mouseGrabbed != null) setGrabbed(a.mouseGrabbed);
        JsonObject o = state();
        o.addProperty("ended", reason);
        a.done.complete(o);
    }

    private static JsonObject state() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        JsonObject o = new JsonObject();
        if (p == null || mc.level == null) return o;
        o.addProperty("position", String.format("%.2f %.2f %.2f", p.getX(), p.getY(), p.getZ()));
        o.addProperty("yaw", Mth.wrapDegrees(p.getYRot()));
        o.addProperty("pitch", p.getXRot());
        o.addProperty("health", p.getHealth());
        o.addProperty("food", p.getFoodData().getFoodLevel());
        o.addProperty("hotbar_slot", p.getInventory().selected);
        o.addProperty("held_item", BuiltInRegistries.ITEM.getKey(p.getMainHandItem().getItem()).toString());
        o.addProperty("held_count", p.getMainHandItem().getCount());
        if (mc.screen != null) o.addProperty("open_screen", mc.screen.getTitle().getString());
        HitResult hit = p.pick(p.getAbilities().instabuild ? 5.0 : 4.5, 1.0F, false);
        if (hit.getType() == HitResult.Type.BLOCK && hit instanceof BlockHitResult b) {
            o.addProperty("looking_at", BuiltInRegistries.BLOCK.getKey(mc.level.getBlockState(b.getBlockPos()).getBlock())
                    + " at " + b.getBlockPos().toShortString());
        }
        return o;
    }

    private static void look(LocalPlayer p, Vec3 target) {
        Vec3 d = target.subtract(p.getEyePosition());
        double flat = Math.sqrt(d.x * d.x + d.z * d.z);
        p.setYRot((float) (Mth.atan2(d.z, d.x) * Mth.RAD_TO_DEG) - 90.0F);
        p.setXRot(Mth.clamp((float) -(Mth.atan2(d.y, flat) * Mth.RAD_TO_DEG), -90, 90));
    }

    private static void setGrabbed(boolean value) {
        try {
            // f_91520_ is MouseHandler.mouseGrabbed. The cursor itself is not captured or moved.
            Field f = ObfuscationReflectionHelper.findField(net.minecraft.client.MouseHandler.class, "f_91520_");
            f.setBoolean(Minecraft.getInstance().mouseHandler, value);
        } catch (Exception e) {
            McBridge.LOGGER.warn("MC Bridge: held attack may not work while the game is in the background", e);
        }
    }

    private static double decimal(Map<String, String> q, String name) {
        String v = q.get(name);
        if (v == null) throw new IllegalArgumentException("missing parameter: " + name);
        try {
            double d = Double.parseDouble(v.trim());
            if (!Double.isFinite(d)) throw new NumberFormatException();
            return d;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("parameter " + name + " must be a number");
        }
    }
}
