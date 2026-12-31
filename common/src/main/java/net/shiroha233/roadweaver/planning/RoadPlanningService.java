package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.persistence.ConnectionListUpdater;
import net.shiroha233.roadweaver.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.map.tile.core.MapTileCoord;
import net.shiroha233.roadweaver.map.tile.core.MapTileLayer;
import net.shiroha233.roadweaver.map.tile.core.MapTileRect;
import net.shiroha233.roadweaver.map.tile.core.MapTileScheme;
import net.shiroha233.roadweaver.map.tile.storage.ServerMapTileStorage;
import net.shiroha233.roadweaver.map.tile.storage.AccurateTerrainMapFingerprintGuard;
import net.shiroha233.roadweaver.map.tile.backfill.AccurateTerrainTileBackfillService;
import net.shiroha233.roadweaver.map.tile.writer.CoarseTerrainPngWriter;
import net.shiroha233.roadweaver.terrain.coarse.CoarseTerrainRegion;
import net.shiroha233.roadweaver.terrain.coarse.CoarseTerrainRegionSampler;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.path.RawPathDebugService;
import net.shiroha233.roadweaver.planning.pipeline.RoadTerrainPlanningPipeline;
import net.shiroha233.roadweaver.planning.pipeline.RoadTerrainPlanningPort;
import net.shiroha233.roadweaver.planning.pipeline.AutomaticPlanningSamplingActivities;
import net.shiroha233.roadweaver.planning.pipeline.AutomaticPlanningSamplingBounds;
import net.shiroha233.roadweaver.planning.pipeline.TerrainSamplingSessions;
import net.shiroha233.roadweaver.network.platform.ServerMapPlanningActivityBridge;
import net.shiroha233.roadweaver.core.metrics.WorldgenPerf;
import net.shiroha233.roadweaver.terrain.coarse.CoarseTerrainTileCache;
import net.shiroha233.roadweaver.runtime.InitialPlanGate;
import net.shiroha233.roadweaver.runtime.LowMemoryMode;
import net.shiroha233.roadweaver.runtime.MemoryPressure;
import net.shiroha233.roadweaver.runtime.ServerLoadMonitor;
import net.shiroha233.roadweaver.worldgen.road.RoadRetrofitService;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.map.StructureIndexService;
import net.shiroha233.roadweaver.runtime.ComputeService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.shiroha233.roadweaver.util.PlanningUtils;

/**
 * 道路规划服务
 */
public final class RoadPlanningService {
    private RoadPlanningService() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final Set<TerrainRepairKey> TERRAIN_REPAIR_TILES = ConcurrentHashMap.newKeySet();
    private static final Set<Long> ROAD_BACKFILL_PLAN_TILES = ConcurrentHashMap.newKeySet();
    private static final Set<Long> PLANNING_TILES = ConcurrentHashMap.newKeySet();
    /** 度量：相邻动态规划轮次的重叠比例（不影响结果）。 */
    private static final PlanCoverageTracker COVERAGE = new PlanCoverageTracker();
    /** 本次会话中已确认“已规划、无需回填、地图瓦片已处理”的 tile，避免每秒重复查询磁盘分片。 */
    private static final Set<Long> SETTLED_TILES = ConcurrentHashMap.newKeySet();
    /** 地图瓦片回填（仅服务于游戏内地图）在共享池积压高于该值时推迟。 */
    private static final int MAP_BACKFILL_BACKLOG_LIMIT = 16;
    private static final RoadTerrainPlanningPipeline TERRAIN_PLANNING = new RoadTerrainPlanningPipeline();

    private static void prunePlannedIfTooLarge(Level level) {
        WorldDataProvider.getInstance()
                .prunePlannedTilesIfTooLarge((ServerLevel) level, RoadConstants.MAX_PLANNED_KEYS);
    }

    public static void initialPlan(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        ServerMapTileStorage.migrateLegacyTerrainTiles(level);
        AccurateTerrainMapFingerprintGuard.ensure(level);
        InitialGenerationProgressTracker.enterStage(InitialGenerationStage.PLANNING, "discovering_structures");
        ModConfig cfg = ConfigService.get();
        BlockPos spawn = level.getSharedSpawnPos();
        int cx = spawn.getX() >> 4;
        int cz = spawn.getZ() >> 4;
        int radiusChunks = adaptiveInitialRadius(level, cx, cz,
                Math.max(1, cfg.planning().initialPlanRadiusChunks()));
        int minX = (cx - radiusChunks) * 16;
        int maxX = (cx + radiusChunks) * 16;
        int minZ = (cz - radiusChunks) * 16;
        int maxZ = (cz + radiusChunks) * 16;
        planRect(level, minX, minZ, maxX, maxZ);
    }

    /** 自适应初始半径：结构数不足时才逐级放宽，结构充足的世界保持原有速度。 */
    private static final boolean ADAPTIVE_INITIAL = !"false".equalsIgnoreCase(
            System.getProperty("roadweaver.adaptiveInitial", "true"));
    /** 至少需要的可连接结构数（出生木屋 + 2 个村庄 = 3）。 */
    private static final int ADAPTIVE_MIN_STRUCTURES = 3;
    private static final int ADAPTIVE_MAX_RADIUS_CHUNKS_HARD = 128;
    /** 动态规划开启时，远处的村庄交给后台动态规划，创建世界时最多只放宽到该半径（区块）。 */
    private static final int ADAPTIVE_MAX_RADIUS_CHUNKS_WITH_DYNAMIC = Integer.getInteger("roadweaver.adaptiveMaxRadius", 96);

    /** 低内存模式的规划半径上限（区块）：更远的村庄交给之后的动态规划。 */
    private static final int LOW_MEMORY_INITIAL_RADIUS_CHUNKS = 64;
    private static final int LOW_MEMORY_DYNAMIC_RADIUS_CHUNKS = 48;

    static {
        // 内存紧张或后台线程 OOM 时释放可重建的缓存（磁盘上有持久化副本，之后按需重新加载）
        MemoryPressure.addReliever(() -> {
            CoarseTerrainTileCache.clearAll();
            PlannedPathCache.clearAll();
        });
    }

    private static int adaptiveInitialRadius(ServerLevel level, int cx, int cz, int baseRadius) {
        baseRadius = LowMemoryMode.capRadius(baseRadius, LOW_MEMORY_INITIAL_RADIUS_CHUNKS);
        int maxRadius = LowMemoryMode.capRadius(Math.min(ADAPTIVE_MAX_RADIUS_CHUNKS_HARD,
                ConfigService.get().planning().dynamicPlanEnabled()
                        ? ADAPTIVE_MAX_RADIUS_CHUNKS_WITH_DYNAMIC : ADAPTIVE_MAX_RADIUS_CHUNKS_HARD),
                LOW_MEMORY_INITIAL_RADIUS_CHUNKS);
        if (!ADAPTIVE_INITIAL || baseRadius >= maxRadius) return baseRadius;
        int radius = baseRadius;
        int[] steps = {baseRadius * 3 / 2, maxRadius};
        for (int i = 0; ; i++) {
            try {
                int count = countStructuresInRadius(level, cx, cz, radius);
                if (count >= ADAPTIVE_MIN_STRUCTURES) {
                    if (radius != baseRadius) {
                        LOGGER.info("初始规划半径自适应放宽: {} -> {} 区块（范围内 {} 个结构）",
                                baseRadius, radius, count);
                    }
                    return radius;
                }
            } catch (RuntimeException e) {
                LOGGER.warn("自适应初始半径探测失败，沿用 {} 区块", radius, e);
                return radius;
            }
            if (i >= steps.length) break;
            int next = Math.min(maxRadius, Math.max(radius + 1, steps[i]));
            if (next <= radius) break;
            radius = next;
        }
        LOGGER.info("初始规划半径已放宽至上限 {} 区块，范围内结构仍不足 {} 个", radius, ADAPTIVE_MIN_STRUCTURES);
        return radius;
    }

