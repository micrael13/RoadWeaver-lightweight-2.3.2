package net.shiroha233.roadweaver.planning.pipeline;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.shiroha233.roadweaver.terrain.api.PathTerrainField;

/** 在任意地形场上叠加“已有道路”判定，其余全部委托。 */
final class ReuseTerrainField implements PathTerrainField {
    private final PathTerrainField base;
    private final RoadReuseSet reuse;

    ReuseTerrainField(PathTerrainField base, RoadReuseSet reuse) {
        this.base = base;
        this.reuse = reuse;
    }

    @Override public int seaLevel() { return base.seaLevel(); }
    @Override public int height(int x, int z) { return base.height(x, z); }
    @Override public int oceanFloor(int x, int z) { return base.oceanFloor(x, z); }
    @Override public boolean isColumnWater(int x, int z) { return base.isColumnWater(x, z); }
    @Override public boolean isNearWater(int x, int z, int d) { return base.isNearWater(x, z, d); }
    @Override public Holder<Biome> biome(int x, int z) { return base.biome(x, z); }
    @Override public boolean contains(int x, int z) { return base.contains(x, z); }
    @Override public int step() { return base.step(); }
    @Override public boolean hasAccurateSample(int x, int z) { return base.hasAccurateSample(x, z); }
    @Override public boolean isWaterBiome(int x, int z) { return base.isWaterBiome(x, z); }
    @Override public int waterDepth(int x, int z) { return base.waterDepth(x, z); }
    @Override public boolean isBridgeWater(int x, int z, int m) { return base.isBridgeWater(x, z, m); }
    @Override public SampleBundle sampleBundle(int x, int z) { return base.sampleBundle(x, z); }
    @Override public void dispose() { base.dispose(); }
    @Override public boolean onExistingRoad(int x, int z) { return reuse.contains(x, z); }
}
