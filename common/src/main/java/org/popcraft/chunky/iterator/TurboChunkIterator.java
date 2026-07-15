package org.popcraft.chunky.iterator;

import org.popcraft.chunky.Selection;
import org.popcraft.chunky.util.ChunkCoordinate;
import org.popcraft.chunky.util.Hilbert;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * Round-robin chunk iterator that distributes work across Folia region threads.
 * Unlike {@link RegionChunkIterator}, which fully drains one 32x32 region before
 * moving to the next, this iterator takes one chunk from each region in turn so
 * many region threads can generate chunks in parallel.
 */
public class TurboChunkIterator implements ChunkIterator {
    private final List<RegionProgress> regionProgresses;
    private final long totalChunks;
    private int currentRegionIndex;
    private boolean hasNext = true;

    public TurboChunkIterator(final Selection selection, final long count) {
        this(selection);
        if (count <= 0) {
            return;
        }
        fastForward(count);
    }

    public TurboChunkIterator(final Selection selection) {
        final int centerRegionX = selection.centerRegionX();
        final int centerRegionZ = selection.centerRegionZ();
        final int radiusRegions = selection.radiusRegionsX();
        final int centerChunkX = selection.centerChunkX();
        final int centerChunkZ = selection.centerChunkZ();
        final int radiusChunks = selection.radiusChunksX();
        final int minChunkX = centerChunkX - radiusChunks;
        final int minChunkZ = centerChunkZ - radiusChunks;
        final int maxChunkX = centerChunkX + radiusChunks;
        final int maxChunkZ = centerChunkZ + radiusChunks;
        final long diameterChunks = selection.diameterChunksX();
        this.totalChunks = diameterChunks * diameterChunks;
        this.regionProgresses = new ArrayList<>();
        this.currentRegionIndex = 0;
        collectRegions(centerRegionX, centerRegionZ, radiusRegions, minChunkX, minChunkZ, maxChunkX, maxChunkZ);
        this.hasNext = regionProgresses.stream().anyMatch(RegionProgress::hasNext);
    }

    private void collectRegions(final int centerRegionX, final int centerRegionZ, final int radiusRegions,
                                final int minChunkX, final int minChunkZ, final int maxChunkX, final int maxChunkZ) {
        int regionX = centerRegionX;
        int regionZ = centerRegionZ;
        int annulusRegions = 0;
        int spanRegions = 0;
        int downRegions = 0;
        int leftRegions = 0;
        int upRegions = 0;
        int rightRegions = 0;
        boolean hasNextRegion = true;
        while (hasNextRegion) {
            final RegionProgress progress = new RegionProgress(regionX, regionZ, minChunkX, minChunkZ, maxChunkX, maxChunkZ);
            if (progress.total() > 0) {
                regionProgresses.add(progress);
            }
            if (regionX == centerRegionX + annulusRegions && regionZ == centerRegionZ + annulusRegions) {
                ++annulusRegions;
                ++regionX;
                ++regionZ;
                if (annulusRegions > radiusRegions) {
                    hasNextRegion = false;
                }
                spanRegions = 2 * annulusRegions;
                downRegions = leftRegions = upRegions = rightRegions = 0;
            }
            if (downRegions < spanRegions) {
                --regionZ;
                ++downRegions;
            } else if (leftRegions < spanRegions) {
                --regionX;
                ++leftRegions;
            } else if (upRegions < spanRegions) {
                ++regionZ;
                ++upRegions;
            } else if (rightRegions < spanRegions) {
                ++regionX;
                ++rightRegions;
            }
        }
    }

    private void fastForward(final long count) {
        long remaining = count;
        while (remaining > 0 && hasNext) {
            boolean advanced = false;
            for (int i = 0; i < regionProgresses.size() && remaining > 0; ++i) {
                final RegionProgress progress = regionProgresses.get(currentRegionIndex);
                currentRegionIndex = (currentRegionIndex + 1) % regionProgresses.size();
                if (progress.hasNext()) {
                    progress.next();
                    --remaining;
                    advanced = true;
                }
            }
            if (!advanced) {
                hasNext = false;
            }
        }
        hasNext = regionProgresses.stream().anyMatch(RegionProgress::hasNext);
    }

    @Override
    public boolean hasNext() {
        if (!hasNext) {
            return false;
        }
        for (final RegionProgress progress : regionProgresses) {
            if (progress.hasNext()) {
                return true;
            }
        }
        hasNext = false;
        return false;
    }

    @Override
    public ChunkCoordinate next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        final int size = regionProgresses.size();
        for (int attempts = 0; attempts < size; ++attempts) {
            final RegionProgress progress = regionProgresses.get(currentRegionIndex);
            currentRegionIndex = (currentRegionIndex + 1) % size;
            if (progress.hasNext()) {
                return progress.next();
            }
        }
        hasNext = false;
        throw new NoSuchElementException();
    }

    @Override
    public long total() {
        return totalChunks;
    }

    @Override
    public String name() {
        return PatternType.TURBO;
    }

    private static final class RegionProgress {
        private final int minX;
        private final int minZ;
        private final int sizeZ;
        private final int total;
        private final boolean full;
        private int current;
        private int offsetX;
        private int offsetZ;
        private boolean hasNext = true;

        RegionProgress(final int regionX, final int regionZ,
                       final int minChunkX, final int minChunkZ, final int maxChunkX, final int maxChunkZ) {
            final int lowEdgeX = regionX << 5;
            final int lowEdgeZ = regionZ << 5;
            final int highEdgeX = lowEdgeX + 31;
            final int highEdgeZ = lowEdgeZ + 31;
            this.minX = Math.max(lowEdgeX, minChunkX);
            this.minZ = Math.max(lowEdgeZ, minChunkZ);
            final int maxX = Math.min(highEdgeX, maxChunkX);
            final int maxZ = Math.min(highEdgeZ, maxChunkZ);
            final int sizeX = maxX - minX + 1;
            if (minX > highEdgeX || minZ > highEdgeZ || maxX < lowEdgeX || maxZ < lowEdgeZ) {
                this.sizeZ = 0;
                this.total = 0;
                this.full = false;
                this.hasNext = false;
            } else {
                this.sizeZ = maxZ - minZ + 1;
                this.total = sizeX * sizeZ;
                this.full = total == 1024;
            }
        }

        boolean hasNext() {
            return hasNext;
        }

        ChunkCoordinate next() {
            if (!hasNext) {
                throw new NoSuchElementException();
            }
            final ChunkCoordinate chunkCoord;
            if (full) {
                final ChunkCoordinate offset = Hilbert.regionDistanceToChunkCoordinateOffset(current);
                chunkCoord = new ChunkCoordinate(minX + offset.x(), minZ + offset.z());
            } else {
                chunkCoord = new ChunkCoordinate(minX + offsetX, minZ + offsetZ);
                if (++offsetZ >= sizeZ) {
                    offsetZ = 0;
                    ++offsetX;
                }
            }
            ++current;
            if (current >= total) {
                hasNext = false;
            }
            return chunkCoord;
        }

        int total() {
            return total;
        }
    }
}
