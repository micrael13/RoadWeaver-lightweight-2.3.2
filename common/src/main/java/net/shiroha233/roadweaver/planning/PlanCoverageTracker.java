package net.shiroha233.roadweaver.planning;

import java.util.HashSet;
import java.util.Set;

/**
 * 记录动态规划轮次覆盖过的区域（256×256 方块的格子），统计新一轮与已规划区域的重叠比例。
 * 只做度量，不影响规划结果：重叠比例高说明相邻轮次在重复处理同一片地形。
 */
public final class PlanCoverageTracker {
    private static final int CELL_SHIFT = 8;
    private static final int MAX_CELLS = 50_000;

    private final Set<Long> covered = new HashSet<>();
    private long rounds;
    private long totalCells;
    private long overlapCells;

    /** 登记一轮矩形（方块坐标，含边界），返回该矩形中已被之前轮次覆盖的百分比（0–100）。 */
    public synchronized int record(int minX, int minZ, int maxX, int maxZ) {
        int cx0 = minX >> CELL_SHIFT, cx1 = maxX >> CELL_SHIFT;
        int cz0 = minZ >> CELL_SHIFT, cz1 = maxZ >> CELL_SHIFT;
        long cells = 0L;
        long already = 0L;
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                cells++;
                if (!covered.add(key(cx, cz))) already++;
            }
        }
        if (covered.size() > MAX_CELLS) covered.clear();
        rounds++;
        totalCells += cells;
        overlapCells += already;
        return cells == 0L ? 0 : (int) (already * 100L / cells);
    }

    public synchronized int overlapPercent() {
        return totalCells == 0L ? 0 : (int) (overlapCells * 100L / totalCells);
    }

    public synchronized long rounds() {
        return rounds;
    }

    public synchronized int coveredCells() {
        return covered.size();
    }

    public synchronized void clear() {
        covered.clear();
        rounds = 0L;
        totalCells = 0L;
        overlapCells = 0L;
    }

    public synchronized String describe() {
        return "rounds=" + rounds + " covered_cells=" + covered.size() + " overlap_pct=" + overlapPercent();
    }

    private static long key(int cx, int cz) {
        return (((long) cx) << 32) ^ (cz & 0xffffffffL);
    }
}
