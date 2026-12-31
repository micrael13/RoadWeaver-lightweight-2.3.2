package net.shiroha233.roadweaver.worldgen.road;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.persistence.api.RoadChangeListener;
import net.shiroha233.roadweaver.persistence.api.RoadChangeNotifier;
import net.shiroha233.roadweaver.util.FileStorageIO;
import net.shiroha233.roadweaver.util.FileStoragePathResolver;
import net.shiroha233.roadweaver.worldgen.road.bridges.BridgeRangeCalculator;
import net.shiroha233.roadweaver.worldgen.road.decoration.text.SignTextService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Predicate;

/**
 * 补铺道路：道路计划晚于区块生成到达、或区块生成时没有真正铺上时，对已经生成完毕的区块补铺路面。
 *
 * <p>记录的单位是“区块 + 道路”：{@link PathFeature} 每为一个区块铺设一条道路，就把这条道路的标识记入该区块。
 * 区块载入或道路数据变更时，若计划里有某条道路没有记录（后来才出现的道路，如两条路在村口交叉），
 * 或者记录了却检测到路面不在（第一次铺设没有生效），就只对这些道路补铺。
 * 只铺路面、桥与装饰；地形密度雕刻（生成期才有）无法补做。
 *
 * <p>只在新世界启用：旧世界没有记录，补铺会把已有道路重复铺一遍，所以旧世界整体关闭。
 * 可用 {@code -Droadweaver.retrofit=false} 关闭。
 */
public final class RoadRetrofitService {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final boolean FLAG_ENABLED = !"false".equalsIgnoreCase(System.getProperty("roadweaver.retrofit", "true"));
    private static final long TICK_BUDGET_NANOS = 3_000_000L;
    private static final int MAX_QUEUE = 4096;
    private static final int MAX_WAITING = 2048;
    private static final int RETRY_INTERVAL_TICKS = 40;
    private static final int SAVE_INTERVAL_TICKS = 1200;
    private static final int MAGIC = 0x52575232;
    private static final String CATEGORY = "retrofit";
    private static final String FILE_NAME = "applied_roads.bin";

    private static final ConcurrentHashMap<ServerLevel, State> STATES = new ConcurrentHashMap<>();

    static {
        RoadChangeNotifier.addListener(new Listener());
    }

    private RoadRetrofitService() {
    }

    private static final class State {
        /** 区块 → 已铺设到该区块的道路标识。 */
        final ConcurrentHashMap<Long, long[]> applied = new ConcurrentHashMap<>();
        final ConcurrentLinkedQueue<Long> queue = new ConcurrentLinkedQueue<>();
        final Set<Long> queued = ConcurrentHashMap.newKeySet();
        final ConcurrentHashMap<Long, Integer> waiting = new ConcurrentHashMap<>();
        /** 本次运行里已经因“路面不在”补铺过一次的（区块,道路），避免误判时反复补铺。 */
        final Set<Long> healedOnce = ConcurrentHashMap.newKeySet();
        volatile boolean enabled;
        volatile boolean dirty;
        int ticks;
        long placedCount;
        long healedCount;
        long processedCount;
        long unloadedCount;
        long noPlanCount;
        long allRecordedCount;
        long neighbourWaitCount;
    }

    private static boolean isOverworld(ServerLevel level) {
        return level != null && Level.OVERWORLD.equals(level.dimension());
    }

    private static State state(ServerLevel level) {
        return STATES.computeIfAbsent(level, ignored -> new State());
    }

    private static Path file(ServerLevel level) {
        return FileStoragePathResolver.categoryRoot(level, CATEGORY).resolve(FILE_NAME);
    }

    /** 一条道路在计划里的稳定标识。 */
    static long roadKey(RoadChunkSlice slice) {
        RoadData data = slice.road();
        long key = 31L * (31L * data.ownerA2dKey() + data.ownerB2dKey()) + data.width();
        List<RoadSegmentPlacement> segs = data.roadSegmentList();
        if (segs != null && !segs.isEmpty()) {
            key = 31L * key + segs.get(0).middlePos().asLong();
            key = 31L * key + segs.size();
        }
        return key;
    }

    private static boolean contains(long[] keys, long key) {
        if (keys == null) return false;
        for (long k : keys) {
            if (k == key) return true;
        }
        return false;
    }