    private static int countStructuresInRadius(ServerLevel level, int cx, int cz, int radiusChunks) {
        int minX = (cx - radiusChunks) * 16;
        int maxX = (cx + radiusChunks) * 16;
        int minZ = (cz - radiusChunks) * 16;
        int maxZ = (cz + radiusChunks) * 16;
        StructureIndexService.predictAndVerifyInRect(level, minX, minZ, maxX, maxZ);
        List<StructureInfo> found = StructureFileStorage.queryRect(level, minX, minZ, maxX, maxZ);
        return found == null ? 0 : found.size();
    }

    /** 共享池积压超过该值时暂停提交新的规划任务，形成提交端背压。 */
    private static final int SHARED_BACKLOG_LIMIT = 256;

    /** 服务器 tick 间隔（毫秒，指数平滑）超过该值视为繁忙，暂停启动新的动态规划。 */
    private static final double SERVER_BUSY_TICK_MS = 80.0;
    private static volatile double recentTickIntervalMs = 0.0;

    /** 由平台层每个 tick 调用，记录平滑后的 tick 间隔。 */
    public static void reportTickInterval(double intervalMs) {
        recentTickIntervalMs = recentTickIntervalMs * 0.9 + intervalMs * 0.1;
        ServerLoadMonitor.report(intervalMs);
    }

    /** -Droadweaver.pruneRedundant=false 关闭冗余连接过滤（恢复原始行为）。 */
    private static final boolean PRUNE_REDUNDANT =
            !"false".equalsIgnoreCase(System.getProperty("roadweaver.pruneRedundant"));

    /** 玩家运动状态：{上次 x, 上次 z, 平滑位移 x, 平滑位移 z}。 */
    private static final ConcurrentHashMap<java.util.UUID, double[]> PLAYER_MOTION = new ConcurrentHashMap<>();
    /** 沿玩家前进方向提前规划的距离（方块）。 */
    private static final double LOOKAHEAD_BLOCKS = 512.0;
    /** 每次检查（约 1 秒）平滑位移低于该值视为静止，不做前瞻。 */
    private static final double LOOKAHEAD_MIN_STEP_BLOCKS = 4.0;

    /** 更新玩家运动状态并返回前进方向上的前瞻区块坐标；静止或传送后返回 null。 */
    private static int[] lookaheadChunk(ServerPlayer player) {
        double x = player.getX();
        double z = player.getZ();
        double[] st = PLAYER_MOTION.computeIfAbsent(player.getUUID(), k -> new double[] {x, z, 0.0, 0.0});
        double dx = x - st[0];
        double dz = z - st[1];
        st[0] = x;
        st[1] = z;
        if (Math.hypot(dx, dz) > 256.0) {
            st[2] = 0.0;
            st[3] = 0.0;
            return null;
        }
        st[2] = st[2] * 0.6 + dx * 0.4;
        st[3] = st[3] * 0.6 + dz * 0.4;
        double speed = Math.hypot(st[2], st[3]);
        if (speed < LOOKAHEAD_MIN_STEP_BLOCKS) return null;
        double ux = st[2] / speed;
        double uz = st[3] / speed;
        return new int[] {
                (int) Math.floor((x + ux * LOOKAHEAD_BLOCKS) / 16.0),
                (int) Math.floor((z + uz * LOOKAHEAD_BLOCKS) / 16.0)
        };
    }

    public static void planAroundPlayer(ServerPlayer player) {
        if (player == null) return;
        ServerLevel level = player.serverLevel();
        if (!Level.OVERWORLD.equals(level.dimension())) return;
        ModConfig cfg = ConfigService.get();
        if (!cfg.planning().dynamicPlanEnabled()) return;
        // 后台初始规划进行中：等它结束，避免规划出重复连接
        if (InitialPlanGate.isRunning()) return;
        int[] ahead = lookaheadChunk(player);
        if (ThreadPoolManager.sharedBacklog() > SHARED_BACKLOG_LIMIT) {
            WorldgenPerf.count(WorldgenPerf.Counter.DYN_SKIP_BACKLOG);
            return;
        }
        // 节流：同一时间最多规划一个 tile；服务器 tick 落后时先让路给区块生成。
        if (!PLANNING_TILES.isEmpty() || FRONTIER_RUNNING.get()) return;
        if (recentTickIntervalMs > SERVER_BUSY_TICK_MS) {
            WorldgenPerf.count(WorldgenPerf.Counter.DYN_SKIP_BUSY);
            return;
        }
        // 内存紧张时暂停预取式动态规划（玩家走到时仍由区块生成路径按需处理）
        if (MemoryPressure.isHigh()) {
            WorldgenPerf.count(WorldgenPerf.Counter.DYN_SKIP_MEMORY);
            MemoryPressure.relieve(false);
            return;
        }
        // 占空比：一轮耗时 T 之后至少等待 T*(1/duty-1)（上限 30 秒），限制后台 CPU 占用。
        if (nextRoundAllowedNanos != 0L && System.nanoTime() - nextRoundAllowedNanos < 0L) {
            WorldgenPerf.count(WorldgenPerf.Counter.DYN_SKIP_DUTY);
            return;
        }
        // 孤立结构（只有一条路的“死胡同”）优先向外扩大搜索范围
        if (startFrontierRound(level)) return;
        int radiusChunks = LowMemoryMode.capRadius(
                Math.max(1, cfg.planning().dynamicPlanRadiusChunks()), LOW_MEMORY_DYNAMIC_RADIUS_CHUNKS);
        int stride = Math.max(1, cfg.planning().dynamicPlanStrideChunks());
        int tile = Math.max(RoadConstants.PLAN_TILE_MIN, Math.min(RoadConstants.PLAN_TILE_MAX, stride));
        // 先规划前进方向上的 tile（提前量），已规划完则回到玩家脚下的 tile。
        if (ahead != null && planAroundChunk(level, cfg, ahead[0], ahead[1], radiusChunks, tile)) return;
        planAroundChunk(level, cfg, player.chunkPosition().x, player.chunkPosition().z, radiusChunks, tile);
    }

