package com.fox.ysmu.model.resource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import com.fox.ysmu.data.ModelData;

import software.bernie.geckolib3.geo.raw.pojo.Converter;

/** Flat-source arrow target, following upstream format/parser/LegacyManifestBuilder.java:22-76. */
public final class LegacyArrow {

    public static final String MODEL_FILE = "arrow.json";
    public static final String TEXTURE_FILE = "arrow.png";
    public static final String ANIMATION_FILE = "arrow.animation.json";
    public static final String TARGET = ModelData.PROJECTILE_KEY_PREFIX + "arrow";

    private LegacyArrow() {}

    public static boolean validatePair(byte[] geometry, byte[] texture) throws IOException {
        if (geometry == null && texture == null) {
            return false;
        }
        if (geometry == null || texture == null) {
            throw new IOException(geometry == null ? "Arrow model not found" : "Arrow texture not found");
        }
        Converter.fromJsonString(new String(geometry, StandardCharsets.UTF_8));
        return true;
    }

    public static void append(Map<String, byte[]> models, Map<String, byte[]> textures,
        Map<String, byte[]> animations, byte[] geometry, byte[] texture, byte[] animation) throws IOException {
        if (!validatePair(geometry, texture)) {
            return;
        }
        models.put(TARGET, geometry);
        textures.put(TARGET + "_" + TEXTURE_FILE, texture);
        if (animation != null) {
            animations.put(TARGET, animation);
        }
    }
}
