package review.extension;

import java.util.function.BooleanSupplier;

import net.minecraft.entity.Entity;

import com.fox.ysmu.api.EntityModelApi;
import com.fox.ysmu.api.annotation.Side;
import com.fox.ysmu.api.annotation.YsmEventHandler;
import com.fox.ysmu.api.annotation.YsmExtension;
import com.fox.ysmu.api.model.ModelKind;
import com.fox.ysmu.api.rendering.event.RenderModelEvent;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;

/** An external addon compiled against the packaged mod, with no direct calls to the processor. */
public final class OptionalHooks {

    @YsmExtension
    public static boolean feature(Entity player) {
        BooleanSupplier call = () -> EntityModelApi.hasEntityModel(player);
        return call.getAsBoolean();
    }

    @YsmExtension
    public static ModelKind feature() {
        return ModelKind.VEHICLE;
    }

    @YsmExtension(side = Side.SERVER)
    public static String integratedServer() {
        return ModelKind.PROJECTILE.name();
    }

    @YsmExtension
    public static final class WholeClass {
        public ModelKind kind() {
            return ModelKind.HUMANOID_FIRST_PERSON;
        }
    }

    public interface Callback {
        void run();
    }

    @YsmEventHandler(value = "review.extension", side = Side.CLIENT)
    public static final class Listener {
        private float time;

        @SubscribeEvent
        public void onDraw(RenderModelEvent event) {
            time = event.partialTicks();
        }

        public float time() {
            return time;
        }

        // Deliberately open dispatch makes the checker report partial coverage, which still permits registration.
        public void invoke(Callback callback) {
            callback.run();
        }
    }

    @YsmEventHandler
    public static final class Broken {
        public Broken() {
            throw new IllegalStateException("intentional constructor failure");
        }
    }

    @YsmEventHandler
    public static final class Unavailable {
        public ModelKind kind() {
            return ModelKind.HUMANOID_FULL;
        }
    }
}
