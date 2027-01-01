package com.fox.ysmu.api.rendering.type;

import com.fox.ysmu.api.rendering.event.GeoRenderData;

/** YSM 9f11443 api/rendering/type/RenderStateModifier.java:6-9. A modifier borrows the current draw. */
@FunctionalInterface
public interface RenderStateModifier<E, R extends GeoRenderData> {

    void apply(E target, R geoRenderData);
}
