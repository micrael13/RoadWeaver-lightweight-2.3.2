package net.shiroha233.roadweaver.generation;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.worldgen.PathFeatureConfig;
import net.shiroha233.roadweaver.planning.pipeline.Road;
import net.shiroha233.roadweaver.persistence.ConnectionListUpdater;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.terrain.coarse.CoarseTerrainTileCache;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.postprocess.RoadSnapService;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/**
 * 道路生成调度器，管理 Path 队列的 tick 驱动异步生成
 */
public final class RoadGenerationService {
    private RoadGenerationService() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final ConcurrentLinkedQueue<StructureConnection> QUEUE = new ConcurrentLinkedQueue<>();
    private static final ConcurrentHashMap<PlannedPathKey, Boolean> PROCESSED = new ConcurrentHashMap<>();
    private static final AtomicInteger RUNNING_COUNT = new AtomicInteger();
    private static final Set<Future<?>> ALL_RUNNING = ConcurrentHashMap.newKeySet();
    private static final CachedPlayerList PLAYER_LIST_CACHE = new CachedPlayerList();
    private static final int PLAYER_LIST_REFRESH_TICKS = 5;
    private static long CURRENT_TICK = 0L;

    public static long currentTick() {
        return CURRENT_TICK;
    }

    private static final ResourceLocation ROAD_CF_ID = ResourceLocation.fromNamespaceAndPath("roadweaver", "road_feature");

    public static void onServerStarted() {
        ALL_RUNNING.clear();
        QUEUE.clear();
        PROCESSED.clear();
        RUNNING_COUNT.set(0);
        CURRENT_TICK = 0L;
        PLAYER_LIST_CACHE.clear();
        PlannedPathCache.clearAll();
        CoarseTerrainTileCache.clearAll();
    }

    public static void onServerStopping() {
        ALL_RUNNING.forEach(f -> f.cancel(true));
        ALL_RUNNING.clear();
        QUEUE.clear();
        PROCESSED.clear();
        RUNNING_COUNT.set(0);
        PLAYER_LIST_CACHE.clear();
        RoadPlanningService.resetAll();
        PlannedPathCache.clearAll();
        CoarseTerrainTileCache.clearAll();
        IdleRoadGenerationService.onServerStopping();
    }


    public static void tick(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        CURRENT_TICK++;
        refreshQueue(level);
        ALL_RUNNING.removeIf(f -> f == null || f.isDone() || f.isCancelled());

        ConcurrentLinkedQueue<StructureConnection> q = QUEUE;
        if (q.isEmpty()) return;

        int limit = Math.max(1, ConfigService.get().performance().maxConcurrentGenerations());
        AtomicInteger cnt = RUNNING_COUNT;

        List<ServerPlayer> players = getCachedPlayers(level);
        if (players == null) return;

        while (cnt.get() < limit) {
            if (q.isEmpty()) break;

            StructureConnection conn = pollNearest(q, players);
            if (conn == null) continue;

            if (updateConnectionStatus(level, conn, ConnectionStatus.GENERATING,
                    ConnectionStatus.PLANNED, ConnectionStatus.GENERATING) == null) {
                removeProcessed(level, conn);
                continue;
            }

            final StructureConnection task = conn;
            cnt.incrementAndGet();
            long epoch = ThreadPoolManager.currentEpoch();

            try {
                Future<?> fut = ThreadPoolManager.submit(ThreadPoolManager.TaskRole.GENERATION, () -> {
                    try {
                        if (Thread.currentThread().isInterrupted() || !ThreadPoolManager.isEpoch(epoch)) return;
                        safeGenerate(level, task, epoch);
                    } finally {
                        if (ThreadPoolManager.isEpoch(epoch)) cnt.decrementAndGet();
                    }
                });
                ALL_RUNNING.add(fut);
                if (!ThreadPoolManager.isEpoch(epoch)) fut.cancel(true);
            } catch (RejectedExecutionException submissionFailure) {
                if (ThreadPoolManager.isEpoch(epoch)) {
                    cnt.decrementAndGet();
                    try {
                        updateConnectionStatus(level, task, ConnectionStatus.PLANNED, ConnectionStatus.GENERATING);
                    } finally {
                        removeProcessed(level, task);
                    }
                }
                LOGGER.warn("道路生成任务提交失败: {} -> {}", task.from(), task.to(), submissionFailure);
                break;
            }
        }
    }


