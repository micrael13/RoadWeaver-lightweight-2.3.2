package net.shiroha233.roadweaver.generation;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ServerLevelData;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.worldgen.structure.placement.SpawnCabinPlacer;

/**
 * When the initial road network is planned, called from the MinecraftServer mixins of both loaders.
 * <p>
 * On a new world vanilla fully generates the chunks around spawn inside MinecraftServer.setInitialSpawn, while it
 * searches for a spawn point, and that runs before prepareLevels. Planning in prepareLevels left those chunks without
 * roads and without the spawn cabin. New worlds are therefore planned at the start of setInitialSpawn, around the
 * point where vanilla starts its search, and the cabin is built once setInitialSpawn returns. Existing worlds keep the
 * prepareLevels path and get no cabin: the area around their spawn has long been explored and may be built on.
 */
public final class InitialSpawnPlanning {
    private static volatile boolean initialRunDone;
    /** The initial run was postponed until another mod has finished moving the world spawn. */
    private static volatile boolean deferredUntilSpawnFinal;

    /**
     * Mods that relocate the world spawn inside the spawn search. Planning before the search would put the road network
     * and the cabin around the vanilla spawn, far from where the player actually starts.
     * Override with -Droadweaver.deferInitialPlan=true/false.
     */
    private static boolean spawnMovedByOtherMod() {
        String override = System.getProperty("roadweaver.deferInitialPlan");
        if (override != null) {
            return Boolean.parseBoolean(override);
        }
        try {
            Class.forName("com.serilum.biomespawnpoint_common_neoforge.data.Constants", false,
                    InitialSpawnPlanning.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError absent) {
            return false;
        }
    }

    private InitialSpawnPlanning() {}

    /**
     * 后台模式：这里只登记出生木屋（新世界），道路规划推迟到 SERVER_STARTED 钩子里在后台进行，
     * 加载界面不再等待；否则沿用原来的阻塞流程。
     */
    private static void runInitial(ServerLevel level, boolean newWorld) {
        if (InitialGenManager.BACKGROUND_INITIAL) {
            if (newWorld && ConfigService.get().roadAppearance().spawnCabinEnabled()) {
                SpawnCabinPlacer.ensurePlaced(level);
            }
        } else {
            InitialGenManager.begin(level);
            InitialGenManager.blockUntilDone(level);
        }
    }

    public static void beforeSpawnSearch(ServerLevel level, ServerLevelData levelData) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        RoadShardStorage.preload(level);
        if (!InitialGenManager.shouldRunInitialGeneration(level)) return;
        if (spawnMovedByOtherMod()) {
            deferredUntilSpawnFinal = true;
            return;
        }
        levelData.setSpawn(SpawnCabinPlacer.predictSpawn(level), 0.0F);
        runInitial(level, true);
        initialRunDone = true;
    }

    public static void afterSpawnSearch(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        if (deferredUntilSpawnFinal) {
            deferredUntilSpawnFinal = false;
            if (InitialGenManager.shouldRunInitialGeneration(level)) {
                runInitial(level, true);
                initialRunDone = true;
            }
        }
        SpawnCabinPlacer.placePlannedCabin(level);
    }

    public static void beforePrepareLevels(MinecraftServer server) {
        deferredUntilSpawnFinal = false;
        if (initialRunDone) {
            initialRunDone = false;
            return;
        }
        ServerLevel level = server.overworld();
        if (level == null) return;
        RoadShardStorage.preload(level);
        if (InitialGenManager.shouldRunInitialGeneration(level)) {
            runInitial(level, false);
        } else {
            RoadGenerationService.onServerStarted();
        }
    }
}
