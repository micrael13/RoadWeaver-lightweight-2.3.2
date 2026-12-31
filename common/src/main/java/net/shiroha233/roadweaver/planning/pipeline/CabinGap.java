package net.shiroha233.roadweaver.planning.pipeline;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * [Lite] 出生木屋缝隙：道路在离木屋 cabinRoadGap 方块处停止，缺口由稀疏的“点”小径标示。
 * cabinRoadGap = 0（默认）时完全不介入，保持原版规划。
 */
final class CabinGap {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final String CABIN_ID = "roadweaver:spawn_cabin";
    private static final int MATCH_TOLERANCE_BLOCKS = 24;
    static final int TRAIL_ROAD_TYPE = 3;

    record Split(List<RoadSegmentPlacement> kept, List<RoadSegmentPlacement> trail) {}

    private CabinGap() {}

    /** 返回 null = 不处理（保持原样）。 */
    static Split split(ServerLevel level, List<RoadSegmentPlacement> segments, BlockPos rawStart, BlockPos rawEnd) {
        int gap = ConfigService.get().lite().cabinRoadGap();
        if (gap <= 0 || segments == null || segments.size() < 8) return null;
        BlockPos cabin = findCabin(level);
        if (cabin == null) return null;
        boolean atStart = near(rawStart, cabin);
        boolean atEnd = near(rawEnd, cabin);
        if (!atStart && !atEnd) return null;
        long gap2 = (long) gap * gap;
        int n = segments.size();
        List<RoadSegmentPlacement> kept;
        List<RoadSegmentPlacement> trail;
        if (atStart) {
            int cut = -1;
            for (int i = 0; i < n; i++) {
                if (dist2(segments.get(i).middlePos(), cabin) >= gap2) { cut = i; break; }
            }
            if (cut <= 0) return null;
            trail = new ArrayList<>(segments.subList(0, cut + 1));
            kept = new ArrayList<>(segments.subList(cut, n));
        } else {
            int cut = -1;
            for (int i = n - 1; i >= 0; i--) {
                if (dist2(segments.get(i).middlePos(), cabin) >= gap2) { cut = i; break; }
            }
            if (cut < 0 || cut >= n - 1) return null;
            trail = new ArrayList<>(segments.subList(cut, n));
            java.util.Collections.reverse(trail);
            kept = new ArrayList<>(segments.subList(0, cut + 1));
        }
        if (kept.size() < 5 || trail.size() < 2) return null;
        LOGGER.info("cabin road gap {}: road stops {} segments short of the cabin, trail of {} segments", gap,
                trail.size(), trail.size());
        return new Split(kept, trail);
    }

    static RoadData trailRoad(List<RoadSegmentPlacement> trail) {
        List<Integer> ys = new ArrayList<>(trail.size());
        for (RoadSegmentPlacement s : trail) ys.add(s.middlePos().getY());
        return new RoadData(1, TRAIL_ROAD_TYPE, List.of(), List.of(), trail, List.of(), ys,
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
    }

    private static BlockPos findCabin(ServerLevel level) {
        var data = WorldDataProvider.getInstance().getStructureLocations(level);
        if (data == null || data.structureInfos() == null) return null;
        for (StructureInfo info : data.structureInfos()) {
            if (info != null && CABIN_ID.equals(info.structureId())) return info.pos();
        }
        return null;
    }

    private static boolean near(BlockPos a, BlockPos b) {
        return dist2(a, b) <= (long) MATCH_TOLERANCE_BLOCKS * MATCH_TOLERANCE_BLOCKS;
    }

    private static long dist2(BlockPos a, BlockPos b) {
        long dx = (long) a.getX() - b.getX();
        long dz = (long) a.getZ() - b.getZ();
        return dx * dx + dz * dz;
    }
}