    /** 本线程的 generateTask 是否因为世界正在关闭（采样器已关闭）而中止；这种失败不应记为 FAILED。 */
    private static final ThreadLocal<Boolean> SHUTDOWN_ABORT = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** 读取并清除“因世界关闭而中止”标记（调用 generateTask 的同一线程上）。 */
    public static boolean consumeShutdownAbort() {
        boolean aborted = SHUTDOWN_ABORT.get();
        SHUTDOWN_ABORT.remove();
        return aborted;
    }

    private static boolean causedByClosedSampler(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (t instanceof IllegalStateException && message != null && message.contains("sampler is closed")) {
                return true;
            }
            if (t.getCause() == t) break;
        }
        return false;
    }

    public static boolean generateTask(ServerLevel level, StructureConnection conn) {
        if (level == null || conn == null || !Level.OVERWORLD.equals(level.dimension())) return false;
        try {
            if (Thread.currentThread().isInterrupted()) return false;

            var reg = level.registryAccess()
                    .registryOrThrow(net.minecraft.core.registries.Registries.CONFIGURED_FEATURE);
            ConfiguredFeature<?, ?> cf = reg.get(ROAD_CF_ID);
            PathFeatureConfig cfg = (cf != null && cf.config() instanceof PathFeatureConfig rfc) ? rfc : new PathFeatureConfig();

            if (Thread.currentThread().isInterrupted()) return false;
            ModConfig modCfg = ConfigService.get();
            if (!modCfg.roadAppearance().roadsEnabled()) {
                PlannedPathCache.discard(level, conn);
                return true;
            }

            RoadGenerationConfig genCfg = modCfg.resolvedRoadGeneration();
            RoadData generated = new Road(level, conn, cfg, genCfg)
                    .generateRoad(modCfg.pathfindingCost().aStarMaxSteps());
            return generated != null;
        } catch (Throwable t) {
            if (causedByClosedSampler(t)) {
                SHUTDOWN_ABORT.set(Boolean.TRUE);
                LOGGER.info("道路生成因世界关闭而中止，下次启动继续: {} -> {}", conn.from(), conn.to());
                return false;
            }
            LOGGER.warn("道路生成失败: {} -> {}", conn.from(), conn.to(), t);
            return false;
        }
    }


    private static void safeGenerate(ServerLevel level, StructureConnection conn, long epoch) {
        try {
            if (Thread.currentThread().isInterrupted()) return;
            if (!ThreadPoolManager.isEpoch(epoch)) return;

            SHUTDOWN_ABORT.set(Boolean.FALSE);
            boolean ok = generateTask(level, conn);
            boolean abortedByShutdown = consumeShutdownAbort();
            if (!ThreadPoolManager.isEpoch(epoch)) return;
            ConnectionStatus st = ok ? ConnectionStatus.COMPLETED
                    : (abortedByShutdown || Thread.currentThread().isInterrupted() || serverStopping(level))
                    ? ConnectionStatus.PLANNED : ConnectionStatus.FAILED;

            StructureConnection updated = updateConnectionStatus(level, conn, st, ConnectionStatus.GENERATING);
            removeProcessed(level, conn);
            if (updated != null && st == ConnectionStatus.COMPLETED) {
                RoadSnapService.snapAroundConnectionAsync(level, conn.from(), conn.to());
            }
        } catch (Throwable t) {
            LOGGER.warn("道路生成状态回写失败: {} -> {}", conn.from(), conn.to(), t);
            executeOnMainThread(level, epoch, () -> {
                try {
                    updateConnectionStatus(level, conn, ConnectionStatus.FAILED, ConnectionStatus.GENERATING);
                } finally {
                    removeProcessed(level, conn);
                }
            });
        }
    }

    private static void executeOnMainThread(ServerLevel level, long epoch, Runnable action) {
        var server = level.getServer();
        if (server != null) {
            server.execute(() -> {
                if (!ThreadPoolManager.isEpoch(epoch)) return;
                action.run();
            });
        } else {
            if (!ThreadPoolManager.isEpoch(epoch)) return;
            action.run();
        }
    }


    private static StructureConnection updateConnectionStatus(ServerLevel level, StructureConnection conn,
                                                               ConnectionStatus status, ConnectionStatus... allowedFrom) {
        StructureConnection updated = ConnectionListUpdater.transition(level, conn, status, allowedFrom);
        if (updated != null) {
            MapPatchService.publishConnection(level, updated);
            if (status == ConnectionStatus.COMPLETED) {
                MapPatchService.publishRoadForConnectionAsync(level, updated);
            }
        }
        return updated;
    }

    private static void removeProcessed(ServerLevel level, StructureConnection conn) {
        PROCESSED.remove(PlannedPathKey.of(conn));
    }


    private static void refreshQueue(ServerLevel level) {
        WorldDataProvider provider = WorldDataProvider.getInstance();
        List<StructureConnection> list = provider.getStructureConnections(level);
        if (list == null) return;

        ConcurrentLinkedQueue<StructureConnection> q = QUEUE;
        ConcurrentHashMap<PlannedPathKey, Boolean> proc = PROCESSED;

        boolean idleEnabled = ConfigService.get().performance().idleGenerationEnabled();

        for (StructureConnection c : list) {
            ConnectionStatus status = c.status();
            if (status != ConnectionStatus.PLANNED && status != ConnectionStatus.GENERATING) continue;
            PlannedPathKey key = PlannedPathKey.of(c);
            if (status == ConnectionStatus.PLANNED
                    && IdleRoadGenerationService.shouldReserveForIdleCached(c, key, idleEnabled)) {
                continue;
            }
            if (status == ConnectionStatus.GENERATING
                    && IdleRoadGenerationService.isManagedByIdleCached(c, key, idleEnabled)) {
                continue;
            }
            if (proc.putIfAbsent(key, Boolean.TRUE) == null) {
                q.add(c);
            }
        }
    }


    private static StructureConnection pollNearest(ConcurrentLinkedQueue<StructureConnection> q, List<ServerPlayer> players) {
        if (q.isEmpty()) return null;
        if (players == null || players.isEmpty()) return q.poll();

        StructureConnection best = null;
        long bestDist = Long.MAX_VALUE;
        for (StructureConnection e : q) {
            long d = playerDistance2(e, players);
            if (d < bestDist) {
                bestDist = d;
                best = e;
            }
        }
        if (best != null && q.remove(best)) return best;
        return q.poll();
    }

    private static long playerDistance2(StructureConnection c, List<ServerPlayer> players) {
        if (players == null || players.isEmpty()) return Long.MAX_VALUE;
        long best = Long.MAX_VALUE;
        int mx = (c.from().getX() + c.to().getX()) >> 1;
        int mz = (c.from().getZ() + c.to().getZ()) >> 1;
        BlockPos mid = new BlockPos(mx, 0, mz);
        for (ServerPlayer p : players) {
            BlockPos pb = p.blockPosition();
            best = Math.min(best, dist2XZ(pb, c.from()));
            best = Math.min(best, dist2XZ(pb, c.to()));
            best = Math.min(best, dist2XZ(pb, mid));
        }
        return best;
    }

    private static long dist2XZ(BlockPos a, BlockPos b) {
        long dx = (long) a.getX() - b.getX();
        long dz = (long) a.getZ() - b.getZ();
        return dx * dx + dz * dz;
    }

    private static List<ServerPlayer> getCachedPlayers(ServerLevel level) {
        CachedPlayerList cache = PLAYER_LIST_CACHE;
        if (CURRENT_TICK - cache.lastTick >= PLAYER_LIST_REFRESH_TICKS || cache.players == null) {
            List<ServerPlayer> fresh = new ArrayList<>();
            var server = level.getServer();
            if (server == null) return null;
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                if (p != null && p.serverLevel() == level) fresh.add(p);
            }
            cache.players = fresh;
            cache.lastTick = CURRENT_TICK;
        }
        return cache.players;
    }

    private static final class CachedPlayerList {
        long lastTick = Long.MIN_VALUE;
        List<ServerPlayer> players = null;

        void clear() {
            lastTick = Long.MIN_VALUE;
            players = null;
        }
    }

    /** 服务器正在关闭时，生成中断是正常现象：连接应保持 PLANNED，下次启动继续，而不是被标成 FAILED（FAILED 永不重试）。 */
    private static boolean serverStopping(ServerLevel level) {
        var server = level.getServer();
        return server == null || !server.isRunning();
    }
}
