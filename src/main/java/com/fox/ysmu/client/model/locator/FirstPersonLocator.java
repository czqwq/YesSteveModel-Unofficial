package com.fox.ysmu.client.model.locator;

import java.util.function.Consumer;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.api.model.ModelKind;
import com.fox.ysmu.api.model.event.RegisterModelLocatorEvent;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.geo.render.built.GeoLocator;
import software.bernie.geckolib3.geo.render.built.GeoLocatorType;

/** YSM 9f11443f client/model/locator/FirstPersonLocator.java:1-37. */
public class FirstPersonLocator extends GeoLocatorType {

    private static FirstPersonLocator INSTANCE;

    public final GeoLocator leftArm = register("LeftArm");
    public final GeoLocator rightArm = register("RightArm");
    public final GeoLocator background = register("Background");

    private FirstPersonLocator() {
        super(new ResourceLocation(ysmu.MODID, "first_person"));
    }

    /** Initializes and freezes declarations on the bootstrap owner before resource workers can read them. */
    public static void init(Consumer<RegisterModelLocatorEvent> post) {
        if (INSTANCE == null) {
            INSTANCE = new FirstPersonLocator();
            post.accept(new RegisterModelLocatorEvent(ModelKind.HUMANOID_FIRST_PERSON, INSTANCE::register));
            INSTANCE.freeze();
        }
    }

    public static FirstPersonLocator get() {
        if (INSTANCE != null) {
            return INSTANCE;
        }
        throw new IllegalStateException("FirstPersonLocator has not been initialized");
    }
}