    /** 服务器启动时调用一次。{@code newWorld} 为真表示这是尚未规划过道路的新世界。 */
    public static void init(ServerLevel level, boolean newWorld) {
        if (!isOverworld(level)) return;
        State st = state(level);
        if (!FLAG_ENABLED) {
            st.enabled = false;
            return;
        }
        Path path = file(level);
        boolean legacy = false;
        if (Files.isRegularFile(path)) {
            try (DataInputStream in = new DataInputStream(Files.newInputStream(path))) {
                if (in.readInt() == MAGIC) {
                    int count = in.readInt();
                    if (count < 0) {
                        legacy = true;
                    } else {
                        for (int i = 0; i < count; i++) {
                            long chunk = in.readLong();
                            int n = in.readInt();
                            long[] keys = new long[n];
                            for (int k = 0; k < n; k++) keys[k] = in.readLong();
                            st.applied.merge(chunk, keys, RoadRetrofitService::union);
                        }
                    }
                } else {
                    legacy = true;
                }
            } catch (IOException e) {
                LOGGER.warn("读取补铺记录失败，本次不启用补铺", e);
                legacy = true;
            }
        } else if (newWorld) {
            st.dirty = true;
        } else {
            legacy = true;
            writeLegacyMarker(path);
        }
        st.enabled = !legacy;
        LOGGER.info("道路补铺: {} (已记录区块 {})", st.enabled ? "启用" : "关闭（旧世界或读取失败）", st.applied.size());
        if (st.enabled && st.dirty) save(level, st);
    }

    private static long[] union(long[] a, long[] b) {
        long[] out = Arrays.copyOf(a, a.length + b.length);
        int n = a.length;
        for (long k : b) {
            if (!contains(a, k)) out[n++] = k;
        }
        return n == out.length ? out : Arrays.copyOf(out, n);
    }

