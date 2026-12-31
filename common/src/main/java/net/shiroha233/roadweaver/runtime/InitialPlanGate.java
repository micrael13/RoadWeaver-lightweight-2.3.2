package net.shiroha233.roadweaver.runtime;

/**
 * 后台初始规划正在运行时为 true。此时动态规划应等待，避免两边同时规划出重复的连接。
 */
public final class InitialPlanGate {
    private static volatile boolean running;

    private InitialPlanGate() {}

    public static boolean isRunning() {
        return running;
    }

    public static void setRunning(boolean value) {
        running = value;
    }
}
