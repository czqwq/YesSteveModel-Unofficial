package com.fox.ysmu.api.model.event;

import java.util.function.Function;

import com.fox.ysmu.api.model.ModelKind;

import cpw.mods.fml.common.eventhandler.Event;
import software.bernie.geckolib3.geo.render.built.GeoLocator;

/** YSM 9f11443f api/model/event/RegisterModelLocatorEvent.java:1-26. */
public class RegisterModelLocatorEvent extends Event {

    private final ModelKind kind;
    private final Function<String, GeoLocator> registerFunction;

    public RegisterModelLocatorEvent(ModelKind kind, Function<String, GeoLocator> registerFunction) {
        this.kind = kind;
        this.registerFunction = registerFunction;
    }

    public ModelKind kind() {
        return kind;
    }

    public GeoLocator register(String locatorName) {
        return registerFunction.apply(locatorName);
    }
}
