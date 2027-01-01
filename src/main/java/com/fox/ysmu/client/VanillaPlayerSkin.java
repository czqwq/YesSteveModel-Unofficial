package com.fox.ysmu.client;

import javax.annotation.Nullable;

import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.util.ModAvailability;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.geo.YsmRenderType;

/**
 * Upstream client/event/VanillaPlayerRenderEvent.java:19-24,31-53 selects a registered skin first, then a
 * default matching the selected model. Stock 1.7.10 only ships the old steve.png. SimpleSkinBackport supplies
 * the two modern textures, but its MixinAbstractClientPlayer.java:35-47 chooses a default by UUID, which can
 * put a slim skin's transparent fourth arm column on wide Steve.
 */
public enum VanillaPlayerSkin {

    STEVE("textures/entity/player/wide/steve.png"),
    ALEX("textures/entity/player/slim/alex.png");

    private static final String MOD_ID = "simpleskinbackport";
    private static final String STEVE_ID = ModelIdUtil.getInternalModelId("misc/2_steve");
    private static final String ALEX_ID = ModelIdUtil.getInternalModelId("misc/1_alex");
    private final SkinLocation defaultSkin;
    private final boolean bundled;

    VanillaPlayerSkin(String path) {
        defaultSkin = new SkinLocation("minecraft", path);
        // Check the installed mod's assets once. Old backports may lack these paths. Texture binding still
        // goes through Minecraft's resource manager, including resource-pack overrides and reloads.
        bundled = VanillaPlayerSkin.class.getResource("/assets/minecraft/" + path) != null;
    }

    @Nullable
    static VanillaPlayerSkin forModel(@Nullable ResourceLocation modelId) {
        if (modelId == null) return null;
        // The two canonical full paths are already encoded in 1.7. Preserve the decoder for
        // bare names, unencoded paths and older spellings of hexadecimal digits.
        String path = modelId.getResourcePath();
        if (STEVE_ID.equals(path)) return STEVE;
        if (ALEX_ID.equals(path)) return ALEX;
        if (path.length() > Math.max(STEVE_ID.length(), ALEX_ID.length())) return null;
        return switch (ModelIdUtil.getModelDisplayName(modelId)) {
            case "misc/2_steve", "steve" -> STEVE;
            case "misc/1_alex", "alex" -> ALEX;
            default -> null;
        };
    }

    ResourceLocation resolve(AbstractClientPlayer player) {
        // VanillaPlayerRenderEvent.java:35-42 checks for a personal skin before choosing its location.
        // On 1.7.10 the downloader can publish it between these reads (SkinManager.java:94-103). Reading
        // the location first could classify an old UUID default as personal. A newly arrived SSB skins/
        // location is preserved below even if the earlier presence check was false.
        boolean personal = player.func_152123_o();
        return resolve(player.getLocationSkin(), personal, bundled);
    }

    ResourceLocation resolve(ResourceLocation skin, boolean personal, boolean hasDefault) {
        if (!ModAvailability.isLoaded(MOD_ID) || skin == null) return skin;
        // SSB MixinSkinManager.java:26-36 and core/PlayerSkin.java:25-31. Preserve the actual texture key,
        // including a UUID fallback on an older SSB. Leave other providers' overrides alone.
        String domain = skin.getResourceDomain();
        String path = skin.getResourcePath();
        boolean platformDefault = "minecraft".equals(domain) && path.startsWith("textures/entity/player/");
        boolean legacyDefault = "minecraft".equals(domain) && "textures/entity/steve.png".equals(path);
        if (!personal && hasDefault && (platformDefault || legacyDefault)) {
            return defaultSkin;
        }
        if (platformDefault || (MOD_ID.equals(domain) && path.startsWith("skins/"))) {
            return new SkinLocation(domain, path);
        }
        return skin;
    }

    /**
     * The marker travels only on this event's override. ResourceLocation.equals/hashCode in 1.7.10 use
     * domain and path, so the existing downloaded texture is reused. A later listener replacing the override
     * automatically replaces its draw state too. No player, model or texture cache is involved.
     */
    private static final class SkinLocation extends ResourceLocation {

        private SkinLocation(String domain, String path) {
            super(domain, path);
        }
    }

    @Nullable
    public static YsmRenderType renderType(@Nullable YsmRenderType type) {
        return type != null && type.getTexture() instanceof SkinLocation
            ? YsmRenderType.layeredSkin(type.getTexture(), type.isCull())
            : type;
    }
}
