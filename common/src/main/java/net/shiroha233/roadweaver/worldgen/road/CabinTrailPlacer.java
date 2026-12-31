package net.shiroha233.roadweaver.worldgen.road;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.config.sub.LiteConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;

import java.util.ArrayList;
import java.util.List;

/**
 * [Lite] 木屋小径：沿缺口每隔 cabinTrailSpacing 方块放一个“点”方块，只替换地表，不改地形。
 */
final class CabinTrailPlacer {
    private CabinTrailPlacer() {}

    static void place(WorldGenLevel world, ChunkPos chunk, RoadChunkSlice slice, LiteConfig cfg) {
        RoadData data = slice.road();
        List<RoadSegmentPlacement> segments = data.roadSegmentList();
        if (segments == null || segments.size() < 2) return;
        List<Block> blocks = resolve(cfg.cabinTrailBlocks());
        if (blocks.isEmpty()) return;
        int spacing = Math.max(3, cfg.cabinTrailSpacing());

        double acc = 0.0;
        double next = 0.0;
        BlockPos prev = null;
        for (RoadSegmentPlacement seg : segments) {
            BlockPos p = seg == null ? null : seg.middlePos();
            if (p == null) continue;
            if (prev != null) {
                acc += Math.hypot(p.getX() - prev.getX(), p.getZ() - prev.getZ());
            }
            prev = p;
            if (acc < next) continue;
            next += spacing;
            if (p.getX() < chunk.getMinBlockX() || p.getX() > chunk.getMaxBlockX()
                    || p.getZ() < chunk.getMinBlockZ() || p.getZ() > chunk.getMaxBlockZ()) continue;
            if (StructureAvoidanceService.shouldAvoid(world, p)) continue;
            Block block = blocks.get(Math.floorMod(p.hashCode(), blocks.size()));
            placeDot(world, p.getX(), p.getZ(), block);
        }
    }

    private static void placeDot(WorldGenLevel world, int x, int z, Block block) {
        int top = world.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);
        BlockPos ground = new BlockPos(x, top - 1, z);
        BlockState groundState = world.getBlockState(ground);
        if (groundState.isAir() || !groundState.getFluidState().isEmpty()) return;
        if (!groundState.isFaceSturdy(world, ground, Direction.UP)) return;
        BlockState above = world.getBlockState(ground.above());
        if (!above.getFluidState().isEmpty()) return;
        if (!above.isAir() && !above.canBeReplaced()) return;
        world.setBlock(ground, block.defaultBlockState(), 2);
    }

    /** 未知/无效的方块 ID 直接忽略。 */
    private static List<Block> resolve(List<String> ids) {
        List<Block> out = new ArrayList<>();
        if (ids == null) return out;
        for (String id : ids) {
            ResourceLocation rl = ResourceLocation.tryParse(id == null ? "" : id.trim());
            if (rl == null) continue;
            BuiltInRegistries.BLOCK.getOptional(rl).ifPresent(b -> {
                if (!b.defaultBlockState().isAir()) out.add(b);
            });
        }
        return out;
    }
}
