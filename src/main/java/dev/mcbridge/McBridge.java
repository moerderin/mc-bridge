package dev.mcbridge;

import com.mojang.logging.LogUtils;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;

/**
 * MC Bridge. On a client it runs the local bridge for the MCP connector. On a server it is optional
 * and answers read-only requests from clients, with permissions checked on the server.
 */
@Mod(McBridge.MODID)
public class McBridge {
    public static final String MODID = "mcbridge";
    public static final String VERSION = "0.9.0";
    public static final Logger LOGGER = LogUtils.getLogger();

    public McBridge() {
        BridgeNet.register();
        ModLoadingContext.get().registerConfig(ModConfig.Type.SERVER, BridgeConfig.SPEC);
        // This event only fires on a client, so client classes are never touched on a server.
        FMLJavaModLoadingContext.get().getModEventBus().addListener(this::clientSetup);
    }

    private void clientSetup(FMLClientSetupEvent event) {
        // Never let a bridge failure take the game down.
        try {
            Highlighter.register();
            Controller.register();
            BridgeServer.start();
        } catch (Throwable t) {
            LOGGER.error("MC Bridge failed to start; the game continues without it", t);
        }
    }
}