    /** 返回 true 表示已启动规划（或被他人占用），调用方不应再尝试其他 tile。 */
    private static boolean planAroundChunk(ServerLevel level, ModConfig cfg, int pcx, int pcz,
                                           int radiusChunks, int tile) {
        int kx = floorDiv(pcx, tile);
        int kz = floorDiv(pcz, tile);
        long key = (((long) kx) << 32) ^ (kz & 0xffffffffL);
        if (SETTLED_TILES.contains(key)) return false;
        int minX = (pcx - radiusChunks) * 16;
        int maxX = (pcx + radiusChunks) * 16;
        int minZ = (pcz - radiusChunks) * 16;
        int maxZ = (pcz + radiusChunks) * 16;
        WorldDataProvider provider0 = WorldDataProvider.getInstance();
        boolean alreadyPlanned = provider0.isPlannedTile(level, key);
        boolean hasExistingRoads = RoadShardStorage.hasRoadInRect(level, minX, minZ, maxX, maxZ);
        boolean backfillPlan = hasExistingRoads && markRoadBackfillPlanTile(level, key);
        boolean shouldPlan = !alreadyPlanned || backfillPlan;
        if (!shouldPlan) {
            if (ensureTerrainMapTilesAsync(level, key, minX, minZ, maxX, maxZ)) {
                SETTLED_TILES.add(key);
            }
            return false;
        }
        if (!markPlanningTile(level, key)) {
            if (backfillPlan) unmarkRoadBackfillPlanTile(level, key);
            return true;
        }
        AutomaticPlanningSamplingActivities.Activity samplingActivity = null;
        try {
            samplingActivity = beginDynamicPlanningSampling(level, minX, minZ, maxX, maxZ,
                    cfg.planning().terrainSamplingMode());
            AutomaticPlanningSamplingActivities.Activity activity = samplingActivity;
            long epoch = ThreadPoolManager.currentEpoch();
            long roundStart = System.nanoTime();
            long perfStart = WorldgenPerf.start();
            WorldgenPerf.count(WorldgenPerf.Counter.DYN_PLAN_STARTED);
            COVERAGE.record(minX, minZ, maxX, maxZ);
            planRectAsync(level, minX, minZ, maxX, maxZ).whenComplete((ignored, error) -> {
                try {
                    WorldgenPerf.stop(WorldgenPerf.Timer.DYN_PLAN_ROUND, perfStart);
                    scheduleNextRound(System.nanoTime() - roundStart);
                    if (error != null || !ThreadPoolManager.isEpoch(epoch)) {
                        if (backfillPlan) unmarkRoadBackfillPlanTile(level, key);
                        if (error != null && !(error instanceof CancellationException)
                                && !(error.getCause() instanceof CancellationException)) {
                            LOGGER.warn("动态规划 tile 失败，保留重试机会 dimension={} tile=[{},{}]", level.dimension().location(), kx, kz, error);
                        }
                        return;
                    }
                    if (hasExistingRoads) {
                        ensureTerrainMapTilesAsync(level, key, minX, minZ, maxX, maxZ);
                    }
                    markPlannedTile(level, key, pcx, pcz);
                    prunePlannedIfTooLarge(level);
                } finally {
                    unmarkPlanningTile(level, key);
                    finishDynamicPlanningSampling(level, activity);
                }
            });
        } catch (RuntimeException submissionFailure) {
            unmarkPlanningTile(level, key);
            if (backfillPlan) {
                unmarkRoadBackfillPlanTile(level, key);
            }
            finishDynamicPlanningSampling(level, samplingActivity);
            throw submissionFailure;
        }
        return true;
    }

    /** 动态规划占空比（0 = 关闭）。可用 -Droadweaver.dynDuty 调整。 */
    private static final double DYN_DUTY = parseDuty(System.getProperty("roadweaver.dynDuty", "0.35"));
    private static final long DYN_MAX_WAIT_NANOS = 30_000_000_000L;
    private static volatile long nextRoundAllowedNanos = 0L;

    private static double parseDuty(String raw) {
        try {
            double d = Double.parseDouble(raw);
            return d <= 0.0 || d >= 1.0 ? 0.0 : d;
        } catch (NumberFormatException e) {
            return 0.35;
        }
    }

    private static void scheduleNextRound(long roundNanos) {
        if (DYN_DUTY <= 0.0) return;
        long wait = (long) (roundNanos * (1.0 / DYN_DUTY - 1.0));
        nextRoundAllowedNanos = System.nanoTime() + Math.min(DYN_MAX_WAIT_NANOS, Math.max(0L, wait));
    }

    // ---- 前沿扩展：道路连到的结构若仍是“死胡同”，以它为中心用更大的半径再搜一次 ----
    /**
     * 前沿搜索距离（方块）：在死胡同周围这个范围内只找最近的 1 个未连接结构并连上。
     * 0 = 关闭。可用 -Droadweaver.frontierRadiusBlocks 调整。
     * 只预测（便宜），不整片采样地形；采样只覆盖死胡同与目标之间的走廊。
     */
    private static final int FRONTIER_RADIUS_BLOCKS = Integer.getInteger("roadweaver.frontierRadiusBlocks", 4096);
    /** 前沿轮次自己的规划矩形半径；远处目标由孤儿逻辑把矩形扩过去。 */
    private static final int FRONTIER_RECT_BLOCKS = 512;
    /** 只扩展距离任一玩家不超过该值的死胡同；超出的不会被标记完成，玩家走近后再扩展。 */
    private static final int FRONTIER_PLAYER_RANGE_BLOCKS = 3000;
    /** 每次运行最多的前沿轮数。 */
    private static final int FRONTIER_MAX_ROUNDS = 24;
    private static final int LOW_MEMORY_FRONTIER_RADIUS_CHUNKS = 192;
    private static final Set<Long> FRONTIER_DONE = ConcurrentHashMap.newKeySet();
    private static final AtomicBoolean FRONTIER_RUNNING = new AtomicBoolean(false);
    private static final AtomicInteger FRONTIER_ROUNDS = new AtomicInteger();

