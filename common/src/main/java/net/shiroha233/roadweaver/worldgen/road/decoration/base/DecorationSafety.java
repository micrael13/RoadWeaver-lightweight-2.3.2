package net.shiroha233.roadweaver.worldgen.road.decoration.base;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

/**
 * 装饰“要么完整放置，要么完全不放”：放置前检查占位格与地基，放置后回读校验，失败则回滚。
 */
public final class DecorationSafety {
    private DecorationSafety() {}

    /** 一个待放置的方块。 */
    public record Cell(BlockPos pos, BlockState state) {}

    /**
     * 放置整组方块。任意一格不可写、被实心方块/流体占用、或地基不稳，都不会放置任何方块；
     * 放置后若有方块没有留下（被拒绝或被替换），会撤销本次已放置的方块。
     *
     * @param support 第一格正下方的地基位置
     * @return 是否完整放置
     */
    public static boolean placeAllOrNothing(WorldGenLevel world, List<Cell> cells, BlockPos support) {
        if (cells.isEmpty()) return false;
        BlockState ground = world.getBlockState(support);
        if (!ground.getFluidState().isEmpty()
                || ground.is(BlockTags.LEAVES)
                || !ground.isFaceSturdy(world, support, Direction.UP)) {
            return false;
        }
        for (Cell cell : cells) {
            BlockPos p = cell.pos();
            if (world.isOutsideBuildHeight(p) || !world.ensureCanWrite(p)) return false;
            BlockState now = world.getBlockState(p);
            boolean free = now.isAir() || now.canBeReplaced() || now.is(BlockTags.LEAVES);
            if (!free || !now.getFluidState().isEmpty()) return false;
        }
        for (Cell cell : cells) {
            world.setBlock(cell.pos(), cell.state(), 3);
        }
        for (Cell cell : cells) {
            if (!world.getBlockState(cell.pos()).is(cell.state().getBlock())) {
                rollback(world, cells);
                return false;
            }
        }
        return true;
    }

    private static void rollback(WorldGenLevel world, List<Cell> cells) {
        for (Cell cell : cells) {
            if (world.getBlockState(cell.pos()).is(cell.state().getBlock())) {
                world.setBlock(cell.pos(), Blocks.AIR.defaultBlockState(), 2);
            }
        }
    }
}
