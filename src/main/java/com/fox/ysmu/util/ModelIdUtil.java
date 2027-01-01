package com.fox.ysmu.util;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

import net.minecraft.util.ResourceLocation;

import org.apache.commons.lang3.StringUtils;

public final class ModelIdUtil {

    private static final String ENCODED_MODEL_PREFIX = "_name_";
    private static final Pattern SAFE_MODEL_ID = Pattern.compile("[a-z0-9._-]+");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public static ResourceLocation getSubModelId(ResourceLocation id, String subName) {
        String newPath = id.getResourcePath() + "/" + subName;
        return new ResourceLocation(id.getResourceDomain(), newPath);
    }

    public static ResourceLocation getMainId(ResourceLocation id) {
        return getSubModelId(id, "main");
    }

    /**
     * Equivalent to {@code getMainId(getParentModelId(id))} for a sub-model handle. In 1.7 the
     * player target's two geometry keys (ModelRenderTargetLoader.java:575-591) share one pending
     * install keyed by main. Reuse an existing main key without constructing its parent each frame.
     * Callers accepting model names must resolve exact registrations first.
     */
    public static ResourceLocation getMainIdFromSubId(ResourceLocation id) {
        String path = id.getResourcePath();
        if (path.endsWith("/main")) return id;
        int separator = path.lastIndexOf('/');
        if (separator < 0) return getMainId(id);
        String main = new StringBuilder(separator + 5).append(path, 0, separator)
            .append("/main")
            .toString();
        return new ResourceLocation(id.getResourceDomain(), main);
    }

    public static ResourceLocation getArmId(ResourceLocation id) {
        return getSubModelId(id, "arm");
    }

    public static ResourceLocation getModelIdFromMainId(ResourceLocation mainId) {
        String newPath = mainId.getResourcePath()
            .substring(
                0,
                mainId.getResourcePath()
                    .length() - 5);
        return new ResourceLocation(mainId.getResourceDomain(), newPath);
    }

    /**
     * The model a sub-model id belongs to: {@code ysmu:wine_fox/main} (or {@code .../arm}) becomes
     * {@code ysmu:wine_fox}. Model metadata such as authors and the license belongs to the model, but the geometry
     * that declares it is registered under the sub-model id.
     */
    public static ResourceLocation getParentModelId(ResourceLocation subModelId) {
        String path = subModelId.getResourcePath();
        int separator = path.lastIndexOf('/');
        if (separator < 0) {
            return subModelId;
        }
        return new ResourceLocation(subModelId.getResourceDomain(), path.substring(0, separator));
    }

    @Nullable
    public static String getSubNameFromId(ResourceLocation mainId) {
        String path = mainId.getResourcePath();
        int separator = path.lastIndexOf('/');
        if (separator >= 0 && separator + 1 < path.length()) {
            return path.substring(separator + 1);
        }
        return StringUtils.EMPTY;
    }

    public static String getInternalModelId(String modelName) {
        if (StringUtils.isEmpty(modelName)) {
            return "unnamed";
        }
        if (SAFE_MODEL_ID.matcher(modelName)
            .matches() && !modelName.startsWith(ENCODED_MODEL_PREFIX)) {
            return modelName;
        }
        return ENCODED_MODEL_PREFIX + encodeHex(modelName.getBytes(StandardCharsets.UTF_8));
    }

    public static String getModelDisplayName(ResourceLocation modelId) {
        return getModelDisplayName(modelId.getResourcePath());
    }

    /**
     * The model's own name without its folder part, for example {@code 01_taisho_maid} for a model stored as
     * {@code wine_fox/01_taisho_maid}. The model selection GUI uses this inside a folder, where the folder tile
     * already shows the part that {@link #getModelDisplayName(ResourceLocation)} would repeat.
     */
    public static String getModelFileName(ResourceLocation modelId) {
        return ModelPathUtil.fileName(getModelDisplayName(modelId));
    }

    public static String getModelDisplayName(String modelPath) {
        if (!modelPath.startsWith(ENCODED_MODEL_PREFIX)) {
            return modelPath;
        }
        String encoded = modelPath.substring(ENCODED_MODEL_PREFIX.length());
        if ((encoded.length() & 1) != 0) {
            return modelPath;
        }
        byte[] bytes = new byte[encoded.length() / 2];
        for (int i = 0; i < encoded.length(); i += 2) {
            int high = Character.digit(encoded.charAt(i), 16);
            int low = Character.digit(encoded.charAt(i + 1), 16);
            if (high < 0 || low < 0) {
                return modelPath;
            }
            bytes[i / 2] = (byte) ((high << 4) + low);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String encodeHex(byte[] bytes) {
        char[] output = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xFF;
            output[i * 2] = HEX[value >>> 4];
            output[i * 2 + 1] = HEX[value & 0x0F];
        }
        return new String(output);
    }
}