    private static void writeLegacyMarker(Path path) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeInt(MAGIC);
                out.writeInt(-1);
            }
            FileStorageIO.writeBytesAtomic(path, bytes.toByteArray());
        } catch (IOException e) {
            LOGGER.warn("写入补铺旧世界标记失败", e);
        }
    }

    private static void save(ServerLevel level, State st) {
        try {
            HashMap<Long, long[]> snapshot = new HashMap<>(st.applied);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(8 + snapshot.size() * 24);
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeInt(MAGIC);
                out.writeInt(snapshot.size());
                for (Map.Entry<Long, long[]> e : snapshot.entrySet()) {
                    out.writeLong(e.getKey());
                    long[] keys = e.getValue();
                    out.writeInt(keys.length);
                    for (long k : keys) out.writeLong(k);
                }
            }
            FileStorageIO.writeBytesAtomic(file(level), bytes.toByteArray());
            st.dirty = false;
        } catch (IOException e) {
            LOGGER.warn("保存补铺记录失败", e);
        }
    }

    /** 由 {@link PathFeature} 在为区块铺设若干道路后调用（生成线程或补铺）。 */
    static void markApplied(ServerLevel level, ChunkPos pos, long[] roadKeys) {
        if (!isOverworld(level) || pos == null || roadKeys == null || roadKeys.length == 0) return;
        State st = state(level);
        st.applied.merge(pos.toLong(), roadKeys, RoadRetrofitService::union);
        st.dirty = true;
    }

    /** 区块变为完整区块时调用。 */
    public static void onChunkLoaded(ServerLevel level, ChunkPos pos) {
        if (!isOverworld(level) || pos == null) return;
        State st = STATES.get(level);
        if (st == null || !st.enabled) return;
        enqueue(st, pos.toLong());
    }

    private static void enqueue(State st, long key) {
        if (st.queue.size() >= MAX_QUEUE) return;
        if (st.queued.add(key)) st.queue.add(key);
    }

    /** 每个服务端 tick 调用：在时间预算内处理队列。 */
    public static void tick(ServerLevel level) {
        if (!isOverworld(level)) return;
        State st = STATES.get(level);
        if (st == null || !st.enabled) return;
        st.ticks++;
        if (st.dirty && st.ticks % SAVE_INTERVAL_TICKS == 0) save(level, st);
        if (st.ticks % RETRY_INTERVAL_TICKS == 0 && !st.waiting.isEmpty()) {
            for (Long key : new ArrayList<>(st.waiting.keySet())) {
                enqueue(st, key);
            }
        }
        if (st.queue.isEmpty()) return;
        ModConfig cfg = ConfigService.get();
        if (cfg == null || !cfg.roadAppearance().roadsEnabled()) return;
        long start = System.nanoTime();
        Long key;
        while (System.nanoTime() - start < TICK_BUDGET_NANOS && (key = st.queue.poll()) != null) {
            st.queued.remove(key);
            process(level, st, key, cfg);
        }
    }

    private static void process(ServerLevel level, State st, long key, ModConfig cfg) {
        st.processedCount++;
        int cx = ChunkPos.getX(key);
        int cz = ChunkPos.getZ(key);
        var source = level.getChunkSource();
        if (source.getChunkNow(cx, cz) == null) {
            st.unloadedCount++;
            st.waiting.remove(key);
            return;
        }
        ChunkPos pos = new ChunkPos(cx, cz);
        RoadChunkPlan plan = RoadWorldgenPlanCache.get(level, pos, cfg);
        if (plan.slices().isEmpty()) {
            st.noPlanCount++;
            st.waiting.remove(key);
            return;
        }
        long[] done = st.applied.get(key);
        // 先找出需要补铺的道路：没有记录的，或者有记录但路面检测不到的。
        ArrayList<Long> needed = new ArrayList<>();
        int healed = 0;
        for (RoadChunkSlice slice : plan.slices()) {
            long roadKey = roadKey(slice);
            if (!contains(done, roadKey)) {
                needed.add(roadKey);
            } else if (looksMissing(level, pos, slice, cfg)
                    && st.healedOnce.add(31L * key + roadKey)) {
                needed.add(roadKey);
                healed++;
            }
        }
        if (needed.isEmpty()) {
            st.allRecordedCount++;
            st.waiting.remove(key);
            return;
        }
        // 道路宽度与装饰会越过区块边界；邻居没载入时写入会同步触发区块生成，所以要等 3×3 都已载入。
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (source.getChunkNow(cx + dx, cz + dz) == null) {
                    // 不放弃：邻居之后载入（玩家走近）时会被周期重试捡起；区块自己卸载时才移出。
                    st.neighbourWaitCount++;
                    if (st.waiting.size() < MAX_WAITING) st.waiting.merge(key, 1, Integer::sum);
                    return;
                }
            }
        }
        st.waiting.remove(key);
        try {
            RandomSource random = RandomSource.create(level.getSeed() ^ key);
            Set<Long> wanted = Set.copyOf(needed);
            PathFeature.placeChunk(level, level, pos, random, slice -> wanted.contains(roadKey(slice)));
            st.placedCount++;
            st.healedCount += healed;
            SignTextService.onChunkReady(level, pos);
        } catch (Throwable failure) {
            LOGGER.warn("补铺道路失败 chunk={}", pos, failure);
            long[] keys = new long[needed.size()];
            for (int i = 0; i < keys.length; i++) keys[i] = needed.get(i);
            markApplied(level, pos, keys);
        }
    }

    /**
     * 抽查该道路在本区块内的几个中心点：路面应当是道路材料。只检查普通路面（type 0），
     * 并跳过桥段和被跳过的段；抽查点全部不是道路材料才算“路面不在”。
     */
    private static boolean looksMissing(ServerLevel level, ChunkPos pos, RoadChunkSlice slice, ModConfig cfg) {
        RoadData data = slice.road();
        if (data.roadType() != 0) return false;
        List<BlockState> materials = data.materials();
        List<RoadSegmentPlacement> segs = data.roadSegmentList();
        if (materials == null || materials.isEmpty() || segs == null || segs.size() < 5) return false;
        List<BlockPos> middles = segs.stream().map(RoadSegmentPlacement::middlePos).toList();
        BridgeRangeCalculator.RangeResult ranges = BridgeRangeCalculator.compute(middles, data.spans(), cfg);
        int sampled = 0;
        int step = Math.max(1, slice.segmentCount() / 3);
        for (int local = 0; local < slice.segmentCount() && sampled < 3; local += step) {
            int i = slice.segmentIndexAt(local);
            if (i < 8 || i >= segs.size() - 8) continue;
            if (ranges.isBridge()[i] || ranges.skipSegments()[i]) continue;
            BlockPos m = middles.get(i);
            if ((m.getX() >> 4) != pos.x || (m.getZ() >> 4) != pos.z) continue;
            if (StructureAvoidanceService.shouldAvoid(level, m)) continue;
            List<Integer> targetY = data.targetY();
            // 路面在计划高度附近（平滑可能偏差 1–2 格）；不用高度图，免得被路上方的建筑/桥误导。
            int plannedY = targetY != null && i < targetY.size()
                    ? targetY.get(i)
                    : level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, m.getX(), m.getZ());
            sampled++;
            List<BlockState> slabs = data.slabMaterials();
            for (int y = plannedY - 2; y <= plannedY; y++) {
                BlockState state = level.getBlockState(new BlockPos(m.getX(), y, m.getZ()));
                if (materials.contains(state)) return false;
                if (slabs != null && slabs.stream().anyMatch(sl -> sl.getBlock() == state.getBlock())) return false;
            }
        }
        return sampled >= 2;
    }

    /**
     * 诊断：以 (chunkX, chunkZ) 为中心的 9×9 区块图。R = 有道路计划且全部已铺设，r = 有道路没有铺设记录，
     * M = 有记录但抽查路面不在，. = 无计划，_ = 未载入。北在上。
     */
    public static List<String> describeAround(ServerLevel level, int chunkX, int chunkZ) {
        ArrayList<String> out = new ArrayList<>();
        State st = level == null ? null : STATES.get(level);
        ModConfig cfg = ConfigService.get();
        if (st == null || cfg == null) {
            out.add("retrofit: not initialised");
            return out;
        }
        long key = ChunkPos.asLong(chunkX, chunkZ);
        out.add("chunk " + chunkX + "," + chunkZ + ": retrofit=" + (st.enabled ? "on" : "off")
                + " recorded roads=" + (st.applied.get(key) == null ? 0 : st.applied.get(key).length)
                + " queued=" + st.queued.contains(key) + " waiting=" + st.waiting.getOrDefault(key, 0));
        for (int dz = -4; dz <= 4; dz++) {
            StringBuilder row = new StringBuilder();
            for (int dx = -4; dx <= 4; dx++) {
                int x = chunkX + dx;
                int z = chunkZ + dz;
                if (level.getChunkSource().getChunkNow(x, z) == null) {
                    row.append('_');
                    continue;
                }
                ChunkPos cp = new ChunkPos(x, z);
                RoadChunkPlan plan = RoadWorldgenPlanCache.get(level, cp, cfg);
                if (plan.slices().isEmpty()) {
                    row.append('.');
                    continue;
                }
                long[] done = st.applied.get(cp.toLong());
                char c = 'R';
                for (RoadChunkSlice slice : plan.slices()) {
                    if (!contains(done, roadKey(slice))) {
                        c = 'r';
                        break;
                    }
                    if (looksMissing(level, cp, slice, cfg)) c = 'M';
                }
                row.append(c);
            }
            out.add(row.toString());
        }
        describeSlices(level, new ChunkPos(chunkX, chunkZ), cfg, out);
        return out;
    }

    private static void describeSlices(ServerLevel level, ChunkPos pos, ModConfig cfg, List<String> out) {
        RoadChunkPlan plan = RoadWorldgenPlanCache.get(level, pos, cfg);
        out.add("slices=" + plan.slices().size() + " densityStamp=" + (plan.densityStamp().isEmpty() ? "empty" : "set"));
        int shown = 0;
        for (RoadChunkSlice slice : plan.slices()) {
            if (shown++ >= 2) break;
            RoadData data = slice.road();
            List<RoadSegmentPlacement> segs = data.roadSegmentList();
            if (segs == null) continue;
            List<Integer> targetY = data.targetY();
            List<BlockPos> middles = segs.stream().map(RoadSegmentPlacement::middlePos).toList();
            BridgeRangeCalculator.RangeResult ranges = BridgeRangeCalculator.compute(middles, data.spans(), cfg);
            int inChunk = 0;
            int avoided = 0;
            int bridges = 0;
            int skipped = 0;
            for (int local = 0; local < slice.segmentCount(); local++) {
                int i = slice.segmentIndexAt(local);
                if (i < 0 || i >= segs.size()) continue;
                BlockPos middle = segs.get(i).middlePos();
                if ((middle.getX() >> 4) != pos.x || (middle.getZ() >> 4) != pos.z) continue;
                inChunk++;
                if (StructureAvoidanceService.shouldAvoid(level, middle)) avoided++;
                if (ranges.isBridge()[i]) bridges++;
                if (ranges.skipSegments()[i]) skipped++;
            }
            out.add("road type=" + data.roadType() + " width=" + data.width() + " segments here=" + inChunk
                    + " avoided by structure=" + avoided + " bridge=" + bridges + " skipped=" + skipped);
            if (slice.segmentCount() == 0) continue;
            int i = slice.segmentIndexAt(slice.segmentCount() / 2);
            if (i < 0 || i >= segs.size()) continue;
            BlockPos m = segs.get(i).middlePos();
            int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, m.getX(), m.getZ());
            Integer plannedY = targetY != null && i < targetY.size() ? targetY.get(i) : null;
            BlockState top = level.getBlockState(new BlockPos(m.getX(), surface - 1, m.getZ()));
            out.add(" mid seg " + i + " @" + m.getX() + "," + m.getZ() + " surfaceY=" + surface + " plannedY=" + plannedY
                    + " top=" + BuiltInRegistries.BLOCK.getKey(top.getBlock()));
        }
    }

    /**
     * 诊断：忽略记录，立即对该区块的全部道路再铺一次，并报告铺设前后表面方块有多少列发生变化。
     */
    public static List<String> repave(ServerLevel level, ChunkPos pos) {
        ArrayList<String> out = new ArrayList<>();
        ModConfig cfg = ConfigService.get();
        if (level == null || pos == null || cfg == null) return out;
        var source = level.getChunkSource();
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (source.getChunkNow(pos.x + dx, pos.z + dz) == null) {
                    out.add("repave: neighbour chunk " + (pos.x + dx) + "," + (pos.z + dz) + " is not loaded");
                    return out;
                }
            }
        }
        RoadChunkPlan plan = RoadWorldgenPlanCache.get(level, pos, cfg);
        if (plan.slices().isEmpty()) {
            out.add("repave: no road plan in this chunk");
            return out;
        }
        String[] before = surfaceIds(level, pos);
        Predicate<RoadChunkSlice> all = slice -> true;
        boolean placed = PathFeature.placeChunk(level, level, pos, RandomSource.create(level.getSeed() ^ pos.toLong()), all);
        String[] after = surfaceIds(level, pos);
        int changed = 0;
        for (int i = 0; i < before.length; i++) {
            if (!before[i].equals(after[i])) changed++;
        }
        out.add("repave: placeChunk returned " + placed + ", surface columns changed = " + changed + " of " + before.length);
        return out;
    }

    private static String[] surfaceIds(ServerLevel level, ChunkPos pos) {
        String[] ids = new String[256];
        for (int dz = 0; dz < 16; dz++) {
            for (int dx = 0; dx < 16; dx++) {
                int x = pos.getMinBlockX() + dx;
                int z = pos.getMinBlockZ() + dz;
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                ids[dz * 16 + dx] = y + ":" + BuiltInRegistries.BLOCK.getKey(level.getBlockState(new BlockPos(x, y, z)).getBlock());
            }
        }
        return ids;
    }

    /** 服务器停止时保存并释放。 */
    public static void onServerStopping(ServerLevel level) {
        if (!isOverworld(level)) return;
        State st = STATES.remove(level);
        if (st != null && st.enabled && st.dirty) save(level, st);
    }

    /** 供状态命令使用。 */
    public static List<String> statusLines(ServerLevel level) {
        State st = level == null ? null : STATES.get(level);
        if (st == null) return List.of("retrofit: not initialised");
        return List.of("retrofit: " + (st.enabled ? "on" : "off") + ", chunks with roads recorded=" + st.applied.size()
                + ", queued=" + st.queue.size() + ", waiting=" + st.waiting.size()
                + ", repaved=" + st.placedCount + " (of which missing-surface heals=" + st.healedCount + ")"
                + ", checked=" + st.processedCount + " [unloaded=" + st.unloadedCount + " no-plan=" + st.noPlanCount
                + " all-recorded=" + st.allRecordedCount + " neighbours-missing=" + st.neighbourWaitCount + "]");
    }

    private static final class Listener implements RoadChangeListener {
        @Override
        public void onChunksChanged(ServerLevel level, Collection<Long> chunkKeys) {
            if (!isOverworld(level) || chunkKeys == null) return;
            State st = STATES.get(level);
            if (st == null || !st.enabled) return;
            for (long key : chunkKeys) {
                enqueue(st, key);
            }
        }

        @Override
        public void onPlansInvalidated(ServerLevel level) {
        }

        @Override
        public void onLevelCleared(ServerLevel level) {
            if (level != null) STATES.remove(level);
        }

        @Override
        public void onAllCleared() {
            STATES.clear();
        }
    }
}
