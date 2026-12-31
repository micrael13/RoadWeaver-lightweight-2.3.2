package net.shiroha233.roadweaver.runtime;

/**
 * 低内存模式：最大堆 ≤ 3.5 GiB 时自动开启（{@code -Droadweaver.lowMemory=true/false} 可强制开/关）。
 * 目标不是更快，而是让 RoadWeaver 在极小堆里占用尽量少、必要时主动让路，避免把服务器推到 OutOfMemoryError。
 */
public final class LowMemoryMode {
    private LowMemoryMode() {}

    private static final long AUTO_THRESHOLD_MB = 3584L;
    private static final boolean ENABLED = resolve();

    private static boolean resolve() {
        String forced = System.getProperty("roadweaver.lowMemory");
        if ("true".equalsIgnoreCase(forced)) return true;
        if ("false".equalsIgnoreCase(forced)) return false;
        return Runtime.getRuntime().maxMemory() / (1024L * 1024L) <= AUTO_THRESHOLD_MB;
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /** 低内存模式取 low，否则取 normal。 */
    public static int pick(int normal, int low) {
        return ENABLED ? low : normal;
    }

    /** 低内存模式下把半径限制在 cap 以内。 */
    public static int capRadius(int radius, int cap) {
        return ENABLED ? Math.min(radius, cap) : radius;
    }
}
