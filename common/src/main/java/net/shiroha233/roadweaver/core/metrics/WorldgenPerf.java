package net.shiroha233.roadweaver.core.metrics;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

/**
 * 世界生成热路径的轻量性能探针（仅用于测量，不影响任何生成行为）。
 *
 * <p>默认关闭，通过 JVM 参数 {@code -Droadweaver.perf=true} 开启。关闭时每个探针只有一次
 * volatile 读取，不调用 {@link System#nanoTime()}、不分配对象。所有方法都不会抛出异常。
 *
 * <p>分位数来自 1/4 倍频程的对数直方图，是桶上界估计，误差不超过约 25%，仅用于比较，
 * 不是精确值。
 */
public final class WorldgenPerf {
    /** 被计时的代码段。 */
    public enum Timer {
        PLAN_CACHE_GET("plan_cache_get"),
        PLAN_CACHE_MISS_COMPILE("plan_cache_miss_compile"),
        PLAN_QUERY_RECT("plan_query_rect"),
        PLAN_COMPILE("plan_compile"),
        BEARDIFIER_HOOK("beardifier_hook"),
        PATH_FEATURE_PLACE("path_feature_place"),
        PF_BRIDGE_RANGES("pf_bridge_ranges"),
        PF_HEIGHT_PROFILE("pf_height_profile"),
        PF_SEGMENT_LOOP("pf_segment_loop"),
        PF_DECORATIONS("pf_decorations"),
        DYN_PLAN_ROUND("dyn_plan_round"),
        STAGE_COARSE_SAMPLE("stage_coarse_sample"),
        STAGE_COARSE_PATH("stage_coarse_path"),
        STAGE_EXACT_SAMPLE("stage_exact_sample"),
        STAGE_EXACT_PATH("stage_exact_path");

        private final String label;

        Timer(String label) {
            this.label = label;
        }
    }

    /** 事件与规模计数器。 */
    public enum Counter {
        PLAN_HITS("plan_cache_hits"),
        PLAN_MISSES("plan_cache_misses"),
        PLAN_RETRIES("plan_cache_retries"),
        PLAN_COMPILE_FAILURES("plan_compile_failures"),
        COMPILER_ROADS_SCANNED("compiler_roads_scanned"),
        COMPILER_SEGMENTS_SCANNED("compiler_segments_scanned"),
        COMPILER_SLICES_EMITTED("compiler_slices_emitted"),
        PF_SLICES("pf_slices_processed"),
        PF_ROAD_SEGMENTS_TOTAL("pf_road_segments_total"),
        PF_SLICE_SEGMENTS("pf_slice_segments_handled"),
        DYN_PLAN_STARTED("dyn_plan_started"),
        DYN_SKIP_BACKLOG("dyn_skip_backlog"),
        DYN_SKIP_BUSY("dyn_skip_server_busy"),
        DYN_SKIP_MEMORY("dyn_skip_memory"),
        DYN_SKIP_DUTY("dyn_skip_duty_cycle"),
        EXACT_COLS_MEMORY_HIT("exact_cols_memory_hit"),
        EXACT_COLS_STORE_HIT("exact_cols_store_hit"),
        EXACT_COLS_FRESH("exact_cols_fresh");

        private final String label;

        Counter(String label) {
            this.label = label;
        }
    }

    private static final int BUCKETS = 256;
    private static final Timer[] TIMERS = Timer.values();
    private static final Counter[] COUNTERS = Counter.values();

    private static final LongAdder[] TIMER_COUNT = adders(TIMERS.length);
    private static final LongAdder[] TIMER_TOTAL_NS = adders(TIMERS.length);
    private static final LongAccumulator[] TIMER_MAX_NS = maxAccumulators(TIMERS.length);
    private static final AtomicLongArray[] TIMER_HIST = histograms(TIMERS.length);
    private static final LongAdder[] COUNTER_VALUES = adders(COUNTERS.length);

    private static volatile boolean enabled = Boolean.getBoolean("roadweaver.perf");
    private static volatile long windowStartNs = System.nanoTime();

    private WorldgenPerf() {
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
        if (value) {
            windowStartNs = System.nanoTime();
        }
    }

    /** 返回计时起点；关闭时返回 0，{@link #stop} 会忽略 0。 */
    public static long start() {
        if (!enabled) {
            return 0L;
        }
        long now = System.nanoTime();
        return now == 0L ? 1L : now;
    }

    public static void stop(Timer timer, long startToken) {
        if (startToken == 0L || timer == null) {
            return;
        }
        long elapsed = System.nanoTime() - startToken;
        if (elapsed < 0L) {
            elapsed = 0L;
        }
        int id = timer.ordinal();
        TIMER_COUNT[id].increment();
        TIMER_TOTAL_NS[id].add(elapsed);
        TIMER_MAX_NS[id].accumulate(elapsed);
        TIMER_HIST[id].incrementAndGet(bucketOf(elapsed));
    }

    public static void count(Counter counter) {
        if (enabled && counter != null) {
            COUNTER_VALUES[counter.ordinal()].increment();
        }
    }

    public static void add(Counter counter, long amount) {
        if (enabled && counter != null && amount != 0L) {
            COUNTER_VALUES[counter.ordinal()].add(amount);
        }
    }

    public static void reset() {
        for (int i = 0; i < TIMERS.length; i++) {
            TIMER_COUNT[i].reset();
            TIMER_TOTAL_NS[i].reset();
            TIMER_MAX_NS[i].reset();
            AtomicLongArray hist = TIMER_HIST[i];
            for (int b = 0; b < BUCKETS; b++) {
                hist.set(b, 0L);
            }
        }
        for (LongAdder value : COUNTER_VALUES) {
            value.reset();
        }
        windowStartNs = System.nanoTime();
    }