    /**
     * 找出只有一条（未失败）连接的结构，取离玩家最近的一个，以它为中心规划一个更大的矩形。
     * 新发现的村庄一旦连上，它自己也可能成为死胡同，下一次调用时会继续向外延伸。
     * 返回 true 表示已启动一轮。
     */
    private static boolean startFrontierRound(ServerLevel level) {
        if (FRONTIER_RADIUS_BLOCKS <= 0 || FRONTIER_RUNNING.get()
                || FRONTIER_ROUNDS.get() >= FRONTIER_MAX_ROUNDS) return false;
        List<StructureConnection> all = WorldDataProvider.getInstance().getStructureConnections(level);
        if (all == null || all.isEmpty()) return false;
        List<ServerPlayer> players = level.players();
        if (players.isEmpty()) return false;

        HashMap<Long, int[]> degree = new HashMap<>();
        HashMap<Long, BlockPos> where = new HashMap<>();
        for (StructureConnection c : all) {
            if (c == null || c.status() == ConnectionStatus.FAILED) continue;
            for (BlockPos end : new BlockPos[] {c.from(), c.to()}) {
                BlockPos flat = new BlockPos(end.getX(), 0, end.getZ());
                long k = PlanningUtils.pos2dKey(flat);
                degree.computeIfAbsent(k, ignored -> new int[1])[0]++;
                where.putIfAbsent(k, flat);
            }
        }
        long bestKey = 0L;
        BlockPos best = null;
        double bestD = (double) FRONTIER_PLAYER_RANGE_BLOCKS * FRONTIER_PLAYER_RANGE_BLOCKS;
        for (Map.Entry<Long, int[]> e : degree.entrySet()) {
            if (e.getValue()[0] != 1 || FRONTIER_DONE.contains(e.getKey())) continue;
            BlockPos pos = where.get(e.getKey());
            for (ServerPlayer pl : players) {
                double dx = pl.getX() - pos.getX();
                double dz = pl.getZ() - pos.getZ();
                double d = dx * dx + dz * dz;
                if (d < bestD) {
                    bestD = d;
                    best = pos;
                    bestKey = e.getKey();
                }
            }
        }
        if (best == null) return false;

        int search = LowMemoryMode.capRadius(FRONTIER_RADIUS_BLOCKS / 16, LOW_MEMORY_FRONTIER_RADIUS_CHUNKS) * 16;
        int radius = Math.min(FRONTIER_RECT_BLOCKS, search);
        int predictMargin = Math.max(0, search - radius);
        int minX = best.getX() - radius;
        int maxX = best.getX() + radius;
        int minZ = best.getZ() - radius;
        int maxZ = best.getZ() + radius;
        FRONTIER_DONE.add(bestKey);
        FRONTIER_RUNNING.set(true);
        int round = FRONTIER_ROUNDS.incrementAndGet();
        final long doneKey = bestKey;
        final BlockPos center = best;
        final long epoch = ThreadPoolManager.currentEpoch();
        final long start = System.nanoTime();
        LOGGER.info("规划前沿 #{}: 死胡同结构 ({},{}) 搜索距离={} 方块（矩形半径 {}）", round, center.getX(), center.getZ(), search, radius);
        WorldgenPerf.count(WorldgenPerf.Counter.DYN_PLAN_STARTED);
        COVERAGE.record(minX, minZ, maxX, maxZ);
        try {
            planRectAsync(level, minX, minZ, maxX, maxZ, predictMargin, 1).whenComplete((ignored, error) -> {
                try {
                    scheduleNextRound(System.nanoTime() - start);
                    if (error != null) {
                        FRONTIER_DONE.remove(doneKey);
                        if (!(error instanceof CancellationException)
                                && !(error.getCause() instanceof CancellationException)) {
                            LOGGER.warn("前沿规划失败 ({},{})", center.getX(), center.getZ(), error);
                        }
                    } else if (!ThreadPoolManager.isEpoch(epoch)) {
                        FRONTIER_DONE.remove(doneKey);
                    } else {
                        LOGGER.info("规划前沿 #{} 完成，用时 {} ms", round, (System.nanoTime() - start) / 1_000_000L);
                    }
                } finally {
                    FRONTIER_RUNNING.set(false);
                }
            });
        } catch (RuntimeException failure) {
            FRONTIER_DONE.remove(doneKey);
            FRONTIER_RUNNING.set(false);
            throw failure;
        }
        return true;
    }

    private static boolean markRoadBackfillPlanTile(ServerLevel level, long tileKey) {
        return ROAD_BACKFILL_PLAN_TILES.add(tileKey);
    }

    private static void unmarkRoadBackfillPlanTile(ServerLevel level, long tileKey) {
        ROAD_BACKFILL_PLAN_TILES.remove(tileKey);
    }

    private static boolean markPlanningTile(ServerLevel level, long tileKey) {
        return PLANNING_TILES.add(tileKey);
    }

    private static void unmarkPlanningTile(ServerLevel level, long tileKey) {
        PLANNING_TILES.remove(tileKey);
    }

