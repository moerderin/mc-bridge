package dev.mcbridge;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientChatReceivedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.ArrayList;
import java.util.List;

/**
 * Collects chat and system messages while a command is in flight so the reply can be returned.
 * Messages are not cancelled, so the player still sees everything in chat.
 */
@Mod.EventBusSubscriber(modid = McBridge.MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ChatCapture {
    private static final Object LOCK = new Object();
    private static final int MAX_MESSAGES = 50;
    private static final int MAX_CHARS_PER_MESSAGE = 20000;

    private static final List<String> BUFFER = new ArrayList<>();
    private static boolean active = false;
    private static long lastAt = 0;

    private ChatCapture() {}

    static void begin() {
        synchronized (LOCK) {
            BUFFER.clear();
            active = true;
            lastAt = System.currentTimeMillis();
        }
    }

    static List<String> end() {
        synchronized (LOCK) {
            active = false;
            List<String> copy = new ArrayList<>(BUFFER);
            BUFFER.clear();
            return copy;
        }
    }

    static int count() {
        synchronized (LOCK) {
            return BUFFER.size();
        }
    }

    static long idleMillis() {
        synchronized (LOCK) {
            return System.currentTimeMillis() - lastAt;
        }
    }

    @SubscribeEvent
    public static void onChat(ClientChatReceivedEvent event) {
        synchronized (LOCK) {
            if (!active || BUFFER.size() >= MAX_MESSAGES) return;
            String s = event.getMessage().getString();
            if (s.length() > MAX_CHARS_PER_MESSAGE) s = s.substring(0, MAX_CHARS_PER_MESSAGE);
            BUFFER.add(s);
            lastAt = System.currentTimeMillis();
        }
    }
}
