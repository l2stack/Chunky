package org.popcraft.chunky.platform;

import org.popcraft.chunky.util.ChunkCoordinate;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.function.BooleanSupplier;

public interface TurboPlatform {
    TurboPlatform NONE = new TurboPlatform() {
        @Override
        public boolean isAvailable() {
            return false;
        }

        @Override
        public void run(final TurboRunContext context) {
        }
    };

    boolean isAvailable();

    void run(TurboRunContext context);

    final class TurboRunContext {
        private final World world;
        private final Map<Long, ArrayDeque<ChunkCoordinate>> regionQueues;
        private final BooleanSupplier stopped;
        private final ChunkCallback onChunkLoaded;
        private final Runnable onFinished;

        public TurboRunContext(final World world,
                               final Map<Long, ArrayDeque<ChunkCoordinate>> regionQueues,
                               final BooleanSupplier stopped,
                               final ChunkCallback onChunkLoaded,
                               final Runnable onFinished) {
            this.world = world;
            this.regionQueues = regionQueues;
            this.stopped = stopped;
            this.onChunkLoaded = onChunkLoaded;
            this.onFinished = onFinished;
        }

        public World getWorld() {
            return world;
        }

        public Map<Long, ArrayDeque<ChunkCoordinate>> getRegionQueues() {
            return regionQueues;
        }

        public BooleanSupplier getStopped() {
            return stopped;
        }

        public ChunkCallback getOnChunkLoaded() {
            return onChunkLoaded;
        }

        public Runnable getOnFinished() {
            return onFinished;
        }
    }

    @FunctionalInterface
    interface ChunkCallback {
        void accept(int chunkX, int chunkZ);
    }
}
