package net.shiroha233.roadweaver.planning.pipeline;

import net.shiroha233.roadweaver.core.metrics.WorldgenPerf;
import net.shiroha233.roadweaver.runtime.LowMemoryMode;
import net.shiroha233.roadweaver.runtime.MemoryPressure;
import net.shiroha233.roadweaver.runtime.ServerLoadMonitor;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.progress.InitialGenerationCoarseSamplingProgress;
import net.shiroha233.roadweaver.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.terrain.TerrainSamplingCache;
import net.shiroha233.roadweaver.terrain.AccurateHeightSampler;
import net.shiroha233.roadweaver.map.tile.writer.CoarseTerrainPngWriter;
import net.shiroha233.roadweaver.terrain.coarse.CoarseTerrainRegion;
import net.shiroha233.roadweaver.terrain.coarse.CoarseTerrainRegionSampler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.shiroha233.roadweaver.planning.path.RawPathDebugService;

/**
 * 粗地形道路规划器。
 *
 * <p>粗高度场与原版 preliminary surface 使用相同的噪声语义。路径的最终切填高度由
 * RoadChunkPlan 在区块生成前编译，不在规划线程重新执行一次完整区块噪声生成。</p>
 */
final class CoarseCorridorPlanningAdapter implements RoadTerrainPlanningPort {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    /** 粗采样最小边距（方块）；-Droadweaver.coarseMargin=0 关闭收窄，始终采样整个规划框。 */
    private static final int MARGIN_MIN_BLOCKS = Integer.getInteger("roadweaver.coarseMargin", 640);
    /** 精确走廊半径下限（方块）。默认 64 与原版一致；调小可减少精采样量，但会缩小路径可偏离粗路径的范围。 */
    private static final int CORRIDOR_MIN_RADIUS_BLOCKS = Math.max(16, Integer.getInteger("roadweaver.corridorRadius", 64));

    @Override
    public Result plan(Request request) {
        if (request.connections().isEmpty()) {
            return Result.empty(TerrainSamplingMode.COARSE_CORRIDOR);
        }
        Bounds narrow = narrowBounds(request);
        if (narrow != null) {
            Result narrowed = run(request, narrow, true);
            if (narrowed != null) {
                return narrowed;
            }
            LOGGER.info("粗采样收窄区域不足以容纳路径，回退到完整规划框 {}", request.bounds());
        }
        return run(request, request.bounds(), false);
    }

