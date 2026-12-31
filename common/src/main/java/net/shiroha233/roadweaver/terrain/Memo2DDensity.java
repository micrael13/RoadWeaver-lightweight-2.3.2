package net.shiroha233.roadweaver.terrain;

import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 记忆化 flat_cache / cache_2d 标记节点。
 *
 * <p>没有 NoiseChunk 时这些标记节点只是直通，高度扫描沿 y 轴反复调用同一个与 y 无关的二维子树。
 * 这里对“同一线程上最近一次的 (x, z)”缓存结果，数值与直通求值逐位相同，只是少算重复项。
 */
final class Memo2DDensity implements DensityFunction {
    private static final class Slot {
        boolean valid;
        int x;
        int z;
        double value;
    }

    private final DensityFunction wrapped;
    private final ThreadLocal<Slot> slot = ThreadLocal.withInitial(Slot::new);

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final java.util.concurrent.atomic.AtomicBoolean WARNED =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static volatile Object[] lastWrapped = new Object[] {null, null};

    private Memo2DDensity(DensityFunction wrapped) {
        this.wrapped = wrapped;
    }

    /**
     * 把树中所有 flat_cache / cache_2d 标记节点包一层记忆化；失败时返回原函数。
     * Marker 在原版中是受保护类型，这里不引用它，而是按类名与记录的 toString 前缀识别。
     * 结果按根节点身份缓存，避免每个 tile 重复遍历。
     */
    static DensityFunction wrapAll(DensityFunction root) {
        Object[] cached = lastWrapped;
        if (cached[0] == root) {
            return (DensityFunction) cached[1];
        }
        try {
            int[] count = new int[1];
            DensityFunction result = root.mapAll(new Visitor() {
                @Override
                public DensityFunction apply(DensityFunction function) {
                    if (isMemoizableMarker(function)) {
                        count[0]++;
                        return new Memo2DDensity(function);
                    }
                    return function;
                }
            });
            LOGGER.info("高度采样：已对 {} 个 flat_cache/cache_2d 节点启用记忆化", count[0]);
            if (count[0] == 0) {
                result = root;
            }
            lastWrapped = new Object[] {root, result};
            return result;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            // 常见原因：C2ME 的密度函数要求缓存节点实现其内部接口，这里无法包装；C2ME 自带编译优化，直接用原函数。
            if (WARNED.compareAndSet(false, true)) {
                LOGGER.info("高度采样记忆化不适用（可能与 C2ME 共存），使用原函数: {}", failure.getClass().getSimpleName());
            }
            lastWrapped = new Object[] {root, root};
            return root;
        }
    }

    private static boolean isMemoizableMarker(DensityFunction function) {
        if (function instanceof Memo2DDensity || !"Marker".equals(function.getClass().getSimpleName())) {
            return false;
        }
        String text = function.toString();
        return text.startsWith("Marker[type=FlatCache,") || text.startsWith("Marker[type=Cache2D,");
    }

    @Override
    public double compute(FunctionContext context) {
        Slot s = slot.get();
        int x = context.blockX();
        int z = context.blockZ();
        if (s.valid && s.x == x && s.z == z) {
            return s.value;
        }
        double v = wrapped.compute(context);
        s.valid = true;
        s.x = x;
        s.z = z;
        s.value = v;
        return v;
    }

    @Override
    public void fillArray(double[] array, ContextProvider provider) {
        wrapped.fillArray(array, provider);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return visitor.apply(new Memo2DDensity(wrapped.mapAll(visitor)));
    }

    @Override
    public double minValue() {
        return wrapped.minValue();
    }

    @Override
    public double maxValue() {
        return wrapped.maxValue();
    }

    @Override
    public KeyDispatchDataCodec<? extends DensityFunction> codec() {
        return wrapped.codec();
    }
}
