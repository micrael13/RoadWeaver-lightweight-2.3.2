package net.shiroha233.roadweaver.worldgen.road;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * [BRIDGE-PILLARS] 实验功能：高架路段的整幅桥墩 + 2 格加厚桥面 + 风化（裂缝与孔洞）。
 *
 * <p>这是一个<b>独立、可整体移除</b>的功能。移除步骤（见 PHASE1_CHANGELOG 附录 21）：
 * 删除本文件，并删除 {@code RoadSupports} 与 {@code SegmentPaver} 中标有 {@code [BRIDGE-PILLARS]} 的行。
 * 只想关掉风化：JVM 参数 {@code -Droadweaver.bridgeWeathering=false}；关掉整个功能：JVM 参数 {@code -Droadweaver.bridgePillars=false}。
 *
 * <p>布局（沿道路方向，按路段全局序号 i，每段约 1 格长，所以各区块一致）：
 * 每 {@link #PERIOD} 格一个周期 = {@link #PILLAR_LEN} 格桥墩 + {@link #GAP} 格空档。
 * 桥墩覆盖该路段的全部宽度（路宽 7 即 3×7），向下一直延伸到地面或 {@link #MAX_HEIGHT} 格。
 */
final class BridgePillars {
    static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("roadweaver.bridgePillars", "true"));

    static final int PILLAR_LEN = 3;
    static final int GAP = 9;
    static final int PERIOD = PILLAR_LEN + GAP;
    static final boolean WEATHERING = ENABLED
            && !"false".equalsIgnoreCase(System.getProperty("roadweaver.bridgeWeathering", "true"));
    /** 每 256 个团块中开孔的团块数、裂缝数、青苔数（约 7% / 14% / 8%）。 */
    private static final int HOLE_PER_256 = 18;
    private static final int CRACK_PER_256 = 36;
    private static final int MOSS_PER_256 = 20;

    static final int MAX_HEIGHT = 150;
    /** 桥面在原路面之外再加厚的格数。 */
    static final int DECK_EXTRA = 2;
    /** 桥墩顶部这么多格内保持完整（不开洞），保证桥面承托可靠。 */
    private static final int SOLID_TOP = 6;
    /** 桥墩底部这么多格内保持完整（接地处）。 */
    private static final int SOLID_BASE = 2;

    private BridgePillars() {}

    static boolean active(int segmentIndex) {
        return ENABLED && segmentIndex >= 0;
    }

    private static boolean isPillarSegment(int segmentIndex) {
        return Math.floorMod(segmentIndex, PERIOD) < PILLAR_LEN;
    }

    /**
     * 在已确认为高架（缺口超过路堤高度）的一格路面列上加厚桥面，并在桥墩路段放置桥墩。
     *
     * @param surface 桥面方块位置（路面下一层，RoadSupports 的 surface）
     * @param open    从 surface 往下的连续净空（含已清除的悬空土层）
     * @param deck    桥面/桥墩所用方块
     */
    static void build(WorldGenLevel world, BlockPos surface, int segmentIndex, int open, BlockState deck) {
        int minY = world.getMinBuildHeight();
        for (int k = 1; k <= DECK_EXTRA; k++) {
            BlockPos at = surface.below(k);
            if (at.getY() < minY) return;
            world.setBlock(at, deck, 3);
        }
        int start = DECK_EXTRA + 1;
        if (isPillarSegment(segmentIndex)) {
            // 先量出桥墩实际高度，才能保证底部接地处不被挖空
            int height = 0;
            for (int k = start; k <= MAX_HEIGHT; k++) {
                BlockPos at = surface.below(k);
                if (at.getY() < minY || !RoadSupports.isOpenColumnCell(world, at)) break;
                height++;
            }
            for (int j = 0; j < height; j++) {
                BlockPos at = surface.below(start + j);
                BlockState state = deck;
                if (WEATHERING && j >= SOLID_TOP) {
                    boolean nearBase = j >= height - SOLID_BASE;
                    state = weather(deck, at, nearBase);
                    if (state == null) continue; // 孔洞：保持空气
                }
                world.setBlock(at, state, 3);
            }
        }
    }

    /**
     * 风化：由坐标哈希决定（与区块无关，结果可复现）。
     * 孔洞以 2×2×2 的团块出现（团块内再随机保留一部分），顶部 {@link #SOLID_TOP} 格和接地的最后
     * {@link #SOLID_BASE} 格不开洞；裂缝/青苔只替换方块种类（石砖→裂纹石砖/苔石砖等），其他材料不变。
     */
    private static BlockState weather(BlockState deck, BlockPos at, boolean nearBase) {
        int x = at.getX(), y = at.getY(), z = at.getZ();
        if (!nearBase && (hash(x >> 1, y >> 1, z >> 1, 0x51ED) & 0xFF) < HOLE_PER_256) {
            if ((hash(x, y, z, 0xB10C) & 3) != 0) return null; // 团块内再抠掉大部分，边缘更自然
        }
        int roll = hash(x, y, z, 0xC0DE) & 0xFF;
        if (roll < CRACK_PER_256) {
            if (deck.is(Blocks.STONE_BRICKS)) return Blocks.CRACKED_STONE_BRICKS.defaultBlockState();
            if (deck.is(Blocks.COBBLESTONE)) return Blocks.MOSSY_COBBLESTONE.defaultBlockState();
            if (deck.is(Blocks.DEEPSLATE_BRICKS)) return Blocks.CRACKED_DEEPSLATE_BRICKS.defaultBlockState();
            if (deck.is(Blocks.NETHER_BRICKS)) return Blocks.CRACKED_NETHER_BRICKS.defaultBlockState();
        } else if (roll < CRACK_PER_256 + MOSS_PER_256) {
            if (deck.is(Blocks.STONE_BRICKS)) return Blocks.MOSSY_STONE_BRICKS.defaultBlockState();
        }
        return deck;
    }

    private static int hash(int x, int y, int z, int salt) {
        int h = x * 0x27D4EB2D ^ y * 0x165667B1 ^ z * 0x85EBCA6B ^ salt * 0x9E3779B1;
        h ^= h >>> 15;
        h *= 0x2C1B3C6D;
        h ^= h >>> 12;
        h *= 0x297A2D39;
        h ^= h >>> 15;
        return h;
    }

}
