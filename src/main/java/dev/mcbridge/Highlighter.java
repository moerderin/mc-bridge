package dev.mcbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.common.MinecraftForge;
import org.joml.Matrix4f;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Red boxes around blocks, drawn through walls so they can be found. A box stays until the player has
 * looked at it for its time in total (looking away pauses the count), then disappears. Only drawn on
 * this client: nothing is sent to the server and the world is not changed. Client thread only.
 */
final class Highlighter {
    private static final int MAX_HIGHLIGHTS = 64;
    private static final int DEFAULT_SECONDS = 5;
    private static final int MAX_SECONDS = 60;
    private static final double LOOK_RANGE = 128.0;
    /** How far outside the block the crosshair may be and still count, in blocks. */
    private static final double LOOK_MARGIN = 0.25;
    /** Longest step counted for one frame, so a freeze does not use up the time. */
    private static final double MAX_FRAME_SECONDS = 0.1;
    private static final float EDGE = 0.03F;

    private static final class Mark {
        double secondsLeft;

        Mark(double seconds) {
            secondsLeft = seconds;
        }
    }

    private record Key(String dimension, BlockPos pos) {}

    private static final Map<Key, Mark> MARKS = new LinkedHashMap<>();
    private static long lastFrame;

    private Highlighter() {}

    static void register() {
        MinecraftForge.EVENT_BUS.addListener(Highlighter::onRender);
        MinecraftForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut e) -> MARKS.clear());
    }

    /** blocks=x,y,z;x,y,z adds highlights, clear=1 removes all of them first. */
    static JsonObject request(Map<String, String> q) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) throw new IllegalArgumentException("not in a world");
        int seconds = DEFAULT_SECONDS;
        Map<Key, Mark> added = new LinkedHashMap<>();
        try {
            if (q.get("seconds") != null) {
                seconds = Math.max(1, Math.min(MAX_SECONDS, Integer.parseInt(q.get("seconds").trim())));
            }
            String dimension = q.getOrDefault("dimension", mc.level.dimension().location().toString());
            String blocks = q.get("blocks");
            if (blocks != null && !blocks.isBlank()) {
                for (String block : blocks.split(";")) {
                    String[] p = block.split(",");
                    if (p.length != 3) throw new IllegalArgumentException("blocks must look like x,y,z;x,y,z");
                    BlockPos pos = new BlockPos(Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim()),
                            Integer.parseInt(p[2].trim()));
                    added.put(new Key(dimension, pos), new Mark(seconds));
                }
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("positions and seconds must be integers");
        }
        boolean clear = "1".equals(q.get("clear"));
        if (!clear && added.isEmpty()) throw new IllegalArgumentException("give blocks, or clear=1");
        if (added.size() + (clear ? 0 : MARKS.size()) > MAX_HIGHLIGHTS) {
            throw new IllegalArgumentException("at most " + MAX_HIGHLIGHTS + " highlights at once");
        }
        if (clear) MARKS.clear();
        MARKS.putAll(added);

        JsonObject o = new JsonObject();
        o.addProperty("added", added.size());
        o.addProperty("active", MARKS.size());
        o.addProperty("seconds_of_looking", seconds);
        JsonArray elsewhere = new JsonArray();
        String here = mc.level.dimension().location().toString();
        added.keySet().stream().map(Key::dimension).distinct().filter(d -> !d.equals(here)).forEach(elsewhere::add);
        if (elsewhere.size() > 0) o.add("only_visible_in_other_dimension", elsewhere);
        return o;
    }

    private static void onRender(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) return;
        long now = System.nanoTime();
        double step = Math.min(MAX_FRAME_SECONDS, (now - lastFrame) / 1e9);
        lastFrame = now;
        Minecraft mc = Minecraft.getInstance();
        if (MARKS.isEmpty() || mc.level == null || mc.player == null) return;

        String here = mc.level.dimension().location().toString();
        Vec3 eye = mc.player.getEyePosition(event.getPartialTick());
        Vec3 end = eye.add(mc.player.getViewVector(event.getPartialTick()).scale(LOOK_RANGE));
        // Time only counts while the player is in the world view, not in a menu.
        boolean watching = mc.screen == null;

        MARKS.entrySet().removeIf(e -> {
            if (!watching || !e.getKey().dimension().equals(here)) return false;
            AABB box = new AABB(e.getKey().pos()).inflate(LOOK_MARGIN);
            if (box.contains(eye) || box.clip(eye, end).isPresent()) e.getValue().secondsLeft -= step;
            return e.getValue().secondsLeft <= 0;
        });

        Vec3 camera = event.getCamera().getPosition();
        PoseStack pose = event.getPoseStack();
        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        BufferBuilder buffer = Tesselator.getInstance().getBuilder();
        buffer.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        for (Key key : MARKS.keySet()) {
            if (!key.dimension().equals(here)) continue;
            pose.pushPose();
            // Offsets from the camera keep the numbers small far from the world origin.
            pose.translate(key.pos().getX() - camera.x, key.pos().getY() - camera.y, key.pos().getZ() - camera.z);
            draw(buffer, pose.last().pose());
            pose.popPose();
        }
        BufferUploader.drawWithShader(buffer.end());
        RenderSystem.disableBlend();
        RenderSystem.enableCull();
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
    }

    /** A faint red cube with solid red edges, in block-local coordinates. */
    private static void draw(BufferBuilder b, Matrix4f m) {
        cuboid(b, m, 0, 0, 0, 1, 1, 1, 50);
        float[] ends = {0, 1};
        for (float u : ends) {
            for (float v : ends) {
                cuboid(b, m, -EDGE, u - EDGE, v - EDGE, 1 + EDGE, u + EDGE, v + EDGE, 255);
                cuboid(b, m, u - EDGE, -EDGE, v - EDGE, u + EDGE, 1 + EDGE, v + EDGE, 255);
                cuboid(b, m, u - EDGE, v - EDGE, -EDGE, u + EDGE, v + EDGE, 1 + EDGE, 255);
            }
        }
    }

    private static void cuboid(BufferBuilder b, Matrix4f m, float x1, float y1, float z1, float x2, float y2,
                               float z2, int alpha) {
        quad(b, m, alpha, x1, y1, z1, x2, y1, z1, x2, y1, z2, x1, y1, z2);
        quad(b, m, alpha, x1, y2, z1, x1, y2, z2, x2, y2, z2, x2, y2, z1);
        quad(b, m, alpha, x1, y1, z1, x1, y2, z1, x2, y2, z1, x2, y1, z1);
        quad(b, m, alpha, x1, y1, z2, x2, y1, z2, x2, y2, z2, x1, y2, z2);
        quad(b, m, alpha, x1, y1, z1, x1, y1, z2, x1, y2, z2, x1, y2, z1);
        quad(b, m, alpha, x2, y1, z1, x2, y2, z1, x2, y2, z2, x2, y1, z2);
    }

    private static void quad(BufferBuilder b, Matrix4f m, int alpha, float... v) {
        for (int i = 0; i < 12; i += 3) {
            b.vertex(m, v[i], v[i + 1], v[i + 2]).color(255, 0, 0, alpha).endVertex();
        }
    }
}