    public static long counterValue(Counter counter) {
        return COUNTER_VALUES[counter.ordinal()].sum();
    }

    public static long timerCount(Timer timer) {
        return TIMER_COUNT[timer.ordinal()].sum();
    }

    /** 估计的分位数（纳秒），样本为空时返回 0。{@code quantile} 取值 (0,1]。 */
    public static long quantileNs(Timer timer, double quantile) {
        AtomicLongArray hist = TIMER_HIST[timer.ordinal()];
        long total = 0L;
        for (int b = 0; b < BUCKETS; b++) {
            total += hist.get(b);
        }
        if (total == 0L) {
            return 0L;
        }
        long target = Math.max(1L, (long) Math.ceil(total * quantile));
        long seen = 0L;
        for (int b = 0; b < BUCKETS; b++) {
            seen += hist.get(b);
            if (seen >= target) {
                return bucketUpperBoundNs(b);
            }
        }
        return bucketUpperBoundNs(BUCKETS - 1);
    }

    /**
     * 生成多行文本摘要。{@code extraGauges} 由上层传入（例如线程池积压），避免 core 依赖上层。
     */
    public static String dump(String extraGauges) {
        StringBuilder out = new StringBuilder(1024);
        double windowSec = (System.nanoTime() - windowStartNs) / 1.0e9;
        out.append(String.format(Locale.ROOT, "[RoadWeaver perf] enabled=%s window=%.1fs%n", enabled, windowSec));
        out.append(String.format(Locale.ROOT, "%-26s %9s %10s %9s %9s %9s %9s%n",
                "timer", "count", "total_ms", "mean_us", "p50_us~", "p95_us~", "max_us"));
        for (Timer timer : TIMERS) {
            long count = TIMER_COUNT[timer.ordinal()].sum();
            if (count == 0L) {
                continue;
            }
            long total = TIMER_TOTAL_NS[timer.ordinal()].sum();
            out.append(String.format(Locale.ROOT, "%-26s %9d %10.1f %9.1f %9.1f %9.1f %9.1f%n",
                    timer.label, count, total / 1.0e6, total / 1.0e3 / count,
                    quantileNs(timer, 0.50) / 1.0e3, quantileNs(timer, 0.95) / 1.0e3,
                    TIMER_MAX_NS[timer.ordinal()].get() / 1.0e3));
        }
        for (Counter counter : COUNTERS) {
            long value = COUNTER_VALUES[counter.ordinal()].sum();
            if (value != 0L) {
                out.append(String.format(Locale.ROOT, "%-28s %d%n", counter.label, value));
            }
        }
        appendDerived(out);
        if (extraGauges != null && !extraGauges.isEmpty()) {
            out.append(extraGauges).append(System.lineSeparator());
        }
        return out.toString();
    }

    private static void appendDerived(StringBuilder out) {
        long hits = counterValue(Counter.PLAN_HITS);
        long misses = counterValue(Counter.PLAN_MISSES);
        if (hits + misses > 0L) {
            out.append(String.format(Locale.ROOT, "derived plan_cache_hit_rate     %.1f%%%n",
                    100.0 * hits / (hits + misses)));
        }
        long compiles = timerCount(Timer.PLAN_COMPILE);
        if (compiles > 0L) {
            out.append(String.format(Locale.ROOT, "derived segments_scanned/compile %.1f%n",
                    counterValue(Counter.COMPILER_SEGMENTS_SCANNED) / (double) compiles));
        }
        long mem = counterValue(Counter.EXACT_COLS_MEMORY_HIT);
        long store = counterValue(Counter.EXACT_COLS_STORE_HIT);
        long fresh = counterValue(Counter.EXACT_COLS_FRESH);
        if (mem + store + fresh > 0L) {
            out.append(String.format(Locale.ROOT,
                    "derived exact_columns memory=%.1f%% store=%.1f%% fresh=%.1f%% (total %d)%n",
                    100.0 * mem / (mem + store + fresh), 100.0 * store / (mem + store + fresh),
                    100.0 * fresh / (mem + store + fresh), mem + store + fresh));
        }
        long handled = counterValue(Counter.PF_SLICE_SEGMENTS);
        long roadTotal = counterValue(Counter.PF_ROAD_SEGMENTS_TOTAL);
        if (handled > 0L) {
            out.append(String.format(Locale.ROOT, "derived pf_road_segments/slice_segments %.1fx%n",
                    roadTotal / (double) handled));
        }
    }

    static int bucketOf(long ns) {
        if (ns < 4L) {
            return (int) Math.max(0L, ns);
        }
        int high = 63 - Long.numberOfLeadingZeros(ns);
        int fraction = (int) ((ns >> (high - 2)) & 3L);
        return Math.min(BUCKETS - 1, high * 4 + fraction);
    }

    static long bucketUpperBoundNs(int bucket) {
        if (bucket < 4) {
            return bucket;
        }
        int high = bucket / 4;
        int fraction = bucket % 4;
        return ((long) (4 + fraction + 1)) << (high - 2);
    }

    private static LongAdder[] adders(int size) {
        LongAdder[] array = new LongAdder[size];
        for (int i = 0; i < size; i++) {
            array[i] = new LongAdder();
        }
        return array;
    }

    private static LongAccumulator[] maxAccumulators(int size) {
        LongAccumulator[] array = new LongAccumulator[size];
        for (int i = 0; i < size; i++) {
            array[i] = new LongAccumulator(Math::max, 0L);
        }
        return array;
    }

    private static AtomicLongArray[] histograms(int size) {
        AtomicLongArray[] array = new AtomicLongArray[size];
        for (int i = 0; i < size; i++) {
            array[i] = new AtomicLongArray(BUCKETS);
        }
        return array;
    }
}
