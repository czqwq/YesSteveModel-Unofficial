package software.bernie.geckolib3.core.molang;

import java.util.Random;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;

import com.fox.ysmu.client.animation.molang.MolangFrameContext;

/** Upstream expression/host/builtin/RandomBuiltins.java:24-135, shared by every numeric evaluation path. */
public final class MolangRandom {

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
        if (lower > upper) {
            int swap = lower;
            lower = upper;
            upper = swap;
        }
        long width = (long) upper - lower;
        if (width == 0) return lower;
        Random random = source();
        if (width <= Integer.MAX_VALUE) return (float) (lower + random.nextInt((int) width));
        long bits, offset;
        do {
            bits = random.nextLong() >>> 1;
            offset = bits % width;
        } while (bits - offset + width - 1 < 0);
        return (float) (lower + offset);
    }

    /** Legacy one-argument randomi(n): upper bound is exclusive, as the upstream compatibility alias. */
    public static double randomIntegerUpper(double maximum) {
        int upper = (int) (float) maximum;
        if (upper <= 0) return 0;
        return source().nextInt(upper);
    }

    public static double dieRoll(double count, double first, double second) {
        int rolls = (int) (float) count;
        if (rolls <= 0) return 0;
        float minimum = (float) first, maximum = (float) second;
        if (minimum > maximum) {
            float swap = minimum;
            minimum = maximum;
            maximum = swap;
        }
        float width = maximum - minimum, total = 0;
        Random random = source();
        for (int i = 0; i < rolls; i++) total += minimum + random.nextFloat() * width;
        return Float.isFinite(total) ? total : 0;
    }

    public static double dieRollInteger(double count, double first, double second) {
        int rolls = Math.round((float) count);
        if (rolls <= 0) return 0;
        int lower = (int) (float) first, upper = (int) (float) second;
        if (lower > upper) {
            int swap = lower;
            lower = upper;
            upper = swap;
        }
        int width = upper - lower;
        if (width <= 0) return 0;
        int total = 0;
        Random random = source();
        for (int i = 0; i < rolls; i++) total += lower + random.nextInt(width);
        return total;
    }
}
