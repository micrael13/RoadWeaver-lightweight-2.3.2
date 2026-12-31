package net.shiroha233.roadweaver.config.sub;

import java.util.ArrayList;
import java.util.List;

/**
 * [Lite] 组：本分支新增的、原版 RoadWeaver 没有的选项。默认值 = 原版行为。
 */
public final class LiteConfig implements SubConfig {
    public static final int CABIN_ROAD_GAP_MAX = 48;
    private int cabinRoadGap = 0;
    private int cabinTrailSpacing = 7;
    private List<String> cabinTrailBlocks = defaultBlocks();

    private static List<String> defaultBlocks() {
        return new ArrayList<>(List.of("minecraft:dirt_path", "minecraft:coarse_dirt"));
    }

    @Override
    public void sanitize() {
        cabinRoadGap = Math.max(0, Math.min(CABIN_ROAD_GAP_MAX, cabinRoadGap));
        cabinTrailSpacing = Math.max(3, Math.min(16, cabinTrailSpacing));
        if (cabinTrailBlocks == null) cabinTrailBlocks = defaultBlocks();
        cabinTrailBlocks.removeIf(s -> s == null || s.isBlank());
        if (cabinTrailBlocks.isEmpty()) cabinTrailBlocks = defaultBlocks();
    }

    @Override
    public LiteConfig snapshot() {
        LiteConfig copy = new LiteConfig();
        copy.cabinRoadGap = this.cabinRoadGap;
        copy.cabinTrailSpacing = this.cabinTrailSpacing;
        copy.cabinTrailBlocks = new ArrayList<>(this.cabinTrailBlocks == null ? defaultBlocks() : this.cabinTrailBlocks);
        return copy;
    }

    /** 道路最多可在离木屋多远处停止；0 = 原版（道路直达木屋）。 */
    public int cabinRoadGap() { return cabinRoadGap; }
    public void setCabinRoadGap(int v) { this.cabinRoadGap = Math.max(0, Math.min(CABIN_ROAD_GAP_MAX, v)); }
    public int cabinTrailSpacing() { return cabinTrailSpacing; }
    public void setCabinTrailSpacing(int v) { this.cabinTrailSpacing = Math.max(3, Math.min(16, v)); }
    public List<String> cabinTrailBlocks() { return cabinTrailBlocks == null ? defaultBlocks() : cabinTrailBlocks; }
    public void setCabinTrailBlocks(List<String> v) { this.cabinTrailBlocks = v == null ? defaultBlocks() : new ArrayList<>(v); }
}
