package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.imageio.ImageIO;

import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.renderer.CustomPlayerRenderer;
import com.fox.ysmu.client.renderer.FirstPersonHandRenderer;
import com.fox.ysmu.event.api.SpecialPlayerRenderEvent;
import com.fox.ysmu.util.ModAvailability;
import com.fox.ysmu.util.ModelIdUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.minecraft.MinecraftProfileTexture.Type;

import software.bernie.geckolib3.geo.IGeoRenderer;
import software.bernie.geckolib3.geo.YsmRenderType;

/** Check the event's skin decision and the render state shared by the body and first-person arm, without GL. */
public final class VanillaPlayerSkinCheck {

    private static final ResourceLocation STEVE = new ResourceLocation("textures/entity/player/wide/steve.png");
    private static final ResourceLocation ALEX = new ResourceLocation("textures/entity/player/slim/alex.png");
    private static final ResourceLocation LEGACY = new ResourceLocation("textures/entity/steve.png");
    private static final ResourceLocation PERSONAL = new ResourceLocation("simpleskinbackport", "skins/user");
    private static final ResourceLocation CAPE = new ResourceLocation("minecraft", "skins/cape");
    private static final Gson OFFLINE = new GsonBuilder().excludeFieldsWithoutExposeAnnotation().create();

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            checkDefaults(Path.of(args[0]));
            return;
        }
        try {
            VanillaPlayerSkin steve = VanillaPlayerSkin.forModel(id("misc/2_steve"));
            VanillaPlayerSkin alex = VanillaPlayerSkin.forModel(id("misc/1_alex"));
            check(steve == VanillaPlayerSkin.STEVE && alex == VanillaPlayerSkin.ALEX, "encoded built-ins");
            check(VanillaPlayerSkin.forModel(id("steve")) == steve, "legacy Steve");
            check(VanillaPlayerSkin.forModel(id("alex")) == alex, "legacy Alex");
            check(VanillaPlayerSkin.forModel(new ResourceLocation("ysmu", "misc/2_steve")) == steve,
                "unencoded full path");
            check(VanillaPlayerSkin.forModel(new ResourceLocation("ysmu", "_name_6D6973632F315F616C6578")) == alex,
                "mixed-case hexadecimal encoding");
            check(VanillaPlayerSkin.forModel(new ResourceLocation("ysmu", "_name_7374657665")) == steve,
                "encoded bare legacy name");
            check(VanillaPlayerSkin.forModel(new ResourceLocation("ysmu", "_name_6D6973632F315F616C657Z")) == null,
                "malformed encoding");
            check(VanillaPlayerSkin.forModel(id("custom/2_steve")) == null, "custom Steve");
            check(VanillaPlayerSkin.forModel(id("custom/alex")) == null, "custom Alex");
            check(VanillaPlayerSkin.forModel(null) == null, "no model");

            ModAvailability.setLoadProbe(mod -> false);
            OfflinePlayer vanilla = OFFLINE.fromJson("{}", OfflinePlayer.class);
            check(!vanilla.func_152123_o() && LEGACY.equals(steve.resolve(vanilla)), "vanilla before callback");
            vanilla.func_152121_a(Type.SKIN, PERSONAL);
            check(vanilla.func_152123_o() && alex.resolve(vanilla) == PERSONAL, "vanilla after callback");
            check(steve.resolve(LEGACY, false, true) == LEGACY, "vanilla without backport");
            check(alex.resolve(PERSONAL, true, true) == PERSONAL, "other provider without backport");
            ModAvailability.setLoadProbe("simpleskinbackport"::equals);
            check(!bundled(steve) && !bundled(alex), "plain review classpath must not ship the SSB defaults");
            OfflinePlayer oldBackport = OFFLINE.fromJson("{}", OfflinePlayer.class);
            oldBackport.uuidDefault = ALEX;
            check(ALEX.equals(steve.resolve(oldBackport)), "actual missing Steve fallback");
            oldBackport.uuidDefault = STEVE;
            check(STEVE.equals(alex.resolve(oldBackport)), "actual missing Alex fallback");
            oldBackport.callback = Callback.AFTER_READ;
            check(STEVE.equals(alex.resolve(oldBackport)), "missing Alex keeps the only available fallback during download");
            check(oldBackport.func_152123_o(), "missing default still received the skin callback");
            layered(YsmRenderType.translucent(steve.resolve(oldBackport)));
            check(PERSONAL.equals(alex.resolve(oldBackport)), "missing defaults allow downloaded skin");
            ResourceLocation wide = steve.resolve(ALEX, false, true);
            ResourceLocation slim = alex.resolve(STEVE, false, true);
            check(STEVE.equals(wide), "width follows Steve, even for a slim UUID");
            check(ALEX.equals(slim), "width follows Alex, even for a wide UUID");
            check(ALEX.equals(steve.resolve(ALEX, false, false)), "old backport without wide Steve");
            check(alex.resolve(LEGACY, false, false) == LEGACY, "missing default uses existing texture");
            check(ALEX.equals(steve.resolve(ALEX, true, true)), "personal choice takes priority");
            ResourceLocation personal = steve.resolve(PERSONAL, true, true);
            Map<ResourceLocation, String> textures = new HashMap<>();
            textures.put(PERSONAL, "loaded");
            check("loaded".equals(textures.get(personal)), "reuse the registered personal texture");
            ResourceLocation other = new ResourceLocation("other", "custom/steve.png");
            check(steve.resolve(other, false, true) == other, "foreign default supplier");
            check(steve.resolve(other, true, true) == other, "foreign personal supplier");

            layered(YsmRenderType.translucent(wide));
            layered(YsmRenderType.cutoutNoCull(slim));
            layered(YsmRenderType.translucent(personal));
            layered(YsmRenderType.cutoutNoCull(personal));
            check(VanillaPlayerSkin.renderType(null) == null, "invisible body stays invisible");
            for (ResourceLocation ordinary : new ResourceLocation[] { STEVE, ALEX, PERSONAL, LEGACY, other }) {
                YsmRenderType cutout = YsmRenderType.cutoutNoCull(ordinary);
                YsmRenderType translucent = YsmRenderType.translucent(ordinary);
                check(VanillaPlayerSkin.renderType(cutout) == cutout, "ordinary cutout or replaced override");
                check(VanillaPlayerSkin.renderType(translucent) == translucent, "ordinary translucent or override");
            }
            System.out.println("VANILLA_PLAYER_SKIN_RESULT pass=1 fail=0");
        } finally {
            ModAvailability.clearLoadProbe();
        }
    }

    // The production enum probes the two resources at class initialization. Assert the probe itself separately
    // from the player overload, which must also read the current callback state each time.
    private static boolean bundled(VanillaPlayerSkin model) throws ReflectiveOperationException {
        var field = VanillaPlayerSkin.class.getDeclaredField("bundled");
        field.setAccessible(true);
        return field.getBoolean(model);
    }

    /** Reflect only the optional SSB classes to keep compilePortReview clean. */
    private static void checkDefaults(Path jar) throws Exception {
        check(Files.isRegularFile(jar), "missing -PssbFixture=" + jar);
        String ssb = "roadhog360.simpleskinbackport.";
        Class<?> sets = Class.forName(ssb + "core.DefaultPlayerSkin$Set");
        check(Files.isSameFile(jar, Path.of(sets.getProtectionDomain().getCodeSource().getLocation().toURI())),
            "SSB classes must come from the supplied fixture");
        Object defaults = sets.getField("ALL_DEFAULTS").get(null);
        var select = sets.getMethod("getDefaultSkin", UUID.class);
        Class<?> playerSkin = Class.forName(ssb + "core.PlayerSkin");
        var texture = playerSkin.getMethod("getResource");
        var slim = playerSkin.getMethod("isSlim");
        Class<?> arms = Class.forName(ssb + "ducks.IArmsState");
        Object state = Class.forName(ssb + "mixins.early.MixinEntityPlayer").getConstructor().newInstance();
        var setSlim = arms.getMethod("ssb$setSlim", boolean.class);
        var isSlim = arms.getMethod("ssb$isSlim");
        VanillaPlayerSkin steve = VanillaPlayerSkin.forModel(id("misc/2_steve"));
        VanillaPlayerSkin alex = VanillaPlayerSkin.forModel(id("misc/1_alex"));
        boolean hasSteve = bundled(steve);
        boolean hasAlex = bundled(alex);
        check(hasSteve && hasAlex, "SSB must expose the two modern Minecraft default resources");
        Set<ResourceLocation> seen = new HashSet<>();
        int slimCount = 0;
        ModAvailability.setLoadProbe("simpleskinbackport"::equals);
        try {
            OfflineRenderer renderer = OFFLINE.fromJson("{}", OfflineRenderer.class);
            Method armType = FirstPersonHandRenderer.class.getDeclaredMethod(
                "armRenderType", IGeoRenderer.class, ResourceLocation.class, boolean.class);
            armType.setAccessible(true);
            // SSB core/DefaultPlayerSkin.java:49-68 indexes ALL_DEFAULTS by UUID.hashCode(). Use the UUID
            // overload and the actual IArmsState implementation as MixinAbstractClientPlayer.java:35-47 does.
            for (int i = 0; i < 18; i++) {
                Object skin = select.invoke(defaults, new UUID(0L, i));
                ResourceLocation input = (ResourceLocation) texture.invoke(skin);
                check(seen.add(input), "duplicate UUID default " + input);
                setSlim.invoke(state, slim.invoke(skin));
                boolean narrow = (boolean) isSlim.invoke(state);
                if (narrow) slimCount++;
                verifySkinPixels(input, narrow);
                callbacks(input, renderer, armType);
            }
            check(slimCount == 9 && seen.contains(STEVE) && seen.contains(ALEX), "all wide and slim defaults");
            System.out.println("SSB_DEFAULT_SKIN_RESULT uuids=18 slim=9 wide=9 modelDefaults=36 personal=36");
            System.out.println("SSB_PLAYER_CALLBACK_RESULT uuids=18 capeFirst=18 skinFirst=18 delayed=18"
                + " interleaved=72 body=pass arm=pass");
        } finally {
            ModAvailability.clearLoadProbe();
        }
    }

    private enum Callback { BEFORE_READ, AFTER_READ }

    // Like PlayerControllerCheck, skip the live world and RenderManager constructors. The plain JVM has no
    // Mixin weaving. Only substitute the UUID default returned by SSB MixinAbstractClientPlayer.java:35-47.
    // Keep the actual AbstractClientPlayer.java:44-52,78-87 skin/cape fields, getters and callback dispatch.
    private static final class OfflinePlayer extends EntityOtherPlayerMP {
        private ResourceLocation uuidDefault;
        private Callback callback;

        private OfflinePlayer(GameProfile profile) { super(null, profile); }

        @Override
        public ResourceLocation getLocationSkin() {
            // Model a downloader publishing at either edge of the location read, without thread scheduling.
            Callback delivery = callback;
            callback = null;
            if (delivery == Callback.BEFORE_READ) func_152121_a(Type.SKIN, PERSONAL);
            ResourceLocation result = uuidDefault != null && !func_152123_o() ? uuidDefault : super.getLocationSkin();
            if (delivery == Callback.AFTER_READ) func_152121_a(Type.SKIN, PERSONAL);
            return result;
        }
    }

    private static final class OfflineRenderer extends CustomPlayerRenderer {
        private OfflineRenderer(Void unused) { super(); }
    }

    private static void callbacks(ResourceLocation input, OfflineRenderer renderer, Method armType) throws Exception {
        OfflinePlayer pending = OFFLINE.fromJson("{}", OfflinePlayer.class);
        pending.uuidDefault = input;
        check(!pending.func_152123_o() && pending.getLocationSkin() == input, "UUID fallback before callback");
        checkSkins(pending, STEVE, ALEX, renderer, armType);
        pending.func_152121_a(Type.CAPE, CAPE);
        check(!pending.func_152123_o() && pending.getLocationCape() == CAPE, "cape cannot complete skin");
        checkSkins(pending, STEVE, ALEX, renderer, armType);
        // Same texture key as the UUID fallback, now explicitly selected. Only the real skin flag differs.
        pending.func_152121_a(Type.SKIN, input);
        check(pending.func_152123_o() && pending.getLocationSkin() == input, "explicit profile skin " + input);
        checkSkins(pending, input, input, renderer, armType);

        // SkinManager.java:67-75,98-105 may deliver a cached skin before the first draw or after a download.
        OfflinePlayer cached = OFFLINE.fromJson("{}", OfflinePlayer.class);
        cached.uuidDefault = input;
        cached.func_152121_a(Type.SKIN, PERSONAL);
        checkSkins(cached, PERSONAL, PERSONAL, renderer, armType);
        cached.func_152121_a(Type.CAPE, CAPE);
        check(cached.func_152123_o() && cached.getLocationSkin() == PERSONAL, "late cape leaves skin alone");
        checkSkins(cached, PERSONAL, PERSONAL, renderer, armType);

        OfflinePlayer delayed = OFFLINE.fromJson("{}", OfflinePlayer.class);
        delayed.uuidDefault = input;
        checkSkins(delayed, STEVE, ALEX, renderer, armType);
        delayed.func_152121_a(Type.SKIN, PERSONAL);
        checkSkins(delayed, PERSONAL, PERSONAL, renderer, armType);
        // The next event must still follow its own player, even if it uses the same model.
        checkSkins(pending, input, input, renderer, armType);
        for (Callback timing : Callback.values()) {
            interleaved(input, timing, id("misc/2_steve"), STEVE, renderer, armType);
            interleaved(input, timing, id("misc/1_alex"), ALEX, renderer, armType);
        }
    }

    private static void interleaved(ResourceLocation input, Callback timing, ResourceLocation model,
        ResourceLocation modelDefault, OfflineRenderer renderer, Method armType) throws Exception {
        OfflinePlayer player = OFFLINE.fromJson("{}", OfflinePlayer.class);
        player.uuidDefault = input;
        player.callback = timing;
        // Run the listener as the very first read. With the old address-first order, AFTER_READ saw a stale
        // UUID default paired with a true personal flag and incorrectly passed it to the renderer unchanged.
        SpecialPlayerRenderEvent event = new SpecialPlayerRenderEvent(player, null, model);
        ClientEventHandler.onRenderPlayer(event);
        check(player.func_152123_o() && player.getLocationSkin() == PERSONAL, "download delivered " + timing);
        ResourceLocation expected = timing == Callback.BEFORE_READ ? PERSONAL : modelDefault;
        check(expected.equals(event.getTextureLocationOverride()), "interleaved " + timing + " " + input + " " + model);
        checkMaterial(event.getTextureLocationOverride(), renderer, armType);
        checkSkin(player, model, PERSONAL, renderer, armType);
    }

    private static void checkSkins(OfflinePlayer player, ResourceLocation steve, ResourceLocation alex,
        OfflineRenderer renderer, Method armType) throws Exception {
        checkSkin(player, id("misc/2_steve"), steve, renderer, armType);
        checkSkin(player, id("misc/1_alex"), alex, renderer, armType);
    }

    private static void checkSkin(OfflinePlayer player, ResourceLocation model, ResourceLocation expected,
        OfflineRenderer renderer, Method armType) throws Exception {
        check(expected.equals(VanillaPlayerSkin.forModel(model).resolve(player)), "player overload " + model);
        // Invoke the listener directly. A real Forge event bus, texture upload and draw require a live client.
        SpecialPlayerRenderEvent event = new SpecialPlayerRenderEvent(player, null, model);
        ClientEventHandler.onRenderPlayer(event);
        ResourceLocation skin = event.getTextureLocationOverride();
        check(expected.equals(skin), "listener skin " + model);
        checkMaterial(skin, renderer, armType);
    }

    private static void checkMaterial(ResourceLocation skin, OfflineRenderer renderer, Method armType) throws Exception {
        check(renderer.getRenderType(skin, false, false, true) == null, "invisible body");
        for (boolean translucent : new boolean[] { false, true }) {
            YsmRenderType body = renderer.getRenderType(skin, true, false, translucent);
            YsmRenderType arm = (YsmRenderType) armType.invoke(null, renderer, skin, translucent);
            verifyLayered(body, skin, translucent);
            verifyLayered(arm, skin, translucent);
        }
    }

    private static void verifySkinPixels(ResourceLocation input, boolean narrow) throws Exception {
        URL png = VanillaPlayerSkin.class.getResource("/assets/" + input.getResourceDomain() + "/" + input.getResourcePath());
        check(png != null, "missing default " + input);
        BufferedImage image = ImageIO.read(png);
        check(image != null && image.getWidth() == 64 && image.getHeight() == 64, "modern skin dimensions " + input);
        // Steve's 4-pixel arm UVs expose two empty columns on each slim texture. Both default jackets
        // in misc/{2_steve,1_alex}/models/main.json precede the opaque waist beneath them.
        int holes = narrow ? 24 : 0;
        check(clearPixels(image, 40, 20, 16, 12) == holes && clearPixels(image, 32, 52, 16, 12) == holes,
            "arm pixels must match SSB's arm state " + input);
        if (input.equals(STEVE) || input.equals(ALEX)) {
            check(clearPixels(image, 20, 42, 8, 6) == 48 && clearPixels(image, 20, 26, 8, 6) == 0,
                "transparent outer jacket and visible inner waist " + input);
        }
    }

    private static int clearPixels(BufferedImage image, int x, int y, int width, int height) {
        int count = 0;
        for (int row = y; row < y + height; row++) {
            for (int col = x; col < x + width; col++) {
                if ((image.getRGB(col, row) >>> 24) == 0) count++;
            }
        }
        return count;
    }

    private static void layered(YsmRenderType original) {
        YsmRenderType type = VanillaPlayerSkin.renderType(original);
        verifyLayered(type, original.getTexture(), original.isCull());
    }

    private static void verifyLayered(YsmRenderType type, ResourceLocation skin, boolean cull) {
        check(type != null && type.getTexture() == skin, "draw the exact resolved skin");
        check(type.isCull() == cull, "preserve culling");
        check(type.isBlend() && type.isAlphaTest() && type.getAlphaRef() == 0.0F, "blend and discard only alpha 0");
    }

    private static ResourceLocation id(String path) {
        return new ResourceLocation("ysmu", ModelIdUtil.getInternalModelId(path));
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
