package dev.mcbridge;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * A picture of the game's own last drawn frame (not the desktop or other windows), returned as a JPEG.
 * Nothing is written to disk. Called from the HTTP thread; only the capture runs on the render thread.
 */
final class ScreenCapture {
    private static final int DEFAULT_WIDTH = 1280;
    private static final int MIN_WIDTH = 320;
    private static final int MAX_WIDTH = 1920;

    private ScreenCapture() {}

    static JsonObject take(Map<String, String> q) throws Exception {
        int maxWidth = DEFAULT_WIDTH;
        if (q.get("width") != null) {
            try {
                maxWidth = Math.max(MIN_WIDTH, Math.min(MAX_WIDTH, Integer.parseInt(q.get("width").trim())));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("width must be an integer");
            }
        }
        Minecraft mc = Minecraft.getInstance();
        // Tasks run between frames, so the render target still holds the last complete one.
        NativeImage frame;
        try {
            frame = mc.submit(() -> Screenshot.takeScreenshot(mc.getMainRenderTarget())).get(5, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw new IllegalStateException("could not capture the frame", e.getCause());
        }

        BufferedImage full;
        try (frame) {
            int w = frame.getWidth();
            int h = frame.getHeight();
            full = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            int[] row = new int[w];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int abgr = frame.getPixelRGBA(x, y);
                    row[x] = (abgr & 0xFF) << 16 | (abgr & 0xFF00) | (abgr >> 16 & 0xFF);
                }
                full.setRGB(0, y, w, 1, row, 0, w);
            }
        }
        return encode(full, maxWidth);
    }

    private static JsonObject encode(BufferedImage full, int maxWidth) throws IOException {
        BufferedImage out = full;
        if (full.getWidth() > maxWidth) {
            int height = Math.max(1, full.getHeight() * maxWidth / full.getWidth());
            out = new BufferedImage(maxWidth, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(full, 0, 0, maxWidth, height, null);
            g.dispose();
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (!ImageIO.write(out, "jpg", bytes)) throw new IOException("no JPEG writer available");

        JsonObject o = new JsonObject();
        o.addProperty("width", out.getWidth());
        o.addProperty("height", out.getHeight());
        o.addProperty("window_width", full.getWidth());
        o.addProperty("window_height", full.getHeight());
        o.addProperty("image_mime", "image/jpeg");
        o.addProperty("image_base64", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        return o;
    }
}
