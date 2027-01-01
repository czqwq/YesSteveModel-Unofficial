package com.fox.ysmu.client.model.locator;

import java.util.function.Consumer;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.api.model.ModelKind;
import com.fox.ysmu.api.model.event.RegisterModelLocatorEvent;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.geo.render.built.GeoLocator;
import software.bernie.geckolib3.geo.render.built.GeoLocatorType;

/** YSM 9f11443f client/model/locator/VehicleLocator.java:1-56. */
public class VehicleLocator extends GeoLocatorType {

    private static VehicleLocator INSTANCE;

    public final GeoLocator passenger = register("PassengerLocator");

    private VehicleLocator() {
        super(new ResourceLocation(ysmu.MODID, "vehicle"));
    }

    /** Initializes and freezes declarations on the bootstrap owner before resource workers can read them. */
    public static void init(Consumer<RegisterModelLocatorEvent> post) {
        if (INSTANCE == null) {
            INSTANCE = new VehicleLocator();
            post.accept(new RegisterModelLocatorEvent(ModelKind.VEHICLE, INSTANCE::register));
            INSTANCE.freeze();
        }
    }

    /** The unsuffixed locator owns seat zero. Numbering is independent of baked order and visibility. */
    public int passengerSeat(String boneName) {
        int start = passenger.name()
            .length();
        if (boneName.length() == start) return 0;
        if (boneName.charAt(start) == '0') return -1;
        // The generic locator lookup strips Unicode digits. Only canonical ASCII names claim numbered seats.
        long number = 0;
        for (int i = start; i < boneName.length(); i++) {
            int digit = boneName.charAt(i) - '0';
            if (digit < 0 || digit > 9) return -1;
            number = number * 10 + digit;
            if (number > Integer.MAX_VALUE) return -1;
        }
        return number >= 2 ? (int) number - 1 : -1;
    }

    public static VehicleLocator get() {
        if (INSTANCE != null) {
            return INSTANCE;
        }
        throw new IllegalStateException("VehicleLocator has not been initialized");
    }
}
