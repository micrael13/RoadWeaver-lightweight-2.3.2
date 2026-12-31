/* 文件职责：注册 NeoForge 服务端生命周期、维度卸载与 Tick 钩子。 */
package net.shiroha233.roadweaver.planning.neoforge;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.shiroha233.roadweaver.config.structure.StructureDiscoveryService;
import net.shiroha233.roadweaver.core.metrics.WorldgenPerf;
import net.shiroha233.roadweaver.worldgen.road.RoadRetrofitService;
import net.shiroha233.roadweaver.worldgen.road.decoration.text.SignTextService;
import net.shiroha233.roadweaver.generation.IdleRoadGenerationService;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.generation.RoadGenerationService;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.lifecycle.CacheManager;
import net.shiroha233.roadweaver.runtime.MemoryPressure;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ServerPlanningHooks {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int PERF_DUMP_INTERVAL_TICKS = 6000;
    private static int tick;

    private ServerPlanningHooks() {
    }

    public static void register(IEventBus modEventBus) {
        NeoForge.EVENT_BUS.addListener(ServerPlanningHooks::onServerStarted);
        NeoForge.EVENT_BUS.addListener(ServerPlanningHooks::onServerTick);
        NeoForge.EVENT_BUS.addListener(ServerPlanningHooks::onServerStopping);
        NeoForge.EVENT_BUS.addListener(ServerPlanningHooks::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(ServerPlanningHooks::onChunkLoad);
    }

    /**
     * Marks every chunk that becomes a full chunk, so queued sign text is written even when no player stands in it,
     * including chunks whose queue entries were saved to disk before a restart.
     */
    private static void onChunkLoad(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level) {
            SignTextService.onChunkReady(level, event.getChunk().getPos());
            RoadRetrofitService.onChunkLoaded(level, event.getChunk().getPos());
        }
    }

    private static void dumpPerf() {
        try {
            LOGGER.info("\n{}", WorldgenPerf.dump("shared_pool_backlog=" + ThreadPoolManager.sharedBacklog() + "\n" + MemoryPressure.describe() + "\n" + RoadPlanningService.describeQueue()));
        } catch (Throwable ignored) {
            // 诊断输出不得影响服务端运行
        }
    }

    private static void onServerStarted(ServerStartedEvent event) {
        tick = 0;
        if (WorldgenPerf.isEnabled()) {
            WorldgenPerf.reset();
        }
        CacheManager.onServerStarted();
        ThreadPoolManager.onServerStarted(event.getServer());
        IdleRoadGenerationService.onServerStarted();

        ServerLevel overworld = event.getServer().getLevel(Level.OVERWORLD);
        if (overworld == null) {
            return;
        }

        RoadRetrofitService.init(overworld, InitialGenManager.shouldRunInitialGeneration(overworld));
        StructureDiscoveryService.discoverFromLevel(overworld);
        RoadGenerationService.onServerStarted();

        if (event.getServer().isDedicatedServer()) {
            if (InitialGenManager.shouldRunInitialGeneration(overworld)) {
                RoadPlanningService.initialPlanAsync(overworld);
            }
            return;
        }

        if (InitialGenManager.shouldRunInitialGeneration(overworld)) {
            if (InitialGenManager.BACKGROUND_INITIAL) {
                InitialGenManager.beginBackground(overworld);
            } else {
                InitialGenManager.begin(overworld);
                InitialGenManager.blockUntilDone(overworld);
            }
        }
    }

    private static long lastTickNanos;

    private static void onServerTick(ServerTickEvent.Post event) {
        var server = event.getServer();
        long now = System.nanoTime();
        if (lastTickNanos != 0L) {
            RoadPlanningService.reportTickInterval((now - lastTickNanos) / 1_000_000.0);
        }
        lastTickNanos = now;
        if ((tick++ % 20) == 0) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (!Level.OVERWORLD.equals(player.serverLevel().dimension())) {
                    continue;
                }
                SignTextService.onChunkReady(player.serverLevel(), player.chunkPosition());
                RoadPlanningService.planAroundPlayer(player);
                IdleRoadGenerationService.tickPlayer(player);
            }
        }

        if (WorldgenPerf.isEnabled() && tick % PERF_DUMP_INTERVAL_TICKS == 0) {
            dumpPerf();
        }

        ServerLevel overworld = server.getLevel(Level.OVERWORLD);
        if (overworld != null) {
            IdleRoadGenerationService.tick(overworld);
            RoadGenerationService.tick(overworld);
            SignTextService.tick(overworld);
            RoadRetrofitService.tick(overworld);
        }
    }

    private static void onServerStopping(ServerStoppingEvent event) {
        if (WorldgenPerf.isEnabled()) {
            dumpPerf();
        }
        ThreadPoolManager.onServerStopping();
        RoadGenerationService.onServerStopping();
        RoadRetrofitService.onServerStopping(event.getServer().getLevel(Level.OVERWORLD));
        RoadPlanningService.resetAll();
        CacheManager.onServerStopping(event.getServer().getAllLevels());
        SignTextService.clearPending();
        tick = 0;
    }

    private static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            CacheManager.onDimensionUnload(level);
        }
    }
}
