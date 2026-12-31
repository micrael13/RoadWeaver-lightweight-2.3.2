package net.shiroha233.roadweaver.planning.pipeline;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * 已存在 / 本轮刚规划好的道路所占的 2D 格子集合（4 方块一格，外扩 1 格作为吸附带）。
 * 寻路在这些格子上折价，使后规划的路自然并入已有道路，而不是并行铺第二条。
 * 单线程使用（规划线程内顺序处理连接）。
 */
final class RoadReuseSet {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("roadweaver.roadReuse", "true"));
    private static final int SHIFT = 2;
    private static final int MAX_GAP_BLOCKS = 96;

    private final LongOpenHashSet cells = new LongOpenHashSet();
    private int roadsAdded;
    private int pathsAdded;
    private long hits;

    static RoadReuseSet forRequest(ServerLevel level, RoadTerrainPlanningPort.Bounds b) {
        RoadReuseSet set = new RoadReuseSet();
        if (!ENABLED) return set;
        try {
            List<RoadData> roads = RoadShardStorage.queryRect(level, b.minX(), b.minZ(), b.maxX(), b.maxZ());
            for (RoadData road : roads) {
                if (road.roadSegmentList() == null) continue;
                BlockPos prev = null;
                for (RoadSegmentPlacement seg : road.roadSegmentList()) {
                    BlockPos p = seg.middlePos();
                    if (p == null) continue;
                    set.addSegment(prev, p);
                    prev = p;
                }
                set.roadsAdded++;
            }
        } catch (RuntimeException e) {
            LOGGER.debug("road reuse: stored roads unavailable: {}", e.toString());
        }
        return set;
    }

    boolean enabled() {
        return ENABLED;
    }

    boolean contains(int x, int z) {
        if (cells.isEmpty()) return false;
        boolean in = cells.contains(key(x >> SHIFT, z >> SHIFT));
        if (in) hits++;
        return in;
    }

    void addPath(List<BlockPos> path) {
        if (!ENABLED || path == null || path.isEmpty()) return;
        BlockPos prev = null;
        for (BlockPos p : path) {
            addSegment(prev, p);
            prev = p;
        }
        pathsAdded++;
    }

    private void addSegment(BlockPos a, BlockPos b) {
        if (a == null || Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ()) > MAX_GAP_BLOCKS) {
            mark(b.getX(), b.getZ());
            return;
        }
        int dx = b.getX() - a.getX();
        int dz = b.getZ() - a.getZ();
        int n = Math.max(1, Math.max(Math.abs(dx), Math.abs(dz)) >> SHIFT);
        for (int i = 0; i <= n; i++) {
            mark(a.getX() + dx * i / n, a.getZ() + dz * i / n);
        }
    }

    private void mark(int x, int z) {
        int cx = x >> SHIFT;
        int cz = z >> SHIFT;
        for (int ox = -1; ox <= 1; ox++) {
            for (int oz = -1; oz <= 1; oz++) {
                cells.add(key(cx + ox, cz + oz));
            }
        }
    }

    private static long key(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xffffffffL);
    }

    String summary() {
        return "stored roads=" + roadsAdded + ", in-round paths=" + pathsAdded
                + ", cells=" + cells.size() + ", discounted steps=" + hits;
    }
}
