package org.popcraft.chunky;

import org.popcraft.chunky.api.event.task.GenerationCompleteEvent;
import org.popcraft.chunky.api.event.task.GenerationProgressEvent;
import org.popcraft.chunky.event.task.GenerationTaskFinishEvent;
import org.popcraft.chunky.event.task.GenerationTaskUpdateEvent;
import org.popcraft.chunky.iterator.ChunkIterator;
import org.popcraft.chunky.iterator.ChunkIteratorFactory;
import org.popcraft.chunky.iterator.PatternType;
import org.popcraft.chunky.platform.Sender;
import org.popcraft.chunky.shape.Shape;
import org.popcraft.chunky.shape.ShapeFactory;
import org.popcraft.chunky.shape.ShapeType;
import org.popcraft.chunky.platform.TurboPlatform;
import org.popcraft.chunky.util.ChunkCoordinate;
import org.popcraft.chunky.util.ChunkMath;
import org.popcraft.chunky.util.Input;
import org.popcraft.chunky.util.Pair;
import org.popcraft.chunky.util.RegionCache;
import org.popcraft.chunky.util.TurboRegionPlanner;
import org.popcraft.chunky.util.TranslationKey;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

public class GenerationTask implements Runnable {
    private static final int DEFAULT_MAX_WORKING_COUNT = Input.tryInteger(System.getProperty("chunky.maxWorkingCount")).orElse(50);
    private static final double SAMPLE_INTERVAL = 1000d * Math.max(Input.tryInteger(System.getProperty("chunky.sampleInterval")).orElse(30), 30);
    private static final double SAMPLE_SUB_INTERVAL = SAMPLE_INTERVAL / 30;
    private final Chunky chunky;
    private final Selection selection;
    private final Shape shape;
    private final boolean turboMode;
    private final int maxWorkingCount;
    private final AtomicLong startTime = new AtomicLong();
    private final AtomicLong updateTime = new AtomicLong();
    private final AtomicLong finishedChunks = new AtomicLong();
    private final Deque<Pair<Long, AtomicLong>> updateSamples = new ConcurrentLinkedDeque<>();
    private final Progress progress;
    private final RegionCache.WorldState worldState;
    private ChunkIterator chunkIterator;
    private boolean stopped, cancelled;
    private long prevTime;

    public GenerationTask(final Chunky chunky, final Selection selection, final long count, final long time, final boolean cancelled) {
        this(chunky, selection, PatternType.TURBO.equals(selection.pattern().getType()));
        this.chunkIterator = ChunkIteratorFactory.getChunkIterator(selection, count);
        this.finishedChunks.set(count);
        this.cancelled = cancelled;
        this.prevTime = time;
    }

    public GenerationTask(final Chunky chunky, final Selection selection) {
        this(chunky, selection, PatternType.TURBO.equals(selection.pattern().getType()));
    }

    public GenerationTask(final Chunky chunky, final Selection selection, final boolean turboMode) {
        this.chunky = chunky;
        this.selection = selection;
        this.turboMode = turboMode;
        this.maxWorkingCount = turboMode ? resolveTurboMaxWorkingCount(chunky) : DEFAULT_MAX_WORKING_COUNT;
        this.chunkIterator = ChunkIteratorFactory.getChunkIterator(selection);
        this.shape = ShapeFactory.getShape(selection);
        this.progress = new Progress(selection.world().getName());
        this.worldState = chunky.getRegionCache().getWorld(selection.world().getName());
    }

    private static int resolveTurboMaxWorkingCount(final Chunky chunky) {
        final int configured = chunky.getConfig().getTurboMaxWorkingCount();
        if (configured > 0) {
            return configured;
        }
        return Math.max(512, Runtime.getRuntime().availableProcessors() * 128);
    }

