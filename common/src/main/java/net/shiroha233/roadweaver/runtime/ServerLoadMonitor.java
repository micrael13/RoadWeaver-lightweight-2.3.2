package net.shiroha233.roadweaver.runtime;

/**
 * 服务器线程负载：由平台层每个 tick 报告间隔。后台采样线程据此在服务器卡顿时让出 CPU。
 */
public final class ServerLoadMonitor {
    private static final double BUSY_TICK_MS = 80.0;
    private static final long NO_TICK_NANOS = 200_000_000L;

    private static volatile double smoothedIntervalMs = 0.0;
    private static volatile long lastReportNanos = 0L;

    private ServerLoadMonitor() {}

    public static void report(double intervalMs) {
        smoothedIntervalMs = smoothedIntervalMs * 0.9 + intervalMs * 0.1;
        lastReportNanos = System.nanoTime();
    }

    /** 平滑 tick 间隔过大，或已有 200 ms 没有 tick（正在卡死或游戏暂停）。 */
    public static boolean isStalled() {
        if (smoothedIntervalMs > BUSY_TICK_MS) return true;
        long last = lastReportNanos;
        return last != 0L && System.nanoTime() - last > NO_TICK_NANOS;
    }
}
