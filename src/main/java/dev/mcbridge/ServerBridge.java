package dev.mcbridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Client side of the optional server mod. First asks whether the server has it, and says so plainly
 * when it does not, so everything else keeps working. Called from the HTTP thread.
 */
final class ServerBridge {
    private static final long REPLY_WAIT_MS = 5000;

    private ServerBridge() {}

    static JsonObject status() throws Exception {
        if (!present()) return unavailable();
        JsonObject o = request("status", new JsonObject());
        o.addProperty("available", true);
        return o;
    }

    /** Sends one read operation to the server. ae2 and block default to the block under the crosshair. */
    static JsonObject read(String op, Map<String, String> q) throws Exception {
        if (!present()) return unavailable();
        JsonObject args = new JsonObject();
        q.forEach(args::addProperty);
        boolean needsPosition = op.equals("ae2") || op.equals("block");
        if (needsPosition && !args.has("x") && !args.has("y") && !args.has("z")) {
            JsonObject at = BridgeServer.onMain(ServerBridge::crosshair);
            at.entrySet().forEach(e -> args.add(e.getKey(), e.getValue()));
        }
        JsonObject o = request(op, args);
        o.addProperty("available", true);
        return o;
    }

    /** True if the server we are connected to registered the MC Bridge channel. */
    private static boolean present() throws Exception {
        return BridgeServer.onMain(() -> {
            ClientPacketListener connection = Minecraft.getInstance().getConnection();
            if (connection == null) throw new IllegalArgumentException("not in a world");
            JsonObject o = new JsonObject();
            o.addProperty("present", BridgeNet.CHANNEL.isRemotePresent(connection.getConnection()));
            return o;
        }).get("present").getAsBoolean();
    }

    private static JsonObject unavailable() {
        JsonObject o = new JsonObject();
        o.addProperty("available", false);
        o.addProperty("note", "This server does not have the MC Bridge mod. Everything else still works: use "
                + "the client tools, such as read_ae2, get_block and read_log.");
        return o;
    }

    private static JsonObject crosshair() {
        var player = Minecraft.getInstance().player;
        if (player == null) throw new IllegalArgumentException("not in a world");
        HitResult hit = player.pick(64.0, 1.0F, false);
        if (hit.getType() != HitResult.Type.BLOCK || !(hit instanceof BlockHitResult b)) {
            throw new IllegalArgumentException("give x, y, z or look at a block");
        }
        BlockPos p = b.getBlockPos();
        JsonObject o = new JsonObject();
        o.addProperty("x", String.valueOf(p.getX()));
        o.addProperty("y", String.valueOf(p.getY()));
        o.addProperty("z", String.valueOf(p.getZ()));
        return o;
    }

    private static JsonObject request(String op, JsonObject args) throws Exception {
        int id = BridgeNet.NEXT_ID.incrementAndGet();
        CompletableFuture<String> reply = new CompletableFuture<>();
        BridgeNet.PENDING.put(id, reply);
        try {
            BridgeServer.onMain(() -> {
                BridgeNet.CHANNEL.sendToServer(new BridgeNet.Request(id, op, args.toString()));
                return new JsonObject();
            });
            JsonObject o = JsonParser.parseString(reply.get(REPLY_WAIT_MS, TimeUnit.MILLISECONDS)).getAsJsonObject();
            if (!o.get("ok").getAsBoolean()) throw new IllegalArgumentException(o.get("error").getAsString());
            return o;
        } catch (TimeoutException e) {
            throw new IllegalArgumentException("the server did not answer in " + (REPLY_WAIT_MS / 1000) + "s");
        } finally {
            BridgeNet.PENDING.remove(id);
        }
    }
}
