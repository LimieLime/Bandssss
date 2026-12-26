package nan;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;

public class NanMod implements ModInitializer {
    /** true while a Nan is joining, so the join message gets swallowed. */
    public static volatile boolean silent = false;

    private static NanConfig config;

    public static NanConfig config() {
        return config;
    }

    @Override
    public void onInitialize() {
        config = NanConfig.load();
        CommandRegistrationCallback.EVENT.register((dispatcher, ctx, selection) -> NanCommand.register(dispatcher));
        CommandRegistrationCallback.EVENT.register((dispatcher, ctx, selection) -> Bandits.register(dispatcher));
        UseItemCallback.EVENT.register(NanRod::onUse);
        Bandits.init();
        ServerTickEvents.END_SERVER_TICK.register(Bandits::tickAll);
        ServerTickEvents.END_SERVER_TICK.register(NanArmy::tickAll);
        ServerLifecycleEvents.SERVER_STOPPING.register(Bandits::shutdown);
        ServerLifecycleEvents.SERVER_STOPPING.register(NanArmy::shutdown);
    }
}
