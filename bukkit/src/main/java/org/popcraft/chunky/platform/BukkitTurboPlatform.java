package org.popcraft.chunky.platform;

import org.popcraft.chunky.ChunkyBukkit;

public final class BukkitTurboPlatform implements TurboPlatform {
    private final ChunkyBukkit plugin;

    public BukkitTurboPlatform(final ChunkyBukkit plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean isAvailable() {
        return Folia.isFolia();
    }

    @Override
    public void run(final TurboRunContext context) {
        final BukkitWorld bukkitWorld = (BukkitWorld) context.getWorld();
        FoliaTurboRunner.run(
                plugin,
                bukkitWorld.getHandle(),
                context.getRegionQueues(),
                context.getStopped(),
                context.getOnChunkLoaded(),
                context.getOnFinished()
        );
    }
}
