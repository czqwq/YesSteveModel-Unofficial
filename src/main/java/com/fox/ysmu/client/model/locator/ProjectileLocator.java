package com.fox.ysmu.client.model.locator;

import java.util.function.Consumer;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.api.model.ModelKind;
import com.fox.ysmu.api.model.event.RegisterModelLocatorEvent;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.geo.render.built.GeoLocatorType;

/** YSM 9f11443f client/model/locator/ProjectileLocator.java:1-32. */
public class ProjectileLocator extends GeoLocatorType {

    private static ProjectileLocator INSTANCE;

    private ProjectileLocator() {
        super(new ResourceLocation(ysmu.MODID, "projectile"));
    }

    /** Initializes and freezes declarations on the bootstrap owner before resource workers can read them. */
    public static void init(Consumer<RegisterModelLocatorEvent> post) {
        if (INSTANCE == null) {
            INSTANCE = new ProjectileLocator();
            post.accept(new RegisterModelLocatorEvent(ModelKind.PROJECTILE, INSTANCE::register));
            INSTANCE.freeze();
        }
    }

    public static ProjectileLocator get() {
        if (INSTANCE != null) {
            return INSTANCE;
        }
        throw new IllegalStateException("ProjectileLocator has not been initialized");
    }
}
