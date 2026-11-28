package dev.mcbridge;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.AbstractContainerMenu;

import java.util.Map;

/**
 * Reads whatever the open Applied Energistics 2 screen (or an add-on screen built on it) holds on the
 * client. Read-only: it never clicks, sends packets or changes state. Client only; must be called on
 * the client main thread.
 */
final class Ae2Screens {
    private Ae2Screens() {}

    static JsonObject read(Map<String, String> q) {
        Ae2Reader.Query query = Ae2Reader.query(q.get("section"), q.get("filter"), q.get("offset"), q.get("limit"));

        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) throw new IllegalArgumentException("not in a world");
        Screen screen = mc.screen;
        JsonObject o = new JsonObject();
        if (screen == null) {
            o.addProperty("ae2_screen_open", false);
            o.addProperty("note", "No screen is open. Ask the player to open an AE2 terminal or machine and leave it open.");
            return o;
        }
        o.addProperty("screen_class", screen.getClass().getName());
        o.addProperty("title", screen.getTitle().getString());
        if (!Ae2Reader.isA(screen, Ae2Reader.AE_SCREEN)) {
            o.addProperty("ae2_screen_open", false);
            o.addProperty("note", "The open screen is not an AE2 screen.");
            return o;
        }
        o.addProperty("ae2_screen_open", true);
        AbstractContainerMenu menu = screen instanceof AbstractContainerScreen<?> c ? c.getMenu() : null;
        if (menu != null) o.addProperty("menu_class", menu.getClass().getName());

        if (Ae2Reader.isA(screen, "appeng.client.gui.me.common.MEStorageScreen")) {
            Ae2Reader.section(o, query, "storage", () -> Ae2Reader.storage(screen, query));
        }
        if (Ae2Reader.isA(screen, "appeng.client.gui.me.crafting.CraftingCPUScreen")) {
            Ae2Reader.section(o, query, "crafting", () -> Ae2Reader.crafting(screen, menu, query));
        }
        if (Ae2Reader.isA(screen, "appeng.client.gui.me.crafting.CraftConfirmScreen")) {
            Ae2Reader.section(o, query, "plan", () -> Ae2Reader.plan(menu, query));
        }
        if (Ae2Reader.hasField(screen, "byId")) {
            Ae2Reader.section(o, query, "patterns", () -> Ae2Reader.providerPatterns(screen, query, mc.level));
        }
        if (Ae2Reader.hasField(screen, "infos")) {
            Ae2Reader.section(o, query, "patterns", () -> Ae2Reader.matrixPatterns(screen, query, mc.level));
        }
        if (Ae2Reader.isA(screen, "appeng.client.gui.me.networktool.NetworkStatusScreen")) {
            Ae2Reader.section(o, query, "network", () -> Ae2Reader.network(screen, query));
        }
        if (menu != null && Ae2Reader.isA(menu, Ae2Reader.AE_MENU)) {
            Ae2Reader.section(o, query, "slots", () -> Ae2Reader.slots(menu, query, mc.level));
            Ae2Reader.section(o, query, "settings", () -> Ae2Reader.settings(menu));
        }
        o.addProperty("note", "Client-side view of the open screen only. AE2 sends this data while the screen is "
                + "open, so open a different screen to see other parts of the network.");
        return o;
    }
}