    /**
     * 只采样所有连接端点的外接矩形加边距，而不是整个规划框。
     * 边距取 max(640, 最长连接的一半)，且不超过规划框；收窄后与完整框相同则返回 null。
     */
    private static Bounds narrowBounds(Request request) {
        if (MARGIN_MIN_BLOCKS <= 0) return null;
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        double longest = 0.0;
        for (StructureConnection c : request.connections()) {
            BlockPos a = c.from();
            BlockPos b = c.to();
            minX = Math.min(minX, Math.min(a.getX(), b.getX()));
            maxX = Math.max(maxX, Math.max(a.getX(), b.getX()));
            minZ = Math.min(minZ, Math.min(a.getZ(), b.getZ()));
            maxZ = Math.max(maxZ, Math.max(a.getZ(), b.getZ()));
            longest = Math.max(longest, Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ()));
        }
        int margin = (int) Math.max(MARGIN_MIN_BLOCKS, longest * 0.5);
        Bounds full = request.bounds();
        int nMinX = Math.max(full.minX(), ((minX - margin) >> 4) << 4);
        int nMinZ = Math.max(full.minZ(), ((minZ - margin) >> 4) << 4);
        int nMaxX = Math.min(full.maxX(), ((maxX + margin) >> 4) << 4);
        int nMaxZ = Math.min(full.maxZ(), ((maxZ + margin) >> 4) << 4);
        if (nMinX == full.minX() && nMinZ == full.minZ() && nMaxX == full.maxX() && nMaxZ == full.maxZ()) {
            return null;
        }
        return new Bounds(nMinX, nMinZ, nMaxX, nMaxZ);
    }

    /** 路径是否贴近“收窄边界”（完整框的边界不算）：贴近说明最优路线可能在区域之外。 */
    private static boolean touchesNarrowEdge(List<BlockPos> path, Bounds narrow, Bounds full, int slack) {
        for (BlockPos p : path) {
            if (narrow.minX() > full.minX() && p.getX() <= narrow.minX() + slack) return true;
            if (narrow.maxX() < full.maxX() && p.getX() >= narrow.maxX() - slack) return true;
            if (narrow.minZ() > full.minZ() && p.getZ() <= narrow.minZ() + slack) return true;
            if (narrow.maxZ() < full.maxZ() && p.getZ() >= narrow.maxZ() - slack) return true;
        }
        return false;
    }

    /** 在给定采样范围内执行完整流程；allowFallback 为 true 且范围不够时返回 null（精采样之前）。 */
    private Result run(Request request, Bounds bounds, boolean allowFallback) {
        TerrainSamplingCache cache = new TerrainSamplingCache();
        CoarseTerrainRegion terrain = null;
        try {
            int step = request.pathfinding().effectiveAStarStep();
            long tCoarse = WorldgenPerf.start();
            terrain = CoarseTerrainRegionSampler.sample(
                    request.level(), bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ(), step,
                    InitialGenerationCoarseSamplingProgress.INSTANCE);
            WorldgenPerf.stop(WorldgenPerf.Timer.STAGE_COARSE_SAMPLE, tCoarse);
            writeMapTiles(request, terrain);
            terrain.preparePathfinding();

            InitialGenerationProgressTracker.enterStage(
                    InitialGenerationStage.COARSE_PATHING, "computing_coarse_paths");
            InitialGenerationProgressTracker.setCoarsePathPlan(
                    request.connections().size(), "computing_coarse_paths");

            LinkedHashMap<StructureConnection, List<BlockPos>> coarsePaths = new LinkedHashMap<>();
            long tCoarsePath = WorldgenPerf.start();
            RoadReuseSet coarseReuse = RoadReuseSet.forRequest(request.level(), request.bounds());
            RoadReuseSet exactReuse = RoadReuseSet.forRequest(request.level(), request.bounds());
            // 短的先规划：它们成为骨架，长路再并入
            List<StructureConnection> ordered = new java.util.ArrayList<>(request.connections());
            ordered.sort(java.util.Comparator.comparingDouble(c ->
                    c.from().distSqr(c.to())));
            for (StructureConnection connection : ordered) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new java.util.concurrent.CancellationException("coarse planning interrupted");
                }
                try {
                    List<BlockPos> path = RawPathSearch.find(
                            request.level(), connection, request.pathfinding(), cache, terrain, coarseReuse);
                    if (path != null && !path.isEmpty()) {
                        RawPathDebugService.captureSearch(request.level(), connection, TerrainSamplingMode.COARSE_CORRIDOR, path);
                        coarsePaths.put(connection, path);
                    }
                } finally {
                    InitialGenerationProgressTracker.recordCoarsePathDone();
                }
            }
            WorldgenPerf.stop(WorldgenPerf.Timer.STAGE_COARSE_PATH, tCoarsePath);
            if (RoadReuseSet.ENABLED) {
                LOGGER.info("road reuse (coarse): {}", coarseReuse.summary());
            }
            if (allowFallback) {
                Bounds full = request.bounds();
                boolean insufficient = coarsePaths.size() < request.connections().size();
                for (List<BlockPos> path : coarsePaths.values()) {
                    if (insufficient) break;
                    insufficient = touchesNarrowEdge(path, bounds, full, step * 2);
                }
                if (insufficient) {
                    return null;
                }
            }
            if (coarsePaths.isEmpty()) {
                return Result.empty(TerrainSamplingMode.COARSE_CORRIDOR);
            }

            if (LowMemoryMode.enabled()) {
                return runCorridorsSequentially(request, step, cache, coarsePaths, exactReuse);
            }

            LinkedHashMap<StructureConnection, List<BlockPos>> corridorPositions = new LinkedHashMap<>();
            long columnsTotal = 0L;
            for (Map.Entry<StructureConnection, List<BlockPos>> entry : coarsePaths.entrySet()) {
                List<BlockPos> positions = AccurateCorridorTerrain.positions(
                        entry.getValue(), step, Math.max(CORRIDOR_MIN_RADIUS_BLOCKS, step * 2));
                corridorPositions.put(entry.getKey(), positions);
                columnsTotal += positions.size();
            }
            InitialGenerationProgressTracker.enterStage(
                    InitialGenerationStage.EXACT_SAMPLING, "sampling_accurate_corridors");
            InitialGenerationProgressTracker.setExactSamplingPlan(columnsTotal, "sampling_accurate_corridors");
            AccurateHeightSampler sampler = cache.getAccurateSampler(request.level());
            InitialGenerationProgressTracker.setBackend(sampler.backendName(), sampler.deviceName(), "");
            LinkedHashMap<StructureConnection, AccurateCorridorTerrain> corridors = new LinkedHashMap<>();
            long tExact = WorldgenPerf.start();
            for (Map.Entry<StructureConnection, List<BlockPos>> entry : corridorPositions.entrySet()) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new java.util.concurrent.CancellationException("corridor sampling interrupted");
                }
                AccurateCorridorTerrain corridor = AccurateCorridorTerrain.sample(
                        request.level(), cache, entry.getValue(), step,
                        batch -> {
                            InitialGenerationProgressTracker.recordExactSampleBatch(
                                    batch.batchColumns(), batch.batchNanos() / 1_000_000L,
                                    sampler.backendName(), sampler.deviceName());
                            yieldToServer();
                        });
                corridors.put(entry.getKey(), corridor);
            }
            WorldgenPerf.stop(WorldgenPerf.Timer.STAGE_EXACT_SAMPLE, tExact);
            InitialGenerationProgressTracker.completeExactSampling();

            InitialGenerationProgressTracker.enterStage(
                    InitialGenerationStage.EXACT_PATHING, "computing_corridor_paths");
            InitialGenerationProgressTracker.setExactPathPlan(
                    coarsePaths.size(), "computing_corridor_paths");

            long tExactPath = WorldgenPerf.start();
            LinkedHashMap<StructureConnection, List<BlockPos>> paths = new LinkedHashMap<>();
            for (Map.Entry<StructureConnection, AccurateCorridorTerrain> entry : corridors.entrySet()) {
                StructureConnection connection = entry.getKey();
                List<BlockPos> coarsePath = coarsePaths.get(connection);
                if (Thread.currentThread().isInterrupted()) {
                    throw new java.util.concurrent.CancellationException("corridor planning interrupted");
                }
                try {
                    List<BlockPos> refined = RawPathSearch.find(request.level(), connection,
                            request.pathfinding(), cache, entry.getValue(), exactReuse);
                    if (refined != null && refined.size() >= 2) {
                        RawPathDebugService.captureResolved(request.level(), connection,
                                TerrainSamplingMode.COARSE_CORRIDOR, coarsePath, refined);
                        paths.put(connection, List.copyOf(refined));
                    }
                } finally {
                    InitialGenerationProgressTracker.recordExactPathDone();
                }
            }
            WorldgenPerf.stop(WorldgenPerf.Timer.STAGE_EXACT_PATH, tExactPath);
            if (RoadReuseSet.ENABLED) {
                LOGGER.info("road reuse (exact): {}", exactReuse.summary());
            }
            return new Result(TerrainSamplingMode.COARSE_CORRIDOR, paths);
        } finally {
            if (terrain != null) terrain.dispose();
            cache.clear();
        }
    }

    /**
     * 低内存模式：一次只处理一条连接——生成采样点、精采样、寻路、立即丢弃，
     * 避免所有走廊的采样点（数十万个 BlockPos）与样本表同时驻留堆中。
     */
    private Result runCorridorsSequentially(Request request, int step, TerrainSamplingCache cache,
                                            LinkedHashMap<StructureConnection, List<BlockPos>> coarsePaths,
                                            RoadReuseSet exactReuse) {
        int radius = Math.max(CORRIDOR_MIN_RADIUS_BLOCKS, step * 2);
        long columnsTotal = 0L;
        for (List<BlockPos> coarse : coarsePaths.values()) {
            columnsTotal += AccurateCorridorTerrain.estimateColumns(coarse, step, radius);
        }
        InitialGenerationProgressTracker.enterStage(
                InitialGenerationStage.EXACT_SAMPLING, "sampling_accurate_corridors");
        InitialGenerationProgressTracker.setExactSamplingPlan(columnsTotal, "sampling_accurate_corridors");
        AccurateHeightSampler sampler = cache.getAccurateSampler(request.level());
        InitialGenerationProgressTracker.setBackend(sampler.backendName(), sampler.deviceName(), "");

        LinkedHashMap<StructureConnection, List<BlockPos>> paths = new LinkedHashMap<>();
        for (Map.Entry<StructureConnection, List<BlockPos>> entry : coarsePaths.entrySet()) {
            if (Thread.currentThread().isInterrupted()) {
                throw new java.util.concurrent.CancellationException("corridor sampling interrupted");
            }
            MemoryPressure.awaitRoom(8_000L);
            AccurateCorridorTerrain corridor = null;
            try {
                List<BlockPos> positions = AccurateCorridorTerrain.positions(entry.getValue(), step, radius);
                long tSample = WorldgenPerf.start();
                corridor = AccurateCorridorTerrain.sample(
                        request.level(), cache, positions, step,
                        batch -> {
                            InitialGenerationProgressTracker.recordExactSampleBatch(
                                    batch.batchColumns(), batch.batchNanos() / 1_000_000L,
                                    sampler.backendName(), sampler.deviceName());
                            yieldToServer();
                            MemoryPressure.awaitRoom(4_000L);
                        });
                positions = null;
                WorldgenPerf.stop(WorldgenPerf.Timer.STAGE_EXACT_SAMPLE, tSample);
                long tPath = WorldgenPerf.start();
                List<BlockPos> refined = RawPathSearch.find(request.level(), entry.getKey(),
                        request.pathfinding(), cache, corridor, exactReuse);
                WorldgenPerf.stop(WorldgenPerf.Timer.STAGE_EXACT_PATH, tPath);
                if (refined != null && refined.size() >= 2) {
                    RawPathDebugService.captureResolved(request.level(), entry.getKey(),
                            TerrainSamplingMode.COARSE_CORRIDOR, entry.getValue(), refined);
                    paths.put(entry.getKey(), List.copyOf(refined));
                }
            } finally {
                corridor = null;
            }
        }
        if (RoadReuseSet.ENABLED) {
            LOGGER.info("road reuse (exact): {}", exactReuse.summary());
        }
        InitialGenerationProgressTracker.completeExactSampling();
        InitialGenerationProgressTracker.enterStage(
                InitialGenerationStage.EXACT_PATHING, "computing_corridor_paths");
        InitialGenerationProgressTracker.setExactPathPlan(coarsePaths.size(), "computing_corridor_paths");
        for (int i = 0; i < coarsePaths.size(); i++) {
            InitialGenerationProgressTracker.recordExactPathDone();
        }
        return new Result(TerrainSamplingMode.COARSE_CORRIDOR, paths);
    }

    private static void writeMapTiles(Request request, CoarseTerrainRegion terrain) {
        try {
            CoarseTerrainPngWriter.writeTerrainTiles(request.level(), terrain);
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * 游戏内后台规划线程在每批精采样后，如果服务器正在卡顿就让出一小段时间（最长 100 ms/批），
     * 减少与区块生成争抢 CPU。加载界面里的初始规划（Server thread 等）不受影响。
     */
    private static void yieldToServer() {
        String name = Thread.currentThread().getName();
        if (!name.startsWith("RW-Worker") && !name.startsWith("RW-Map")) return;
        if (!ServerLoadMonitor.isStalled()) return;
        try {
            Thread.sleep(100L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
