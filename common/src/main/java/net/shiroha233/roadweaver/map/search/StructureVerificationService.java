package net.shiroha233.roadweaver.map.search;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.ChunkScanAccess;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.core.Registry;

import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.config.ConfigService;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 结构验证服务
 */
public final class StructureVerificationService {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("roadweaver");

    private StructureVerificationService() {}

    public static List<StructureInfo> verifyPredictedStructures(ServerLevel level,
                                                                        List<StructureInfo> predicted) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())
                || !ConfigService.get().structurePredictionEnabled() || predicted == null || predicted.isEmpty()) {
            return List.of();
        }

        var source = level.getChunkSource();
        if (!(source instanceof ServerChunkCache)) {
            return new ArrayList<>(predicted);
        }
        ServerChunkCache chunkCache = (ServerChunkCache) source;
        var server = level.getServer();
        if (server == null) {
            return new ArrayList<>(predicted);
        }

        ChunkScanAccess scanAccess;
        try {
            scanAccess = chunkCache.chunkScanner();
        } catch (Throwable t) {
            return new ArrayList<>(predicted);
        }

        var registryAccess = level.registryAccess();
        ChunkGenerator generator = chunkCache.getGenerator();
        ChunkGeneratorStructureState generatorState = chunkCache.getGeneratorState();
        RandomState randomState = chunkCache.randomState();
        BiomeSource biomeSource = generator.getBiomeSource();
        long seed = level.getSeed();

        StructureCheck checker = new StructureCheck(
                scanAccess,
                registryAccess,
                server.getStructureManager(),
                level.dimension(),
                generator,
                randomState,
                level,
                biomeSource,
                seed,
                server.getFixerUpper()
        );

        Registry<Structure> structureRegistry = registryAccess.registryOrThrow(Registries.STRUCTURE);

        ArrayList<StructureInfo> result = new ArrayList<>();

        for (StructureInfo info : predicted) {
            String idStr = info.structureId();
            if (idStr == null || idStr.isEmpty()) {
                result.add(info);
                continue;
            }

            ResourceLocation rl = ResourceLocation.tryParse(idStr);
            if (rl == null) {
                result.add(info);
                continue;
            }

            Structure structure = structureRegistry.get(rl);
            if (structure == null) {
                result.add(info);
                continue;
            }

            var structureHolder = structureRegistry.getHolder(rl);
            if (structureHolder.isEmpty()) {
                result.add(info);
                continue;
            }

            List<StructurePlacement> placements = generatorState.getPlacementsForStructure(structureHolder.get());
            if (placements.isEmpty()) {
                result.add(info);
                continue;
            }

            ChunkPos chunkPos = new ChunkPos(info.pos().getX() >> 4, info.pos().getZ() >> 4);

            boolean verified = false;
            for (StructurePlacement placement : placements) {
                StructureCheckResult checkResult;
                try {
                    checkResult = checker.checkStart(chunkPos, structure, placement, false);
                } catch (Throwable t) {
                    continue;
                }

                if (checkResult == StructureCheckResult.START_PRESENT || checkResult == StructureCheckResult.CHUNK_LOAD_NEEDED) {
                    verified = true;
                    break;
                }
            }

            if (verified) {
                result.add(info);
            }
        }

        return confirmAgainstRealStarts(level, structureRegistry, result);
    }

    /**
     * 预测只依据结构集网格与一次生物群系采样，真实生成时结构可能被其他模组（如 NoStructureOverlap）拦截或替换。
     * 这里把预测点所在区块推进到 STRUCTURE_STARTS，读取真实的结构起点：没有符合白名单的有效起点就丢弃，
     * 有则改用真实结构 ID。主线程直接 getChunk；非主线程用 getChunkFuture 等待，避免阻塞服务器主线程。
     */
    private static List<StructureInfo> confirmAgainstRealStarts(ServerLevel level,
                                                                Registry<Structure> structureRegistry,
                                                                List<StructureInfo> candidates) {
        if ("false".equalsIgnoreCase(System.getProperty("roadweaver.confirmStarts"))) {
            return candidates;
        }
        var config = ConfigService.get();
        List<StructureInfo> confirmed = new ArrayList<>(candidates.size());
        // 非主线程不能调用 level.getChunk(...)：它会把整个加载过程压到服务器主线程上并阻塞主线程数秒。
        // 改为提交区块 future（主线程只负责登记），由本线程等待结果。
        boolean onMainThread = level.getServer().isSameThread();
        List<CompletableFuture<ChunkResult<ChunkAccess>>> futures = null;
        if (!onMainThread) {
            futures = new ArrayList<>(candidates.size());
            for (StructureInfo info : candidates) {
                futures.add(level.getChunkSource().getChunkFuture(info.pos().getX() >> 4, info.pos().getZ() >> 4,
                        ChunkStatus.STRUCTURE_STARTS, true));
            }
        }
        for (int i = 0; i < candidates.size(); i++) {
            StructureInfo info = candidates.get(i);
            try {
                ChunkAccess chunk;
                if (onMainThread) {
                    chunk = level.getChunk(info.pos().getX() >> 4, info.pos().getZ() >> 4,
                            ChunkStatus.STRUCTURE_STARTS, true);
                } else {
                    chunk = futures.get(i).get(90, TimeUnit.SECONDS).orElse(null);
                }
                if (chunk == null) {
                    confirmed.add(info);
                    continue;
                }
                StructureInfo real = null;
                for (var entry : chunk.getAllStarts().entrySet()) {
                    StructureStart start = entry.getValue();
                    if (start == null || !start.isValid()) {
                        continue;
                    }
                    ResourceLocation id = structureRegistry.getKey(entry.getKey());
                    if (id == null) {
                        continue;
                    }
                    var holder = structureRegistry.wrapAsHolder(entry.getKey());
                    if (id.toString().equals(info.structureId())
                            || StructurePredictor.passesFilters(holder, id,
                                    config.structureWhitelist(), config.structureBlacklist())) {
                        real = new StructureInfo(info.pos(), id.toString());
                        if (id.toString().equals(info.structureId())) {
                            break;
                        }
                    }
                }
                if (real != null) {
                    confirmed.add(real);
                } else {
                    LOGGER.info("结构预测未在真实生成中出现，已丢弃: {} @ {}", info.structureId(), info.pos());
                }
            } catch (Throwable failure) {
                confirmed.add(info);
            }
        }
        return confirmed;
    }
}
