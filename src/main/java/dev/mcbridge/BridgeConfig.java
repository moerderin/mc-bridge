package dev.mcbridge;

import net.minecraftforge.common.ForgeConfigSpec;

/** Server settings, written to <world>/serverconfig/mcbridge-server.toml. The server alone decides. */
final class BridgeConfig {
    static final ForgeConfigSpec SPEC;
    static final ForgeConfigSpec.BooleanValue ENABLED;
    static final ForgeConfigSpec.BooleanValue ALLOW_NON_OPS;
    static final ForgeConfigSpec.IntValue NON_OP_RANGE;
    static final ForgeConfigSpec.IntValue OP_LEVEL;
    static final ForgeConfigSpec.BooleanValue NON_OP_BLOCK_DATA;
    static final ForgeConfigSpec.BooleanValue NON_OP_LOGS;

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();
        ENABLED = b.comment("Answer MC Bridge read requests at all.")
                .define("enabled", true);
        ALLOW_NON_OPS = b.comment("Let players who are not op read through MC Bridge. Nobody can change anything through it.")
                .define("allowNonOps", true);
        NON_OP_RANGE = b.comment("0 lets non-ops read any loaded block in any dimension.",
                        "A higher number limits them to blocks that close to them, in their own dimension.")
                .defineInRange("nonOpRange", 0, 0, 1024);
        OP_LEVEL = b.comment("Permission level that counts as op. The limits below do not apply to ops.")
                .defineInRange("opLevel", 2, 1, 4);
        NON_OP_BLOCK_DATA = b.comment("Let non-ops read the saved data (contents, settings) of blocks.",
                        "Vanilla only lets ops do this, with /data.")
                .define("nonOpBlockData", true);
        NON_OP_LOGS = b.comment("Let non-ops read the server logs and crash reports. These can show other players'",
                        "chat, names, commands and positions. IPv4 addresses are masked.")
                .define("nonOpLogs", true);
        SPEC = b.build();
    }

    private BridgeConfig() {}
}
