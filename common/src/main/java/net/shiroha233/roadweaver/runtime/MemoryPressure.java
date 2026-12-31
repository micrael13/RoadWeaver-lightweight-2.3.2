package net.shiroha233.roadweaver.runtime;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 低内存保护：读取最近一次 GC 之后老年代的存活量（而不是含垃圾的瞬时用量），
 * 超过堆上限的一定比例（85%，更低会被整合包自身常驻内存误触发）时视为内存紧张，纯显示/预取类后台工作应让路。
 */
public final class MemoryPressure {
    private MemoryPressure() {}

    /** 老年代 GC 后存活量占最大堆的比例，达到该值即视为紧张（低内存模式更早让路）。 */
    private static final double HIGH_RATIO = LowMemoryMode.enabled() ? 0.80 : 0.85;
    private static final long RELIEVE_COOLDOWN_MS = 15_000L;
    private static final long GC_COOLDOWN_MS = 30_000L;
    private static final List<Runnable> RELIEVERS = new CopyOnWriteArrayList<>();
    private static volatile long lastRelieveMs = 0L;
    private static volatile long lastGcMs = 0L;
    private static final long REFRESH_MS = 2_000L;
    private static final long MAX_HEAP = Runtime.getRuntime().maxMemory();

    private static volatile long lastCheckMs = 0L;
    private static volatile boolean high = false;

    /** 是否内存紧张。结果缓存 2 秒，调用开销可忽略。 */
    public static boolean isHigh() {
        long now = System.currentTimeMillis();
        if (now - lastCheckMs < REFRESH_MS) return high;
        lastCheckMs = now;
        high = compute();
        return high;
    }

    /** 注册“释放缓存”回调（只应清理可重建的缓存）。 */
    public static void addReliever(Runnable reliever) {
        if (reliever != null) RELIEVERS.add(reliever);
    }

    /** 释放可重建的缓存；有冷却时间。低内存模式下内存仍紧张时额外建议一次 GC。 */
    public static void relieve(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastRelieveMs < RELIEVE_COOLDOWN_MS) return;
        lastRelieveMs = now;
        for (Runnable r : RELIEVERS) {
            try { r.run(); } catch (Throwable ignored) {}
        }
        if (LowMemoryMode.enabled() && now - lastGcMs >= GC_COOLDOWN_MS) {
            lastGcMs = now;
            System.gc();
        }
        lastCheckMs = 0L;
    }

    /**
     * 仅低内存模式生效：后台规划线程在内存紧张时先释放缓存并等待回落（最长 maxWaitMs），
     * 把空间留给区块生成与网络收发。其它机器上什么都不做。
     */
    public static void awaitRoom(long maxWaitMs) {
        if (!LowMemoryMode.enabled() || !isHigh()) return;
        relieve(false);
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (isHigh() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(250L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 后台线程捕获到 OutOfMemoryError 时调用：立刻释放缓存。 */
    public static void onOutOfMemory() {
        relieve(true);
    }

    /** 最大堆（MiB），用于按硬件缩放缓存容量。 */
    public static long maxHeapMb() {
        return MAX_HEAP / (1024L * 1024L);
    }

    /** 低内存机器（最大堆 ≤ 4.5 GiB）。 */
    public static boolean isLimitedHeap() {
        return maxHeapMb() <= 4608L;
    }

    /** 供性能摘要输出。 */
    public static String describe() {
        long used = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024L * 1024L);
        return "heap_used_mb=" + used + " heap_max_mb=" + maxHeapMb() + " pressure_high=" + isHigh();
    }

    private static boolean compute() {
        try {
            long live = 0L;
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getType() != MemoryType.HEAP) continue;
                String name = pool.getName();
                if (!name.contains("Old") && !name.contains("Tenured")) continue;
                var usage = pool.getCollectionUsage();
                if (usage != null) live += Math.max(0L, usage.getUsed());
            }
            return MAX_HEAP > 0 && live > MAX_HEAP * HIGH_RATIO;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
