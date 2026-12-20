package review.extension;

import com.fox.ysmu.api.annotation.MolangDependency;
import com.fox.ysmu.api.annotation.MolangFunction;
import com.fox.ysmu.api.annotation.YsmEntityComponent;
import com.fox.ysmu.api.molang.MolangEffect;

/** Physical FML identifiers preserve exact spelling. The script namespace stays a lower-case identifier. */
@YsmEntityComponent(value = "legacysample", modId = "Legacy-Mod", dependencies = @MolangDependency(modId = "SomeAPI"))
public final class LegacyProvider {

    @YsmEntityComponent("implicitowner")
    public static final class Implicit {
        @MolangFunction(effect = MolangEffect.STABLE)
        public static float context() {
            return 3.0F;
        }
    }

    @MolangFunction(effect = MolangEffect.STABLE)
    public static float scale() {
        return 2.0F;
    }
}
