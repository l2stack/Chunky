package org.popcraft.chunky.platform;

import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;
import org.popcraft.chunky.util.ChunkCoordinate;
import org.popcraft.chunky.util.ChunkMath;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Folia-native turbo generation: one worker per region, each running synchronously on
 * that region's tick thread. All regions execute in parallel across Folia's region pool.
 */
public final class FoliaTurboRunner {
    private FoliaTurboRunner() {
    }

    public static void run(final JavaPlugin plugin,
                           final World world,
                           final Map<Long, ArrayDeque<ChunkCoordinate>> regionQueues,
                           final BooleanSupplier stopped,
                           final TurboPlatform.ChunkCallback onChunkLoaded,
                           final Runnable onFinished) {
        if (regionQueues.isEmpty()) {
            onFinished.run();
            return;
        }
        final AtomicInteger remainingRegions = new AtomicInteger(regionQueues.size());
        for (final Map.Entry<Long, ArrayDeque<ChunkCoordinate>> entry : regionQueues.entrySet()) {
            final long regionKey = entry.getKey();
            final int regionX = ChunkMath.unpackX(regionKey);
            final int regionZ = ChunkMath.unpackZ(regionKey);
            final ArrayDeque<ChunkCoordinate> queue = entry.getValue();
            Folia.schedule(plugin, world, regionX << 5, regionZ << 5, () -> {
                ChunkCoordinate chunk;
                while ((chunk = queue.poll()) != null) {
                    if (stopped.getAsBoolean()) {
                        break;
                    }
                    world.getChunkAt(chunk.x(), chunk.z(), true);
                    onChunkLoaded.accept(chunk.x(), chunk.z());
                }
                if (remainingRegions.decrementAndGet() == 0) {
                    onFinished.run();
                }
            });
        }
    }
}