    private synchronized void update(final int chunkX, final int chunkZ, final boolean loaded) {
        if (stopped) {
            return;
        }
        progress.chunkCount = finishedChunks.addAndGet(1);
        progress.percentComplete = 100f * progress.chunkCount / chunkIterator.total();
        final long currentTime = System.currentTimeMillis();
        final Pair<Long, AtomicLong> bin = updateSamples.peekLast();
        if (loaded) {
            worldState.setGenerated(chunkX, chunkZ);
            if (bin != null && currentTime - bin.left() < SAMPLE_SUB_INTERVAL) {
                bin.right().addAndGet(1);
            } else if (updateSamples.add(Pair.of(currentTime, new AtomicLong(1)))) {
                while (!updateSamples.isEmpty() && currentTime - updateSamples.peek().left() > SAMPLE_INTERVAL) {
                    updateSamples.poll();
                }
            }
        }
        final Pair<Long, AtomicLong> oldest = updateSamples.peek();
        final long oldestTime = oldest == null ? currentTime : oldest.left();
        final long chunksLeft = chunkIterator.total() - finishedChunks.get();
        final double timeDiff = (currentTime - oldestTime) / 1e3;
        if (chunksLeft > 0 && timeDiff < 1e-1) {
            return;
        }
        long sampleCount = 0;
        for (Pair<Long, AtomicLong> b : updateSamples) {
            sampleCount += b.right().get();
        }
        progress.rate = timeDiff > 0 ? sampleCount / timeDiff : 0;
        final long time;
        if (chunksLeft == 0) {
            time = (prevTime + (currentTime - startTime.get())) / 1000;
            progress.complete = true;
        } else {
            time = (long) (chunksLeft / progress.rate);
        }
        progress.hours = time / 3600;
        progress.minutes = (time - progress.hours * 3600) / 60;
        progress.seconds = time - progress.hours * 3600 - progress.minutes * 60;
        progress.chunkX = chunkX;
        progress.chunkZ = chunkZ;
        chunky.getEventBus().call(new GenerationProgressEvent(progress.world, progress.chunkCount, progress.complete, progress.percentComplete, progress.hours, progress.minutes, progress.seconds, progress.rate, progress.chunkX, progress.chunkZ));
        if (progress.complete) {
            progress.sendUpdate(chunky.getServer().getConsole());
            chunky.getEventBus().call(new GenerationTaskUpdateEvent(this));
            return;
        }
        final boolean silentMode = chunky.getConfig().isSilent() || turboMode;
        final int updateInterval = turboMode ? chunky.getConfig().getTurboUpdateInterval() : chunky.getConfig().getUpdateInterval();
        final boolean updateIntervalElapsed = ((currentTime - updateTime.get()) / 1e3) > updateInterval;
        if (updateIntervalElapsed) {
            if (!silentMode) {
                progress.sendUpdate(chunky.getServer().getConsole());
            }
            chunky.getEventBus().call(new GenerationTaskUpdateEvent(this));
            updateTime.set(currentTime);
        }
    }

    @Override
    public void run() {
        final String poolThreadName = Thread.currentThread().getName();
        Thread.currentThread().setName(String.format("Chunky-%s%s Thread", selection.world().getName(), turboMode ? "-Turbo" : ""));
        if (turboMode) {
            chunky.registerTurboTask();
        }
        try {
            if (!chunkIterator.process()) {
                stop(true);
            }
            if (turboMode) {
                runTurbo();
            } else {
                runDefault();
            }
            if (stopped) {
                chunky.getServer().getConsole().sendMessagePrefixed(TranslationKey.TASK_STOPPED, selection.world().getName());
            } else {
                cancelled = true;
            }
            chunky.getTaskLoader().saveTask(this);
            chunky.getGenerationTasks().remove(selection.world().getName());
            chunky.getEventBus().call(new GenerationTaskFinishEvent(this));
            chunky.getEventBus().call(new GenerationCompleteEvent(selection.world().getName()));
        } finally {
            if (turboMode) {
                chunky.unregisterTurboTask();
            }
            Thread.currentThread().setName(poolThreadName);
        }
    }

    private void runDefault() {
        final Semaphore working = new Semaphore(maxWorkingCount);
        final boolean forceLoadExistingChunks = chunky.getConfig().isForceLoadExistingChunks();
        startTime.set(System.currentTimeMillis());
        while (!stopped && chunkIterator.hasNext()) {
            final ChunkCoordinate chunk = chunkIterator.next();
            final int chunkCenterX = (chunk.x() << 4) + 8;
            final int chunkCenterZ = (chunk.z() << 4) + 8;
            if (!shape.isBounding(chunkCenterX, chunkCenterZ)) {
                update(chunk.x(), chunk.z(), false);
                continue;
            }
            if (!forceLoadExistingChunks && worldState.isGenerated(chunk.x(), chunk.z())) {
                update(chunk.x(), chunk.z(), false);
                continue;
            }
            try {
                working.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stop(cancelled);
                break;
            }
            final CompletableFuture<Boolean> isChunkGenerated = forceLoadExistingChunks ?
                    CompletableFuture.completedFuture(false) :
                    selection.world().isChunkGenerated(chunk.x(), chunk.z());
            isChunkGenerated
                    .thenCompose(generated -> {
                        if (Boolean.TRUE.equals(generated)) {
                            return CompletableFuture.completedFuture(null);
                        }
                        return selection.world().getChunkAtAsync(chunk.x(), chunk.z());
                    }).whenComplete((ignored, throwable) -> {
                        working.release();
                        update(chunk.x(), chunk.z(), true);
                    });
        }
    }

