package com.fox.ysmu.client.model.locator;

import java.util.function.Consumer;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.api.model.ModelKind;
import com.fox.ysmu.api.model.event.RegisterModelLocatorEvent;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.geo.render.built.GeoLocator;
import software.bernie.geckolib3.geo.render.built.GeoLocatorType;

/** YSM 9f11443f client/model/locator/PlayerLocator.java:1-49. */
public class PlayerLocator extends GeoLocatorType {

    private static PlayerLocator INSTANCE;

    public final GeoLocator head = register("Head");
    public final GeoLocator leftHand = register("LeftHandLocator");
    public final GeoLocator rightHand = register("RightHandLocator");
    public final GeoLocator backpack = register("BackpackLocator");
    public final GeoLocator elytra = register("ElytraLocator");
    public final GeoLocator pistol = register("PistolLocator");
    public final GeoLocator rifle = register("RifleLocator");
    public final GeoLocator leftWaist = register("LeftWaistLocator");
    public final GeoLocator rightWaist = register("RightWaistLocator");
    public final GeoLocator leftShoulder = register("LeftShoulderLocator");
    public final GeoLocator rightShoulder = register("RightShoulderLocator");
    public final GeoLocator blade = register("BladeLocator");
    public final GeoLocator sheath = register("SheathLocator");

    private PlayerLocator() {
        super(new ResourceLocation(ysmu.MODID, "player"));
    }

    /** Initializes and freezes declarations on the bootstrap owner before resource workers can read them. */
    public static void init(Consumer<RegisterModelLocatorEvent> post) {
        if (INSTANCE == null) {
            INSTANCE = new PlayerLocator();
            post.accept(new RegisterModelLocatorEvent(ModelKind.HUMANOID_FULL, INSTANCE::register));
            INSTANCE.freeze();
        }
    }

    public static PlayerLocator get() {
        if (INSTANCE != null) {
            return INSTANCE;
        }
        throw new IllegalStateException("PlayerLocator has not been initialized");
    }
}
