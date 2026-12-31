package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 去除冗余连接：若一条新连接的两端已经能通过现有道路网络绕行，且绕行距离不超过直线距离的
 * {@value #STRETCH} 倍，就不再为它单独修一条平行的道路（贪心 spanner，由短到长逐条判断）。
 *
 * <p>动态规划每次只看一个窗口内的点，新增村庄会改变 Delaunay/RNG 的结果，从而产生
 * “A–C 已可经 A–B–C 到达，却又新增 A–C”的重复道路，这里在规划地形之前把它们过滤掉。</p>
 */
final class RedundantEdgeFilter {
    /** 允许的绕行系数：现有网络中的最短路径 ≤ 直线距离 × STRETCH 即视为已连通。 */
    static final double STRETCH = 1.6;

    private RedundantEdgeFilter() {}

    private record Arc(long to, double length) {}

    private record Item(long node, double dist) {}

    static List<StructureConnection> filter(List<StructureConnection> existing, List<StructureConnection> candidates) {
        if (candidates == null || candidates.isEmpty()) return candidates == null ? List.of() : candidates;
        Map<Long, List<Arc>> graph = new HashMap<>();
        if (existing != null) {
            for (StructureConnection c : existing) {
                if (c != null) addEdge(graph, c.from(), c.to());
            }
        }
        List<StructureConnection> byLength = new ArrayList<>(candidates);
        byLength.sort((a, b) -> Double.compare(length(a), length(b)));
        Set<StructureConnection> accepted = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (StructureConnection c : byLength) {
            double direct = length(c);
            long from = key(c.from());
            long to = key(c.to());
            if (from == to) continue;
            if (direct > 0.0 && shortest(graph, from, to, direct * STRETCH) <= direct * STRETCH) {
                continue;
            }
            accepted.add(c);
            addEdge(graph, c.from(), c.to());
        }
        ArrayList<StructureConnection> out = new ArrayList<>(accepted.size());
        for (StructureConnection c : candidates) {
            if (accepted.contains(c)) out.add(c);
        }
        return out;
    }

    private static double shortest(Map<Long, List<Arc>> graph,
                                   long from, long to, double limit) {
        if (!graph.containsKey(from) || !graph.containsKey(to)) return Double.POSITIVE_INFINITY;
        Map<Long, Double> best = new HashMap<>();
        PriorityQueue<Item> queue = new PriorityQueue<>((a, b) -> Double.compare(a.dist(), b.dist()));
        best.put(from, 0.0);
        queue.add(new Item(from, 0.0));
        Set<Long> done = new HashSet<>();
        while (!queue.isEmpty()) {
            Item cur = queue.poll();
            if (cur.dist() > limit) break;
            if (!done.add(cur.node())) continue;
            if (cur.node() == to) return cur.dist();
            for (Arc arc : graph.getOrDefault(cur.node(), List.of())) {
                double next = cur.dist() + arc.length();
                if (next > limit) continue;
                Double known = best.get(arc.to());
                if (known == null || next < known) {
                    best.put(arc.to(), next);
                    queue.add(new Item(arc.to(), next));
                }
            }
        }
        return Double.POSITIVE_INFINITY;
    }

    private static void addEdge(Map<Long, List<Arc>> graph, BlockPos a, BlockPos b) {
        long ka = key(a);
        long kb = key(b);
        if (ka == kb) return;
        double len = Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
        graph.computeIfAbsent(ka, k -> new ArrayList<>()).add(new Arc(kb, len));
        graph.computeIfAbsent(kb, k -> new ArrayList<>()).add(new Arc(ka, len));
    }

    private static double length(StructureConnection c) {
        return Math.hypot(c.from().getX() - c.to().getX(), c.from().getZ() - c.to().getZ());
    }

    private static long key(BlockPos p) {
        return (((long) p.getX()) << 32) ^ (p.getZ() & 0xffffffffL);
    }
}
