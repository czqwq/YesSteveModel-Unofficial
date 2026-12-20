package review.molang;

import net.minecraft.entity.Entity;

import com.fox.ysmu.api.annotation.MolangFunction;
import com.fox.ysmu.api.annotation.YsmEntityComponent;
import com.fox.ysmu.api.molang.MolangEffect;
import com.fox.ysmu.client.entity.AnimatableEntity;
import com.fox.ysmu.expression.host.EntityComponent;

/** State belongs to the component installed for a particular animation owner. */
@YsmEntityComponent(value = "sampleext", modId = "sampleext")
public final class DemoComponent implements EntityComponent<Entity> {

    private int count;

    public DemoComponent(AnimatableEntity<Entity> owner) {}

    @MolangFunction(alwaysOrigin = true, effect = MolangEffect.ACTION)
    public float increment() {
        return ++count;
    }

    @MolangFunction(alwaysOrigin = true, effect = MolangEffect.ACTION)
    public float apply(float value) {
        return value;
    }

    @MolangFunction(alwaysOrigin = true)
    public float count() {
        return count;
    }
}