    private void runTurbo() {
        if (chunky.getServer().getTurboPlatform().isAvailable()) {
            runFoliaTurbo();
            return;
        }
        runTurboAsyncFallback();
    }

    private void runFoliaTurbo() {
        final boolean forceLoadExistingChunks = chunky.getConfig().isForceLoadExistingChunks();
        final boolean skipRegionCache = chunky.getConfig().isTurboSkipRegionCacheCheck();
        final boolean skipShapeCheck = chunky.getConfig().isTurboSkipShapeCheck();
        final AtomicInteger lastChunkX = new AtomicInteger();
        final AtomicInteger lastChunkZ = new AtomicInteger();
        final AtomicLong rateWindowStart = new AtomicLong(System.currentTimeMillis());
        final AtomicLong rateWindowCount = new AtomicLong();
        final AtomicBoolean reporterRunning = new AtomicBoolean(true);
        startTime.set(System.currentTimeMillis());
        final TurboRegionPlanner.PlanResult plan = TurboRegionPlanner.plan(
                chunkIterator,
                shape,
                selection.shape(),
                skipShapeCheck,
                skipRegionCache,
                forceLoadExistingChunks,
                worldState
        );
        finishedChunks.addAndGet(plan.skipped());
        final CountDownLatch finished = new CountDownLatch(1);
        final Thread progressReporter = new Thread(() -> {
            while (reporterRunning.get() && !stopped) {
                try {
                    Thread.sleep(chunky.getConfig().getTurboUpdateInterval() * 1000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (stopped) {
                    return;
                }
                publishTurboProgress(lastChunkX.get(), lastChunkZ.get(), rateWindowStart, rateWindowCount, false);
            }
        }, String.format("Chunky-%s-Turbo-Reporter", selection.world().getName()));
        progressReporter.setDaemon(true);
        progressReporter.start();
        try {
            chunky.getServer().getTurboPlatform().run(new TurboPlatform.TurboRunContext(
                    selection.world(),
                    plan.regionQueues(),
                    () -> stopped,
                    (chunkX, chunkZ) -> {
                        finishedChunks.incrementAndGet();
                        rateWindowCount.incrementAndGet();
                        lastChunkX.set(chunkX);
                        lastChunkZ.set(chunkZ);
                        if (!skipRegionCache) {
                            worldState.setGenerated(chunkX, chunkZ);
                        }
                    },
                    finished::countDown
            ));
            while (!finished.await(250, TimeUnit.MILLISECONDS)) {
                if (stopped) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stop(cancelled);
        } finally {
            reporterRunning.set(false);
            progressReporter.interrupt();
        }
        publishTurboProgress(lastChunkX.get(), lastChunkZ.get(), rateWindowStart, rateWindowCount, true);
    }

    private void runTurboAsyncFallback() {
        final AtomicInteger inFlight = new AtomicInteger();
        final Map<Long, AtomicInteger> regionInFlight = new ConcurrentHashMap<>();
        final ArrayDeque<ChunkCoordinate> deferred = new ArrayDeque<>();
        final AtomicBoolean reporterRunning = new AtomicBoolean(true);
        final int maxPerRegion = Math.max(1, chunky.getConfig().getTurboMaxPerRegionInFlight());
        final boolean forceLoadExistingChunks = chunky.getConfig().isForceLoadExistingChunks();
        final boolean skipChunkGeneratedCheck = chunky.getConfig().isTurboSkipChunkGeneratedCheck();
        final boolean skipRegionCache = chunky.getConfig().isTurboSkipRegionCacheCheck();
        final boolean skipShapeCheck = chunky.getConfig().isTurboSkipShapeCheck() && ShapeType.SQUARE.equals(selection.shape());
        final AtomicInteger lastChunkX = new AtomicInteger();
        final AtomicInteger lastChunkZ = new AtomicInteger();
        final AtomicLong rateWindowStart = new AtomicLong(System.currentTimeMillis());
        final AtomicLong rateWindowCount = new AtomicLong();
        startTime.set(System.currentTimeMillis());
        final Thread progressReporter = new Thread(() -> {
            while (reporterRunning.get() && !stopped) {
                try {
                    Thread.sleep(chunky.getConfig().getTurboUpdateInterval() * 1000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (stopped) {
                    return;
                }
                publishTurboProgress(lastChunkX.get(), lastChunkZ.get(), rateWindowStart, rateWindowCount, false);
            }
        }, String.format("Chunky-%s-Turbo-Reporter", selection.world().getName()));
        progressReporter.setDaemon(true);
        progressReporter.start();
        try {
            while (!stopped) {
                boolean submitted = false;
                while (inFlight.get() < maxWorkingCount) {
                    final ChunkCoordinate chunk = pollTurboChunk(deferred, regionInFlight, maxPerRegion);
                    if (chunk == null) {
                        break;
                    }
                    submitted = true;
                    final int chunkCenterX = (chunk.x() << 4) + 8;
                    final int chunkCenterZ = (chunk.z() << 4) + 8;
                    if (!skipShapeCheck && !shape.isBounding(chunkCenterX, chunkCenterZ)) {
                        finishedChunks.incrementAndGet();
                        continue;
                    }
                    if (!skipRegionCache && !forceLoadExistingChunks && worldState.isGenerated(chunk.x(), chunk.z())) {
                        finishedChunks.incrementAndGet();
                        continue;
                    }
                    final long regionKey = ChunkMath.pack(chunk.x() >> 5, chunk.z() >> 5);
                    inFlight.incrementAndGet();
                    regionInFlight.computeIfAbsent(regionKey, ignored -> new AtomicInteger()).incrementAndGet();
                    lastChunkX.set(chunk.x());
                    lastChunkZ.set(chunk.z());
                    final CompletableFuture<Void> chunkFuture;
                    if (skipChunkGeneratedCheck) {
                        chunkFuture = selection.world().getChunkAtAsync(chunk.x(), chunk.z());
                    } else {
                        final CompletableFuture<Boolean> isChunkGenerated = forceLoadExistingChunks ?
                                CompletableFuture.completedFuture(false) :
                                selection.world().isChunkGenerated(chunk.x(), chunk.z());
                        chunkFuture = isChunkGenerated.thenCompose(generated -> {
                            if (Boolean.TRUE.equals(generated)) {
                                return CompletableFuture.completedFuture(null);
                            }
                            return selection.world().getChunkAtAsync(chunk.x(), chunk.z());
                        });
                    }
                    chunkFuture.whenComplete((ignored, throwable) -> {
                        inFlight.decrementAndGet();
                        regionInFlight.computeIfPresent(regionKey, (key, count) -> {
                            count.decrementAndGet();
                            return count;
                        });
                        finishedChunks.incrementAndGet();
                        rateWindowCount.incrementAndGet();
                        if (!skipRegionCache) {
                            worldState.setGenerated(chunk.x(), chunk.z());
                        }
                    });
                }
                if (!chunkIterator.hasNext() && deferred.isEmpty() && inFlight.get() == 0) {
                    break;
                }
                if (!submitted) {
                    LockSupport.parkNanos(50_000L);
                }
            }
            while (inFlight.get() > 0 && !stopped) {
                LockSupport.parkNanos(1_000_000L);
            }
        } finally {
            reporterRunning.set(false);
            progressReporter.interrupt();
        }
        publishTurboProgress(lastChunkX.get(), lastChunkZ.get(), rateWindowStart, rateWindowCount, true);
    }

    private ChunkCoordinate pollTurboChunk(final ArrayDeque<ChunkCoordinate> deferred, final Map<Long, AtomicInteger> regionInFlight, final int maxPerRegion) {
        final int deferredSize = deferred.size();
        for (int i = 0; i < deferredSize; ++i) {
            final ChunkCoordinate candidate = deferred.poll();
            if (candidate == null) {
                break;
            }
            if (canScheduleTurboChunk(candidate, regionInFlight, maxPerRegion) || deferredSize > maxWorkingCount) {
                return candidate;
            }
            deferred.addLast(candidate);
        }
        while (chunkIterator.hasNext()) {
            final ChunkCoordinate candidate = chunkIterator.next();
            if (canScheduleTurboChunk(candidate, regionInFlight, maxPerRegion)) {
                return candidate;
            }
            deferred.addLast(candidate);
            if (deferred.size() > maxWorkingCount * 2) {
                return deferred.pollFirst();
            }
        }
        return deferred.isEmpty() ? null : deferred.pollFirst();
    }

    private boolean canScheduleTurboChunk(final ChunkCoordinate chunk, final Map<Long, AtomicInteger> regionInFlight, final int maxPerRegion) {
        final long regionKey = ChunkMath.pack(chunk.x() >> 5, chunk.z() >> 5);
        final AtomicInteger count = regionInFlight.get(regionKey);
        return count == null || count.get() < maxPerRegion;
    }

    private void publishTurboProgress(final int chunkX, final int chunkZ, final AtomicLong rateWindowStart, final AtomicLong rateWindowCount, final boolean complete) {
        synchronized (this) {
            if (stopped && !complete) {
                return;
            }
            progress.chunkCount = finishedChunks.get();
            progress.percentComplete = 100f * progress.chunkCount / chunkIterator.total();
            final long currentTime = System.currentTimeMillis();
            final long windowElapsed = Math.max(1L, currentTime - rateWindowStart.get());
            progress.rate = rateWindowCount.get() * 1000d / windowElapsed;
            if (complete || progress.chunkCount >= chunkIterator.total()) {
                progress.complete = true;
                final long elapsed = (prevTime + (currentTime - startTime.get())) / 1000;
                progress.hours = elapsed / 3600;
                progress.minutes = (elapsed - progress.hours * 3600) / 60;
                progress.seconds = elapsed - progress.hours * 3600 - progress.minutes * 60;
            } else {
                final long chunksLeft = chunkIterator.total() - progress.chunkCount;
                final long eta = progress.rate > 0 ? (long) (chunksLeft / progress.rate) : 0;
                progress.hours = eta / 3600;
                progress.minutes = (eta - progress.hours * 3600) / 60;
                progress.seconds = eta - progress.hours * 3600 - progress.minutes * 60;
            }
            progress.chunkX = chunkX;
            progress.chunkZ = chunkZ;
            chunky.getEventBus().call(new GenerationProgressEvent(progress.world, progress.chunkCount, progress.complete, progress.percentComplete, progress.hours, progress.minutes, progress.seconds, progress.rate, progress.chunkX, progress.chunkZ));
            if (progress.complete) {
                progress.sendUpdate(chunky.getServer().getConsole());
                chunky.getEventBus().call(new GenerationTaskUpdateEvent(this));
                return;
            }
            if (!chunky.getConfig().isSilent()) {
                progress.sendUpdate(chunky.getServer().getConsole());
            }
            chunky.getEventBus().call(new GenerationTaskUpdateEvent(this));
            rateWindowStart.set(currentTime);
            rateWindowCount.set(0);
        }
    }

    public void stop(final boolean cancelled) {
        this.stopped = true;
        this.cancelled = cancelled;
    }

    public Chunky getChunky() {
        return chunky;
    }

    public Selection getSelection() {
        return selection;
    }

    public long getCount() {
        return finishedChunks.get();
    }

    public ChunkIterator getChunkIterator() {
        return chunkIterator;
    }

    public Shape getShape() {
        return shape;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public boolean isTurboMode() {
        return turboMode;
    }

    public long getTotalTime() {
        return prevTime + (startTime.get() > 0 ? System.currentTimeMillis() - startTime.get() : 0);
    }

    public Progress getProgress() {
        return progress;
    }

    @SuppressWarnings("unused")
    public static final class Progress {
        private final String world;
        private long chunkCount;
        private boolean complete;
        private float percentComplete;
        private long hours, minutes, seconds;
        private double rate;
        private int chunkX, chunkZ;

        private Progress(final String world) {
            this.world = world;
        }

        public String getWorld() {
            return world;
        }

        public long getChunkCount() {
            return chunkCount;
        }

        public boolean isComplete() {
            return complete;
        }

        public float getPercentComplete() {
            return percentComplete;
        }

        public long getHours() {
            return hours;
        }

        public long getMinutes() {
            return minutes;
        }

        public long getSeconds() {
            return seconds;
        }

        public double getRate() {
            return rate;
        }

        public int getChunkX() {
            return chunkX;
        }

        public int getChunkZ() {
            return chunkZ;
        }

        public void sendUpdate(final Sender sender) {
            if (complete) {
                sender.sendMessagePrefixed(TranslationKey.TASK_DONE, world, chunkCount, String.format("%.2f", percentComplete), String.format("%01d", hours), String.format("%02d", minutes), String.format("%02d", seconds));
            } else {
                sender.sendMessagePrefixed(TranslationKey.TASK_UPDATE, world, chunkCount, String.format("%.2f", percentComplete), String.format("%01d", hours), String.format("%02d", minutes), String.format("%02d", seconds), String.format("%.1f", rate), chunkX, chunkZ);
            }
        }
    }
}