    private static AutomaticPlanningSamplingActivities.Activity beginDynamicPlanningSampling(
            ServerLevel level,
            int minBlockX,
            int minBlockZ,
            int maxBlockX,
            int maxBlockZ,
            TerrainSamplingMode mode) {
        if (mode == null || mode == TerrainSamplingMode.LEGACY_DIRECT) {
            return null;
        }
        AutomaticPlanningSamplingActivities.Activity activity = AutomaticPlanningSamplingActivities.begin(
                level,
                new AutomaticPlanningSamplingBounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ));
        publishDynamicPlanningSampling(level);
        return activity;
    }

    private static void finishDynamicPlanningSampling(ServerLevel level,
                                                       AutomaticPlanningSamplingActivities.Activity activity) {
        if (activity == null) {
            return;
        }
        activity.close();
        publishDynamicPlanningSampling(level);
    }

    private static void publishDynamicPlanningSampling(ServerLevel level) {
        if (level == null) {
            return;
        }
        try {
            ServerMapPlanningActivityBridge.broadcast(level);
        } catch (RuntimeException failure) {
            LOGGER.debug("自动规划采样范围同步失败 dimension={}", level.dimension().location(), failure);
        }
    }

    private static void markPlannedTile(ServerLevel level, long tileKey, int centerChunkX, int centerChunkZ) {
        WorldDataProvider.getInstance().markPlannedTile(level, tileKey, centerChunkX, centerChunkZ);
    }

    /** @return true when nothing more needs to be done for this tile (done, or not applicable) */
    private static boolean ensureTerrainMapTilesAsync(ServerLevel level,
                                                   long tileKey,
                                                   int minBlockX,
                                                   int minBlockZ,
                                                   int maxBlockX,
                                                   int maxBlockZ) {
        TerrainSamplingMode effectiveMode = TerrainSamplingSessions.forLevel(level).effectiveMode();
        if (effectiveMode == TerrainSamplingMode.LEGACY_DIRECT) {
            return true;
        }
        MapTileLayer layer = effectiveMode == TerrainSamplingMode.FULL_REGION
                ? MapTileLayer.TERRAIN_ACCURATE
                : MapTileLayer.TERRAIN_COARSE;
        TerrainRepairKey repairKey = new TerrainRepairKey(tileKey, layer);
        if (TERRAIN_REPAIR_TILES.contains(repairKey)) return true;
        if (hasCompleteTerrainTiles(level, layer, minBlockX, minBlockZ, maxBlockX, maxBlockZ)) {
            TERRAIN_REPAIR_TILES.add(repairKey);
            return true;
        }
        if (ThreadPoolManager.sharedBacklog() > MAP_BACKFILL_BACKLOG_LIMIT) return false;
        // 地图补全只是显示用途：服务器卡顿时让路，之后的规划轮次会再次尝试（此处尚未登记，不会丢失）
        if (recentTickIntervalMs > SERVER_BUSY_TICK_MS) return false;
        if (MemoryPressure.isHigh()) return false;
        // 低内存模式：地图补全纯属显示用途，不做（不影响道路规划）
        if (LowMemoryMode.enabled()) return true;
        if (!TERRAIN_REPAIR_TILES.add(repairKey)) return true;
        ComputeService.runAsync(ThreadPoolManager.TaskRole.MAP, () -> {
            CoarseTerrainRegion region = null;
            boolean completed = false;
            try {
                ModConfig cfg = ConfigService.get();
                int step = cfg.pathfindingCost().effectiveAStarStep();
                if (layer == MapTileLayer.TERRAIN_ACCURATE) {
                    completed = AccurateTerrainTileBackfillService.backfillMissing(
                            level, minBlockX, minBlockZ, maxBlockX, maxBlockZ, step);
                } else {
                    region = CoarseTerrainRegionSampler.sample(
                            level, minBlockX, minBlockZ, maxBlockX, maxBlockZ, step);
                    CoarseTerrainPngWriter.writeTerrainTiles(level, region);
                    completed = true;
                }
                if (completed) {
                    LOGGER.info("已补全规划区域地图瓦片 dimension={} layer={} min=({}, {}) max=({}, {})",
                            level.dimension().location(), layer, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
                }
            } catch (RuntimeException e) {
                LOGGER.warn("补全规划区域地图瓦片失败 dimension={} layer={}",
                        level.dimension().location(), layer, e);
            } finally {
                if (region != null) region.dispose();
                if (!completed) {
                    TERRAIN_REPAIR_TILES.remove(repairKey);
                }
            }
        });
        return false;
    }

    private static boolean hasCompleteTerrainTiles(ServerLevel level,
                                                   MapTileLayer layer,
                                                   int minBlockX,
                                                   int minBlockZ,
                                                   int maxBlockX,
                                                   int maxBlockZ) {
        for (int zoom = MapTileScheme.MIN_ZOOM; zoom <= MapTileScheme.MAX_ZOOM; zoom++) {
            MapTileRect rect = MapTileScheme.tileRectForBlockRect(zoom, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
            for (MapTileCoord coord : rect.coords()) {
                int intersectionMinX = Math.max(minBlockX, MapTileScheme.tileMinBlockX(coord));
                int intersectionMinZ = Math.max(minBlockZ, MapTileScheme.tileMinBlockZ(coord));
                int intersectionMaxX = Math.min(maxBlockX, MapTileScheme.tileMaxBlockX(coord));
                int intersectionMaxZ = Math.min(maxBlockZ, MapTileScheme.tileMaxBlockZ(coord));
                if (!ServerMapTileStorage.hasCoverage(
                        level, layer, coord,
                        intersectionMinX, intersectionMinZ, intersectionMaxX, intersectionMaxZ)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static void planRect(ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        List<BlockPos> points = new ArrayList<>();
        HashSet<Long> seenPos = new HashSet<>();
        collectStructurePointsInto(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ, points, seenPos);
        if (points.size() < 2) return;

        ModConfig cfg0 = ConfigService.get();
        NetworkPlanner planner = NetworkPlannerFactory.create(cfg0.planning().planningAlgorithm());
        List<StructureConnection> primaryEdges = planner.plan(points, RoadConstants.DEFAULT_PLAN_MAX_EDGE_LEN_BLOCKS);
        if (primaryEdges.isEmpty()) return;

        WorldDataProvider provider = WorldDataProvider.getInstance();
        List<StructureConnection> existing = provider.getStructureConnections(level);

        ArrayList<StructureConnection> existingInRect = new ArrayList<>();
        if (existing != null) {
            for (StructureConnection c : existing) {
                if (inRect2d(c.from(), minBlockX, minBlockZ, maxBlockX, maxBlockZ)
                        && inRect2d(c.to(), minBlockX, minBlockZ, maxBlockX, maxBlockZ)) {
                    existingInRect.add(c);
                }
            }
        }

        ArrayList<StructureConnection> base = new ArrayList<>(existingInRect);
        base.addAll(primaryEdges);
        ArrayList<BlockPos> componentPoints = collectComponentPoints(points, existingInRect, primaryEdges);

        List<StructureConnection> bridges = KNNPlanner.connectComponents(
                componentPoints, base,
                RoadConstants.DEFAULT_BRIDGE_JOIN_LEN_BLOCKS,
                RoadConstants.DEFAULT_COMPONENT_MIN_ANGLE_DEG,
                RoadConstants.DEFAULT_COMPONENT_DEGREE_CAP
        );

        ArrayList<StructureConnection> incoming = new ArrayList<>(primaryEdges);
        incoming.addAll(bridges);
        AtomicReference<List<StructureConnection>> before = new AtomicReference<>();
        boolean merged = ConnectionListUpdater.update(level, current -> {
            List<StructureConnection> next = mergeConnections(current, incoming);
            if (next.size() == current.size()) {
                return Optional.empty();
            }
            before.set(new ArrayList<>(current));
            current.clear();
            current.addAll(next);
            return Optional.of(Boolean.TRUE);
        }) != null;
        if (merged) {
            publishNewConnections(level, before.get(), incoming);
        }
        planRoadTerrain(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ, incoming);
    }

    private static void collectStructurePointsInto(ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ, List<BlockPos> out, Set<Long> seenPos) {
        StructureIndexService.predictAndVerifyInRect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        List<StructureInfo> cached = StructureFileStorage.queryRect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
        if (cached == null || cached.isEmpty()) {
            LOGGER.info("规划范围 ({},{})~({},{}) 内没有可连接的结构", minBlockX, minBlockZ, maxBlockX, maxBlockZ);
            return;
        }
        if (LOGGER.isInfoEnabled()) {
            StringBuilder listing = new StringBuilder();
            int shown = 0;
            for (StructureInfo info : cached) {
                if (info == null || info.pos() == null || shown >= 40) continue;
                listing.append("\n  ").append(info.structureId()).append(" @ ")
                        .append(info.pos().getX()).append(',').append(info.pos().getZ());
                shown++;
            }
            LOGGER.info("规划范围 ({},{})~({},{}) 内共 {} 个可连接结构:{}", minBlockX, minBlockZ, maxBlockX, maxBlockZ,
                    cached.size(), listing);
        }
        for (StructureInfo info : cached) {
            if (info == null || info.pos() == null) continue;
            BlockPos p = info.pos();
            int x = p.getX(), z = p.getZ();
            if (x < minBlockX || x > maxBlockX || z < minBlockZ || z > maxBlockZ) continue;
            BlockPos q = new BlockPos(x, 0, z);
            long key = PlanningUtils.pos2dKey(q);
            if (seenPos.add(key)) out.add(q);
        }
    }

    public static CompletableFuture<Void> initialPlanAsync(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return CompletableFuture.completedFuture(null);
        ModConfig cfg = ConfigService.get();
        BlockPos spawn = level.getSharedSpawnPos();
        int cx = spawn.getX() >> 4;
        int cz = spawn.getZ() >> 4;
        int radiusChunks = adaptiveInitialRadius(level, cx, cz,
                Math.max(1, cfg.planning().initialPlanRadiusChunks()));
        int minX = (cx - radiusChunks) * 16;
        int maxX = (cx + radiusChunks) * 16;
        int minZ = (cz - radiusChunks) * 16;
        int maxZ = (cz + radiusChunks) * 16;
        return planRectAsync(level, minX, minZ, maxX, maxZ);
    }

    private record PlannedRegionResult(List<StructureConnection> incoming) {}

    public static CompletableFuture<Void> planRectAsync(ServerLevel level, int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        return planRectAsync(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ, 0, ORPHAN_MAX_COUNT);
    }

    /**
     * @param maxOrphans   本轮最多并入的孤儿结构数（前沿轮次只取最近的 1 个）
     * @param predictMargin 先把结构预测扩到矩形外这么多方块（只预测、不采样地形，很便宜）；
     *                      远处的结构因此进入索引，随后由锚点/孤儿逻辑拉入本轮规划。
     */
    private static CompletableFuture<Void> planRectAsync(ServerLevel level, int minBlockX, int minBlockZ,
                                                          int maxBlockX, int maxBlockZ, int predictMargin,
                                                          int maxOrphans) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return CompletableFuture.completedFuture(null);
        final long epoch = ThreadPoolManager.currentEpoch();
        final List<StructureConnection> existingSnapshot;
        {
            WorldDataProvider prov = WorldDataProvider.getInstance();
            List<StructureConnection> ex = prov.getStructureConnections(level);
            existingSnapshot = ex != null ? new ArrayList<>(ex) : new ArrayList<>();
        }
        return ComputeService.supplyAsync(() -> {
            if (Thread.currentThread().isInterrupted() || !ThreadPoolManager.isEpoch(epoch)) {
                throw new CancellationException("road planning session ended");
            }
            ArrayList<BlockPos> points = new ArrayList<>();
            HashSet<Long> seenPos = new HashSet<>();
            if (predictMargin > 0) {
                StructureIndexService.predictAndVerifyInRect(level, minBlockX - predictMargin, minBlockZ - predictMargin,
                        maxBlockX + predictMargin, maxBlockZ + predictMargin);
            }
            collectStructurePointsInto(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ, points, seenPos);
            for (StructureConnection c : existingSnapshot) {
                BlockPos f = new BlockPos(c.from().getX(), 0, c.from().getZ());
                BlockPos t = new BlockPos(c.to().getX(), 0, c.to().getZ());
                if (inRect2d(f, minBlockX, minBlockZ, maxBlockX, maxBlockZ)) {
                    long kf = PlanningUtils.pos2dKey(f);
                    if (seenPos.add(kf)) points.add(f);
                }
                if (inRect2d(t, minBlockX, minBlockZ, maxBlockX, maxBlockZ)) {
                    long kt = PlanningUtils.pos2dKey(t);
                    if (seenPos.add(kt)) points.add(t);
                }
            }
            int[] rect = extendWithAnchors(level, points, seenPos, existingSnapshot,
                    minBlockX, minBlockZ, maxBlockX, maxBlockZ, maxOrphans);
            if (points.size() < 2) return new PlannedRegionResult(List.of());

            ArrayList<StructureConnection> existingInRect = new ArrayList<>();
            HashSet<PlannedPathKey> existingEdgeKeys = new HashSet<>();
            for (StructureConnection c : existingSnapshot) {
                if (inRect2d(c.from(), rect[0], rect[1], rect[2], rect[3]) &&
                        inRect2d(c.to(), rect[0], rect[1], rect[2], rect[3])) {
                    existingInRect.add(c);
                    existingEdgeKeys.add(PlannedPathKey.of(c));
                }
            }

            ModConfig cfg0 = ConfigService.get();
            NetworkPlanner planner = NetworkPlannerFactory.create(cfg0.planning().planningAlgorithm());
            List<StructureConnection> primaryEdges = planner.plan(points, Math.max(RoadConstants.DEFAULT_PLAN_MAX_EDGE_LEN_BLOCKS, ANCHOR_MAX_BLOCKS));
            if (primaryEdges.isEmpty() && existingInRect.isEmpty()) return new PlannedRegionResult(List.of());

            ArrayList<StructureConnection> filteredPrimary = new ArrayList<>();
            for (StructureConnection c : primaryEdges) {
                if (!existingEdgeKeys.contains(PlannedPathKey.of(c))) filteredPrimary.add(c);
            }

            ArrayList<StructureConnection> base = new ArrayList<>(existingInRect);
            base.addAll(filteredPrimary);
            ArrayList<BlockPos> componentPoints = collectComponentPoints(points, existingInRect, filteredPrimary);
            List<StructureConnection> bridges = KNNPlanner.connectComponents(
                    componentPoints, base,
                    RoadConstants.DEFAULT_BRIDGE_JOIN_LEN_BLOCKS,
                    RoadConstants.DEFAULT_COMPONENT_MIN_ANGLE_DEG,
                    RoadConstants.DEFAULT_COMPONENT_DEGREE_CAP
            );

            ArrayList<StructureConnection> candidates = new ArrayList<>(filteredPrimary);
            candidates.addAll(bridges);
            List<StructureConnection> incoming = PRUNE_REDUNDANT
                    ? RedundantEdgeFilter.filter(existingSnapshot, candidates)
                    : candidates;
            if (incoming.size() != candidates.size()) {
                LOGGER.info("已跳过 {} 条冗余连接（两端已可经现有道路绕行 ≤{}×）",
                        candidates.size() - incoming.size(), RedundantEdgeFilter.STRETCH);
            }
            planRoadTerrain(level, rect[0], rect[1], rect[2], rect[3], incoming);
            if (Thread.currentThread().isInterrupted() || !ThreadPoolManager.isEpoch(epoch)) {
                throw new CancellationException("road planning session ended");
            }
            return new PlannedRegionResult(incoming);
        }).thenCompose((PlannedRegionResult result) -> {
            if (!ThreadPoolManager.isEpoch(epoch)) {
                return CompletableFuture.failedFuture(new CancellationException("road planning session ended"));
            }
            if (result == null || result.incoming().isEmpty()) return CompletableFuture.completedFuture(null);
            return publishIncomingConnections(level, epoch, result.incoming());
        });
    }


    /** 规划轮次里“孤立”的结构（还没有任何连接）可向矩形外拉入的最近已知结构的最大距离（方块）。 */
    private static final int ANCHOR_MAX_BLOCKS = Integer.getInteger(
            "roadweaver.anchorMaxBlocks", 4096);
    private static final int ANCHOR_MAX_COUNT = 3;

    /**
     * 动态规划的矩形有限（低内存模式更小），1000~2000 方块外的出生木屋/村庄永远不会和矩形内的结构同时出现，
     * 于是互相之间不会成路。对矩形内尚无连接的结构，把矩形外最近的已知结构（≤ ANCHOR_MAX_BLOCKS）作为锚点加入，
     * 并把规划矩形扩到包含它。返回新的矩形 {minX, minZ, maxX, maxZ}。
     */
    private static int[] extendWithAnchors(ServerLevel level, List<BlockPos> points, Set<Long> seenPos,
                                           List<StructureConnection> existing,
                                           int minX, int minZ, int maxX, int maxZ, int maxOrphans) {
        int[] rect = {minX, minZ, maxX, maxZ};
        if (points.isEmpty() || ANCHOR_MAX_BLOCKS <= 0) return rect;
        HashSet<Long> connected = new HashSet<>();
        for (StructureConnection c : existing) {
            connected.add(PlanningUtils.pos2dKey(new BlockPos(c.from().getX(), 0, c.from().getZ())));
            connected.add(PlanningUtils.pos2dKey(new BlockPos(c.to().getX(), 0, c.to().getZ())));
        }
        int anchors = 0;
        for (BlockPos p : new ArrayList<>(points)) {
            if (anchors >= ANCHOR_MAX_COUNT) break;
            if (connected.contains(PlanningUtils.pos2dKey(new BlockPos(p.getX(), 0, p.getZ())))) continue;
            List<StructureInfo> near;
            try {
                near = StructureFileStorage.queryRect(level, p.getX() - ANCHOR_MAX_BLOCKS, p.getZ() - ANCHOR_MAX_BLOCKS,
                        p.getX() + ANCHOR_MAX_BLOCKS, p.getZ() + ANCHOR_MAX_BLOCKS);
            } catch (RuntimeException e) {
                continue;
            }
            if (near == null) continue;
            BlockPos best = null;
            long bestD = Long.MAX_VALUE;
            for (StructureInfo info : near) {
                if (info == null || info.pos() == null) continue;
                BlockPos q = info.pos();
                if (inRect2d(q, minX, minZ, maxX, maxZ)) continue;
                long dx = q.getX() - p.getX(), dz = q.getZ() - p.getZ();
                long d = dx * dx + dz * dz;
                if (d > (long) ANCHOR_MAX_BLOCKS * ANCHOR_MAX_BLOCKS || d >= bestD) continue;
                best = q;
                bestD = d;
            }
            if (best == null) continue;
            BlockPos anchor = new BlockPos(best.getX(), 0, best.getZ());
            if (!seenPos.add(PlanningUtils.pos2dKey(anchor))) continue;
            points.add(anchor);
            anchors++;
            rect[0] = Math.min(rect[0], anchor.getX() - 128);
            rect[1] = Math.min(rect[1], anchor.getZ() - 128);
            rect[2] = Math.max(rect[2], anchor.getX() + 128);
            rect[3] = Math.max(rect[3], anchor.getZ() + 128);
            LOGGER.info("规划锚点: ({},{}) 孤立，拉入 ({},{}) 一并规划，范围扩至 ({},{})~({},{})",
                    p.getX(), p.getZ(), best.getX(), best.getZ(), rect[0], rect[1], rect[2], rect[3]);
        }
        adoptOrphans(level, points, seenPos, connected, rect, minX, minZ, maxX, maxZ, maxOrphans);
        return rect;
    }

    private static final int ORPHAN_MAX_COUNT = 3;

    /**
     * 孤儿结构：已知（已保存）但从未获得任何连接的结构，例如先被发现、之后邻居才出现的村庄。
     * 邻居们已经互相连上，不再向外找锚点，孤儿会永远没有路。
     * 这里把距离本轮任一结构 ≤ ANCHOR_MAX_BLOCKS 的最近孤儿（最多 ORPHAN_MAX_COUNT 个）一并拉进本轮规划。
     */
    private static void adoptOrphans(ServerLevel level, List<BlockPos> points, Set<Long> seenPos,
                                     Set<Long> connected, int[] rect, int minX, int minZ, int maxX, int maxZ,
                                     int maxOrphans) {
        List<StructureInfo> near;
        try {
            near = StructureFileStorage.queryRect(level, minX - ANCHOR_MAX_BLOCKS, minZ - ANCHOR_MAX_BLOCKS,
                    maxX + ANCHOR_MAX_BLOCKS, maxZ + ANCHOR_MAX_BLOCKS);
        } catch (RuntimeException e) {
            return;
        }
        if (near == null || near.isEmpty()) return;
        long limit = (long) ANCHOR_MAX_BLOCKS * ANCHOR_MAX_BLOCKS;
        ArrayList<BlockPos> orphans = new ArrayList<>();
        ArrayList<Long> distances = new ArrayList<>();
        for (StructureInfo info : near) {
            if (info == null || info.pos() == null) continue;
            BlockPos q = new BlockPos(info.pos().getX(), 0, info.pos().getZ());
            long key = PlanningUtils.pos2dKey(q);
            if (connected.contains(key) || seenPos.contains(key)) continue;
            if (inRect2d(q, minX, minZ, maxX, maxZ)) continue;
            long best = Long.MAX_VALUE;
            for (BlockPos p : points) {
                long dx = q.getX() - p.getX(), dz = q.getZ() - p.getZ();
                best = Math.min(best, dx * dx + dz * dz);
            }
            if (best > limit) continue;
            int at = 0;
            while (at < distances.size() && distances.get(at) <= best) at++;
            orphans.add(at, q);
            distances.add(at, best);
        }
        int taken = 0;
        for (BlockPos q : orphans) {
            if (taken >= maxOrphans) break;
            if (!seenPos.add(PlanningUtils.pos2dKey(q))) continue;
            points.add(q);
            taken++;
            rect[0] = Math.min(rect[0], q.getX() - 128);
            rect[1] = Math.min(rect[1], q.getZ() - 128);
            rect[2] = Math.max(rect[2], q.getX() + 128);
            rect[3] = Math.max(rect[3], q.getZ() + 128);
            LOGGER.info("规划孤儿: ({},{}) 尚无任何连接，并入本轮规划，范围扩至 ({},{})~({},{})",
                    q.getX(), q.getZ(), rect[0], rect[1], rect[2], rect[3]);
        }
    }

    private static CompletableFuture<Void> publishIncomingConnections(ServerLevel level, long epoch,
                                                                       List<StructureConnection> incoming) {
        if (!ThreadPoolManager.isEpoch(epoch)) {
            return CompletableFuture.failedFuture(new CancellationException("road planning session ended"));
        }
        var server = level.getServer();
        if (server == null) {
            return CompletableFuture.failedFuture(new CancellationException("road planning server unavailable"));
        }
        ArrayList<StructureConnection> snapshot = new ArrayList<>(incoming);
        CompletableFuture<Void> committed = new CompletableFuture<>();
        try {
            server.execute(() -> {
                if (!ThreadPoolManager.isEpoch(epoch)) {
                    committed.completeExceptionally(new CancellationException("road planning session ended"));
                    return;
                }
                try {
                    AtomicReference<List<StructureConnection>> before = new AtomicReference<>();
                    boolean changed = ConnectionListUpdater.update(level, existing -> {
                        List<StructureConnection> merged = mergeConnections(existing, snapshot);
                        if (merged.size() == existing.size()) return Optional.empty();
                        before.set(new ArrayList<>(existing));
                        existing.clear();
                        existing.addAll(merged);
                        return Optional.of(Boolean.TRUE);
                    }) != null;
                    if (changed) publishNewConnections(level, before.get(), snapshot);
                    committed.complete(null);
                } catch (Throwable failure) {
                    committed.completeExceptionally(failure);
                }
            });
        } catch (RuntimeException schedulingFailure) {
            committed.completeExceptionally(schedulingFailure);
        }
        return committed;
    }

    private static List<StructureConnection> mergeConnections(List<StructureConnection> existing, List<StructureConnection> incoming) {
        HashSet<PlannedPathKey> seen = new HashSet<>();
        ArrayList<StructureConnection> out = new ArrayList<>();
        if (existing != null) {
            for (StructureConnection c : existing) {
                if (seen.add(PlannedPathKey.of(c))) out.add(c);
            }
        }
        for (StructureConnection c : incoming) {
            if (seen.add(PlannedPathKey.of(c))) {
                out.add(new StructureConnection(c.from(), c.to(), ConnectionStatus.PLANNED));
            }
        }
        return out;
    }

    private static void publishNewConnections(ServerLevel level,
                                              List<StructureConnection> existing,
                                              List<StructureConnection> incoming) {
        if (level == null || incoming == null || incoming.isEmpty()) return;
        HashSet<PlannedPathKey> existingKeys = new HashSet<>();
        if (existing != null) {
            for (StructureConnection connection : existing) {
                if (connection != null) {
                    existingKeys.add(PlannedPathKey.of(connection));
                }
            }
        }
        for (StructureConnection connection : incoming) {
            if (connection == null) continue;
            if (existingKeys.add(PlannedPathKey.of(connection))) {
                MapPatchService.publishConnection(level,
                        new StructureConnection(connection.from(), connection.to(), ConnectionStatus.PLANNED));
            }
        }
    }

    private static void planRoadTerrain(ServerLevel level,
                                        int minBlockX,
                                        int minBlockZ,
                                        int maxBlockX,
                                        int maxBlockZ,
                                        List<StructureConnection> connections) {
        if (level == null || connections == null || connections.isEmpty()) return;
        ModConfig config = ConfigService.get();
        TerrainSamplingMode mode = config.planning().terrainSamplingMode();
        if (mode == null || mode == TerrainSamplingMode.LEGACY_DIRECT) {
            return;
        }
        RoadTerrainPlanningPort.Request request = new RoadTerrainPlanningPort.Request(
                level,
                new RoadTerrainPlanningPort.Bounds(minBlockX, minBlockZ, maxBlockX, maxBlockZ),
                connections,
                config.pathfindingCost());
        RoadTerrainPlanningPort.Result result = TERRAIN_PLANNING.plan(request);
        PlannedPathCache.register(level, result.mode(), config.pathfindingCost(), result.paths());
        if (RawPathDebugService.enabled() && result.mode() == TerrainSamplingMode.FULL_REGION) {
            result.paths().forEach((connection, path) ->
                    RawPathDebugService.captureSearch(level, connection, result.mode(), path));
        }
    }

    private static ArrayList<BlockPos> collectComponentPoints(List<BlockPos> seed,
                                                              List<StructureConnection> existingInRect,
                                                              List<StructureConnection> incomingEdges) {
        ArrayList<BlockPos> out = new ArrayList<>();
        HashSet<Long> seen = new HashSet<>();
        if (seed != null) {
            for (BlockPos p : seed) addUnique2d(out, seen, p);
        }
        if (existingInRect != null) {
            for (StructureConnection c : existingInRect) {
                if (c == null) continue;
                addUnique2d(out, seen, c.from());
                addUnique2d(out, seen, c.to());
            }
        }
        if (incomingEdges != null) {
            for (StructureConnection c : incomingEdges) {
                if (c == null) continue;
                addUnique2d(out, seen, c.from());
                addUnique2d(out, seen, c.to());
            }
        }
        return out;
    }

    private static void addUnique2d(List<BlockPos> out, Set<Long> seen, BlockPos p) {
        if (p == null) return;
        BlockPos q = new BlockPos(p.getX(), 0, p.getZ());
        long k = PlanningUtils.pos2dKey(q);
        if (seen.add(k)) out.add(q);
    }

    private static boolean inRect2d(BlockPos p, int minX, int minZ, int maxX, int maxZ) {
        if (p == null) return false;
        int x = p.getX();
        int z = p.getZ();
        return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
    }

    private static int floorDiv(int a, int b) {
        int r = a / b;
        if ((a ^ b) < 0 && (r * b != a)) r--;
        return r;
    }

    public static Set<Long> getPlannedTiles(ServerLevel level) {
        Set<Long> s = WorldDataProvider.getInstance().getPlannedTileKeys(level);
        return s == null ? Set.of() : Set.copyOf(s);
    }

    public static Map<Long, Long> getPlannedTileCenters(ServerLevel level) {
        Map<Long, Long> m = WorldDataProvider.getInstance().getPlannedTileCenters(level);
        if (m == null || m.isEmpty()) return Map.of();
        return Map.copyOf(m);
    }

    public static int getStrideTileSizeChunks() {
        ModConfig cfg = ConfigService.get();
        int stride = Math.max(1, cfg.planning().dynamicPlanStrideChunks());
        return Math.max(RoadConstants.PLAN_TILE_MIN, Math.min(RoadConstants.PLAN_TILE_MAX, stride));
    }

    public static int getDynamicPlanRadiusChunks() {
        ModConfig cfg = ConfigService.get();
        return Math.max(1, cfg.planning().dynamicPlanRadiusChunks());
    }

    /** 一行性能摘要：规划队列与覆盖情况。 */
    public static String describeQueue() {
        return "dyn_rounds_in_flight=" + PLANNING_TILES.size() + " settled_tiles=" + SETTLED_TILES.size()
                + " " + COVERAGE.describe() + " initial_plan_running=" + InitialPlanGate.isRunning();
    }

    /** `/roadweaver status` 用：人类可读的状态行。 */
    public static List<String> statusLines(ServerLevel level) {
        ArrayList<String> out = new ArrayList<>();
        out.add("initial plan: " + (InitialPlanGate.isRunning() ? "running" : "idle/finished"));
        out.add("dynamic rounds in flight: " + PLANNING_TILES.size() + ", settled tiles: " + SETTLED_TILES.size());
        Map<Long, Long> planned = getPlannedTileCenters(level);
        out.add("planned tiles (saved): " + planned.size());
        out.add("coverage: " + COVERAGE.describe());
        out.addAll(RoadRetrofitService.statusLines(level));
        out.add("frontier rounds: " + FRONTIER_ROUNDS.get() + "/" + FRONTIER_MAX_ROUNDS
                + ", running=" + FRONTIER_RUNNING.get() + ", radius=" + FRONTIER_RADIUS_BLOCKS);
        List<StructureConnection> all = WorldDataProvider.getInstance().getStructureConnections(level);
        int planned0 = 0, generating = 0, completed = 0, failed = 0;
        if (all != null) {
            for (StructureConnection c : all) {
                switch (c.status()) {
                    case PLANNED -> planned0++;
                    case GENERATING -> generating++;
                    case COMPLETED -> completed++;
                    case FAILED -> failed++;
                }
            }
        }
        out.add("connections: planned=" + planned0 + " generating=" + generating
                + " completed=" + completed + " failed=" + failed);
        out.add("skips: backlog=" + WorldgenPerf.counterValue(WorldgenPerf.Counter.DYN_SKIP_BACKLOG)
                + " busy=" + WorldgenPerf.counterValue(WorldgenPerf.Counter.DYN_SKIP_BUSY)
                + " memory=" + WorldgenPerf.counterValue(WorldgenPerf.Counter.DYN_SKIP_MEMORY)
                + " duty=" + WorldgenPerf.counterValue(WorldgenPerf.Counter.DYN_SKIP_DUTY)
                + " (counters need -Droadweaver.perf=true)");
        out.add("shared pool backlog: " + ThreadPoolManager.sharedBacklog());
        out.add(MemoryPressure.describe() + " low_memory_mode=" + LowMemoryMode.enabled());
        return out;
    }

    public static void resetAll() {
        nextRoundAllowedNanos = 0L;
        TERRAIN_REPAIR_TILES.clear();
        ROAD_BACKFILL_PLAN_TILES.clear();
        PLANNING_TILES.clear();
        SETTLED_TILES.clear();
        PLAYER_MOTION.clear();
        COVERAGE.clear();
        AutomaticPlanningSamplingActivities.clearAll();
    }

    private record TerrainRepairKey(long tileKey, MapTileLayer layer) {}
}
