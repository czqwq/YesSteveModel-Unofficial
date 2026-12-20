package software.bernie.geckolib3.core.molang;

import java.util.Random;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;

import com.fox.ysmu.client.animation.molang.MolangFrameContext;

/** Upstream expression/host/builtin/RandomBuiltins.java:24-135, shared by every numeric evaluation path. */
public final class MolangRandom {

    /** Matches the current upstream die-roll guard, including counts saturated from large Molang floats. */
    private static final int MAX_ROLLS = 1024;

    private static final ThreadLocal<Random> FALLBACK = ThreadLocal.withInitial(Random::new);

    private MolangRandom() {}

    /** Upstream RandomBuiltins uses the current entity's RandomSource (lines 24-135). */
    public static Random source() {
        Entity entity = MolangFrameContext.getFrameEntity();
        return entity instanceof EntityLivingBase living ? living.getRNG() : FALLBACK.get();
    }

    public static double random(double first, double second) {
        float minimum = (float) first, maximum = (float) second;
        if (minimum > maximum) {
            float swap = minimum;
            minimum = maximum;
            maximum = swap;
        }
        if (minimum == maximum) return minimum;
        float draw = source().nextFloat();
        float width = maximum - minimum;
        return Float.isFinite(width) ? minimum + draw * width
            : (float) (minimum + (double) draw * ((double) maximum - minimum));
    }

    public static double randomInteger(double first, double second) {
        int lower = (int) (float) first, upper = (int) (float) second;
        return rollIntegers(1, lower, upper);
    }

    /** Legacy one-argument randomi(n): upper bound is exclusive, as the upstream compatibility alias. */
    public static double randomIntegerUpper(double maximum) {
        int upper = (int) (float) maximum;
        if (upper <= 0) return 0;
        return source().nextInt(upper);
    }

    public static double dieRoll(double count, double first, double second) {
        int rolls = Math.min((int) (float) count, MAX_ROLLS);
        if (rolls <= 0) return 0;
        float minimum = (float) first, maximum = (float) second;
        if (minimum > maximum) {
            float swap = minimum;
            minimum = maximum;
            maximum = swap;
        }
        Random random = source();
        if (minimum < 0 && maximum > 0 && Math.max(-minimum, maximum) > Float.MAX_VALUE / rolls) {
            double wide = 0;
            for (int i = 0; i < rolls; i++) wide += sample(random.nextFloat(), minimum, maximum);
            return Float.isFinite((float) wide) ? (float) wide : 0;
        }
        float total = 0;
        for (int i = 0; i < rolls; i++) total += sample(random.nextFloat(), minimum, maximum);
        return Float.isFinite(total) ? total : 0;
    }

    public static double dieRollInteger(double count, double first, double second) {
        int rolls = Math.min(Math.round((float) count), MAX_ROLLS);
        int lower = (int) (float) first, upper = (int) (float) second;
        return rollIntegers(rolls, lower, upper);
    }

    private static float sample(float draw, float minimum, float maximum) {
        float width = maximum - minimum;
        return Float.isFinite(width) ? minimum + draw * width
            : (float) (minimum + (double) draw * ((double) maximum - minimum));
    }

    /**
     * Upstream RandomBuiltins.java:27-52 accumulates in long and treats the integer upper bound as exclusive.
     * The long width preserves the complete signed-int interval without overflow.
     */
    private static double rollIntegers(int rolls, int first, int second) {
        if (rolls <= 0) return 0;
        int lower = Math.min(first, second), upper = Math.max(first, second);
        long width = (long) upper - lower;
        if (width == 0) return (float) ((long) lower * rolls);
        Random random = source();
        long total = 0;
        for (int i = 0; i < rolls; i++) total += lower + drawOffset(random, width);
        return (float) total;
    }

    private static long drawOffset(Random random, long width) {
        if (width <= Integer.MAX_VALUE) return random.nextInt((int) width);
        long bits, offset;
        do {
            bits = random.nextLong() >>> 1;
            offset = bits % width;
        } while (bits - offset + width - 1 < 0);
        return offset;
    }
}
