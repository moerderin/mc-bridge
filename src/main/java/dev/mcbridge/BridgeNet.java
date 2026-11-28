package dev.mcbridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.Util;
import net.minecraft.server.MinecraftServer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * The channel between the client mod and the optional server mod. Both sides accept the other not
 * having it, so a client can join any server and a server accepts clients without the mod.
 * This class is loaded on dedicated servers: it must not use client-only classes.
 */
final class BridgeNet {
    private static final String PROTOCOL = "1";
    private static final int MAX_REQUEST_CHARS = 4000;
    private static final int MAX_REPLY_CHARS = 262_144;

    static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(McBridge.MODID, "main"),
            () -> PROTOCOL,
            NetworkRegistry.acceptMissingOr(PROTOCOL),
            NetworkRegistry.acceptMissingOr(PROTOCOL));

    /** Client side: requests waiting for the server's reply. */
    static final Map<Integer, CompletableFuture<String>> PENDING = new ConcurrentHashMap<>();
    static final AtomicInteger NEXT_ID = new AtomicInteger();

    record Request(int id, String op, String args) {}

    record Reply(int id, String json) {}

    private BridgeNet() {}

    static void register() {
        CHANNEL.registerMessage(0, Request.class,
                (m, buf) -> {
                    buf.writeVarInt(m.id());
                    buf.writeUtf(m.op(), 64);
                    buf.writeUtf(m.args(), MAX_REQUEST_CHARS);
                },
                (FriendlyByteBuf buf) -> new Request(buf.readVarInt(), buf.readUtf(64), buf.readUtf(MAX_REQUEST_CHARS)),
                BridgeNet::onRequest,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(1, Reply.class,
                (m, buf) -> {
                    buf.writeVarInt(m.id());
                    buf.writeUtf(m.json(), MAX_REPLY_CHARS);
                },
                (FriendlyByteBuf buf) -> new Reply(buf.readVarInt(), buf.readUtf(MAX_REPLY_CHARS)),
                BridgeNet::onReply,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
    }

    /** Runs on the server. The sender comes from the connection, never from the packet. */
    private static void onRequest(Request m, Supplier<NetworkEvent.Context> context) {
        NetworkEvent.Context ctx = context.get();
        ctx.enqueueWork(() -> {
            ServerPlayer player = ctx.getSender();
            if (player == null) return;
            if (ServerApi.isFileOp(m.op())) {
                // Check permission here on the server thread, then read the file off it.
                JsonObject refused = answer(() -> {
                    ServerApi.checkFileAccess(player);
                    return new JsonObject();
                });
                if (!refused.get("ok").getAsBoolean()) {
                    reply(player, m.id(), refused);
                    return;
                }
                MinecraftServer server = player.server;
                Util.ioPool().execute(() -> {
                    JsonObject out = answer(() -> {
                        JsonObject args = JsonParser.parseString(m.args()).getAsJsonObject();
                        return switch (m.op()) {
                            case "log" -> ServerFiles.log(args);
                            case "crash_list" -> ServerFiles.crashList();
                            default -> ServerFiles.crashRead(args);
                        };
                    });
                    server.execute(() -> reply(player, m.id(), out));
                });
                return;
            }
            reply(player, m.id(), answer(() ->
                    ServerApi.handle(player, m.op(), JsonParser.parseString(m.args()).getAsJsonObject())));
        });
        ctx.setPacketHandled(true);
    }

    /** Runs one operation and turns any failure into an error reply. */
    private static JsonObject answer(Callable<JsonObject> work) {
        try {
            JsonObject out = work.call();
            out.addProperty("ok", true);
            return out;
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        } catch (Throwable t) {
            McBridge.LOGGER.warn("MC Bridge server request failed", t);
            return error("server error: " + t.getClass().getSimpleName());
        }
    }

    private static void reply(ServerPlayer player, int id, JsonObject out) {
        String json = out.toString();
        if (json.length() > MAX_REPLY_CHARS) {
            json = error("reply too large: use a lower limit, a filter or a data path").toString();
        }
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), new Reply(id, json));
    }

    /** Runs on the client. Only completes the waiting request. */
    private static void onReply(Reply m, Supplier<NetworkEvent.Context> context) {
        CompletableFuture<String> waiting = PENDING.remove(m.id());
        if (waiting != null) waiting.complete(m.json());
        context.get().setPacketHandled(true);
    }

    private static JsonObject error(String message) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", message == null ? "error" : message);
        return o;
    }
}
