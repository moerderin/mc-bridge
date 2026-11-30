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
 * and answers requests from clients, with permissions checked on the server. They only read, except for
 * the op-only file access that the server owner can switch on.
 */
@Mod(McBridge.MODID)
public class McBridge {
    public static final String MODID = "mcbridge";
    public static final String VERSION = "0.10.0";
    public static final Logger LOGGER = LogUtils.getLogger();

    public McBridge() {
        BridgeNet.register();
        ModLoadingContext.get().registerConfig(ModConfig.Type.SERVER, BridgeConfig.SPEC);
        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, BridgeConfig.CLIENT_SPEC);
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
