package review.molang;

import java.util.List;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;

import com.fox.ysmu.api.annotation.DefaultValue;
import com.fox.ysmu.api.annotation.MolangAdmissionMode;
import com.fox.ysmu.api.annotation.MolangDependency;
import com.fox.ysmu.api.annotation.MolangFunction;
import com.fox.ysmu.api.annotation.MolangNullable;
import com.fox.ysmu.api.annotation.YsmEntityComponent;
import com.fox.ysmu.api.molang.MolangContextView;
import com.fox.ysmu.api.molang.MolangEffect;

/** Declaration-only probe for manual admission, composite recipes and optional arguments. */
@YsmEntityComponent(value = "sampleext", modId = "sampleext", mode = MolangAdmissionMode.MANUAL,
    dependencies = { @MolangDependency(modId = "zeta", version = "[1,2)"), @MolangDependency(modId = "alpha") })
public final class DemoResults {

    private DemoResults() {}

    public record Detail(int count, float scale, String label, boolean enabled) {}

    @MolangNullable
    @MolangFunction(effect = MolangEffect.STABLE)
    public static Detail detail(boolean present) {
        return present ? new Detail(3, 0.5f, "example", true) : null;
    }

    @MolangFunction(effect = MolangEffect.STABLE)
    public static List<Detail> rows() {
        return List.of(new Detail(1, 0.25f, "entry", false));
    }

    @MolangNullable
    @MolangFunction
    public static Entity subject(MolangContextView<Entity> context) {
        return context.subject();
    }

    @MolangFunction
    public static float living(MolangContextView<EntityLivingBase> context, float value) {
        return value;
    }

    @MolangFunction
    public static float age(MolangContextView<Entity> context) {
        return context.subject().ticksExisted;
    }

    @MolangFunction(alwaysOrigin = true)
    public static float agePlus(MolangContextView<Entity> context, float value) {
        return context.subject().ticksExisted + value;
    }

    @MolangFunction
    public static float fail() {
        throw new AssertionError("provider execution failure");
    }

    @MolangFunction
    public static List<String> labels() {
        return List.of("one", "two");
    }

    @MolangFunction
    public static Integer boxed(boolean present) {
        return present ? 1 : null;
    }

    @MolangFunction
    public static int exact(int argc, @DefaultValue("0x1_00_00_01") int value) {
        return value;
    }

    @MolangFunction("format")
    public static String formatFlag(boolean flag) {
        return Boolean.toString(flag);
    }

    @MolangFunction("format")
    public static String formatNumber(float value) {
        return Float.toString(value);
    }
}
