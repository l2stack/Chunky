package org.popcraft.chunky.util;

import org.popcraft.chunky.iterator.ChunkIterator;
import org.popcraft.chunky.shape.Shape;
import org.popcraft.chunky.shape.ShapeType;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

public final class TurboRegionPlanner {
    private TurboRegionPlanner() {
    }

    public static PlanResult plan(final ChunkIterator iterator,
                                  final Shape shape,
                                  final String selectionShape,
                                  final boolean skipShapeCheck,
                                  final boolean skipRegionCache,
                                  final boolean forceLoadExistingChunks,
                                  final RegionCache.WorldState worldState) {
        final boolean skipShape = skipShapeCheck && ShapeType.SQUARE.equals(selectionShape);
        final Map<Long, ArrayDeque<ChunkCoordinate>> regionQueues = new LinkedHashMap<>();
        long skipped = 0L;
        while (iterator.hasNext()) {
            final ChunkCoordinate chunk = iterator.next();
            final int chunkCenterX = (chunk.x() << 4) + 8;
            final int chunkCenterZ = (chunk.z() << 4) + 8;
            if (!skipShape && !shape.isBounding(chunkCenterX, chunkCenterZ)) {
                ++skipped;
                continue;
            }
            if (!skipRegionCache && !forceLoadExistingChunks && worldState.isGenerated(chunk.x(), chunk.z())) {
                ++skipped;
                continue;
            }
            final long regionKey = ChunkMath.pack(chunk.x() >> 5, chunk.z() >> 5);
            regionQueues.computeIfAbsent(regionKey, ignored -> new ArrayDeque<>()).addLast(chunk);
        }
        return new PlanResult(regionQueues, skipped);
    }

    public record PlanResult(Map<Long, ArrayDeque<ChunkCoordinate>> regionQueues, long skipped) {
    }
}
