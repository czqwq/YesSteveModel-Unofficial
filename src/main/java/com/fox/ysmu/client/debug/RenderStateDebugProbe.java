package com.fox.ysmu.client.debug;

import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import javax.vecmath.Matrix3f;
import javax.vecmath.Matrix4f;
import javax.vecmath.Vector3f;

import net.geckominecraft.client.renderer.GlStateManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemRenderer;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ModelTargetRetention;
import com.fox.ysmu.client.entity.CustomPlayerEntity;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.client.renderer.FirstPersonHandRenderer;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.IAnimatable;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.geo.GeoReplacedEntityRenderer;
import software.bernie.geckolib3.geo.IGeoRenderer;
import software.bernie.geckolib3.geo.RenderHurtColor;
import software.bernie.geckolib3.geo.YsmRenderType;
import software.bernie.geckolib3.geo.material.BakedFace;
import software.bernie.geckolib3.geo.material.MaterialBake;
import software.bernie.geckolib3.geo.material.MaterialDrawSession;
import software.bernie.geckolib3.geo.material.MaterialSource;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoCube;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.geo.render.built.GeoQuad;
import software.bernie.geckolib3.geo.render.built.GeoVertex;
import software.bernie.geckolib3.model.AnimatedGeoModel;
import software.bernie.geckolib3.model.provider.GeoModelProvider;

/** Opt-in checks against the client's real GL context; inert without YSMU_DEBUG_RENDER_STATE=1. */
final class RenderStateDebugProbe {

    private int pass;
    private int fail;

    static boolean enabled() {
        return "1".equals(System.getenv("YSMU_DEBUG_RENDER_STATE"));
    }

    void run(Minecraft mc) {
        check("external GL mutations", this::externalState);
        check("Java emissive batches", () -> emissive(false, true));
        check("Java initially unlit", () -> emissive(false, false));
        check("native traversal emissive batches", () -> emissive(true, true));
        check("native traversal initially unlit", () -> emissive(true, false));
        check("first opaque material state", this::material);
        check("layered player skin and rejected draw", this::layeredPlayerSkin);
        check("hurt lightmap and nested state", () -> hurt(mc));
        check("hurt visibility and single overlay", () -> visibility(mc));
        check("pending first-person applied model", () -> appliedArm(mc));
        ysmu.LOG.info("[YSMU-DEBUG][RENDER-STATE] RESULT pass={} fail={}", pass, fail);
    }

    private void check(String name, Checked action) {
        float savedX = OpenGlHelper.lastBrightnessX;
        float savedY = OpenGlHelper.lastBrightnessY;
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        GL11.glPushMatrix();
        try {
            action.run();
            require(GL11.glGetError() == GL11.GL_NO_ERROR, "GL error after " + name);
            pass++;
            ysmu.LOG.info("[YSMU-DEBUG][RENDER-STATE] PASS {}", name);
        } catch (Exception | AssertionError failure) {
            fail++;
            ysmu.LOG.error("[YSMU-DEBUG][RENDER-STATE] FAIL " + name, failure);
        } finally {
            GL11.glPopMatrix();
            GL11.glPopAttrib();
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, savedX, savedY);
        }
    }

    private void externalState() {
        GlStateManager.disableLighting();
        GL11.glEnable(GL11.GL_LIGHTING);
        GlStateManager.disableLighting();
        require(!GL11.glIsEnabled(GL11.GL_LIGHTING), "external lighting enable must be overridden");
        GlStateManager.enableAlpha();
        GL11.glDisable(GL11.GL_ALPHA_TEST);
        GlStateManager.enableAlpha();
        require(GL11.glIsEnabled(GL11.GL_ALPHA_TEST), "external alpha disable must be overridden");
        GlStateManager.alphaFunc(GL11.GL_GREATER, .1f);
        GL11.glAlphaFunc(GL11.GL_ALWAYS, .5f);
        GlStateManager.alphaFunc(GL11.GL_GREATER, .1f);
        require(GL11.glGetInteger(GL11.GL_ALPHA_TEST_FUNC) == GL11.GL_GREATER, "alpha function");
        GlStateManager.depthMask(true);
        GL11.glDepthMask(false);
        GlStateManager.depthMask(true);
        require(GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK), "depth mask");
        GlStateManager.depthFunc(GL11.GL_LEQUAL);
        GL11.glDepthFunc(GL11.GL_EQUAL);
        GlStateManager.depthFunc(GL11.GL_LEQUAL);
        require(GL11.glGetInteger(GL11.GL_DEPTH_FUNC) == GL11.GL_LEQUAL, "depth function");
        GlStateManager.blendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glBlendFunc(GL11.GL_ONE, GL11.GL_ZERO);
        GlStateManager.blendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        require(GL11.glGetInteger(GL11.GL_BLEND_SRC) == GL11.GL_SRC_ALPHA, "blend factors");
        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        OpenGlHelper.setActiveTexture(OpenGlHelper.lightmapTexUnit);
        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        require(GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE) == OpenGlHelper.defaultTexUnit, "active unit");
        int texture = GL11.glGenTextures();
        try {
            GlStateManager.bindTexture(texture);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GlStateManager.bindTexture(texture);
            require(GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D) == texture, "texture binding");
            OpenGlHelper.setActiveTexture(OpenGlHelper.lightmapTexUnit);
            GL11.glEnable(GL11.GL_TEXTURE_2D);
            GlStateManager.disableTexture2D();
            require(!GL11.glIsEnabled(GL11.GL_TEXTURE_2D), "operate on actual active unit");
        } finally {
            GL11.glDeleteTextures(texture);
        }
    }

    private void emissive(boolean nativeWalk, boolean initiallyLit) {
        if (initiallyLit) GL11.glEnable(GL11.GL_LIGHTING);
        else GL11.glDisable(GL11.GL_LIGHTING);
        RecordingTessellator tess = new RecordingTessellator();
        FixtureRenderer renderer = new FixtureRenderer();
        GeoBone ordinary = new GeoBone();
        GeoBone glow = new GeoBone();
        ordinary.nativeBoneIndex = glow.nativeBoneIndex = 0;
        ordinary.childCubes.add(cube());
        glow.childCubes.add(cube());
        glow.setModelRendererName("ysmGlowHalo");
        OpenGlHelper.setActiveTexture(OpenGlHelper.lightmapTexUnit);
        if (initiallyLit) GL11.glEnable(GL11.GL_TEXTURE_2D);
        else GL11.glDisable(GL11.GL_TEXTURE_2D);
        OpenGlHelper.setActiveTexture(OpenGlHelper.defaultTexUnit);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 192, 224);
        tess.startDrawing(GL11.GL_QUADS);
        for (int level : new int[] { -1, 15, 3, 0, -1 }) {
            GeoBone bone = level < 0 ? ordinary : glow;
            if (level != 15) bone.setRenderGlow(level);
            if (nativeWalk) renderer.renderRecursivelyNative(tess, null, bone, 1, 1, 1, 1, 1L);
            else renderer.renderRecursively(tess, null, bone, 1, 1, 1, 1);
        }
        tess.draw();
        require(
            tess.lighting.equals(Arrays.asList(initiallyLit, false, false, false, initiallyLit)),
            "submission lighting=" + tess.lighting);
        require(tess.lightX.equals(Arrays.asList(192F, 240F, 48F, 0F, 192F)), "block light=" + tess.lightX);
        require(tess.lightY.equals(Arrays.asList(224F, 240F, 48F, 0F, 224F)), "sky light=" + tess.lightY);
        require(GL11.glIsEnabled(GL11.GL_LIGHTING) == initiallyLit, "restore original lighting");
        OpenGlHelper.setActiveTexture(OpenGlHelper.lightmapTexUnit);
        require(GL11.glIsEnabled(GL11.GL_TEXTURE_2D) == initiallyLit, "preserve lightmap enablement");
        OpenGlHelper.setActiveTexture(OpenGlHelper.defaultTexUnit);
    }

    private void layeredPlayerSkin() {
        var abort = new IllegalStateException("stop before tessellation");
        var fixture = new FixtureRenderer() {

            @Override
            public void renderLate(GeoModel model, Object entity, float ticks, float r, float g, float b, float a) {
                require(GL11.glIsEnabled(GL11.GL_BLEND), "keep translucent skin overlays");
                require(
                    GL11.glIsEnabled(GL11.GL_ALPHA_TEST)
                        && GL11.glGetInteger(GL11.GL_ALPHA_TEST_FUNC) == GL11.GL_GREATER
                        && GL11.glGetFloat(GL11.GL_ALPHA_TEST_REF) == 0.0F,
                    "discard transparent skin pixels");
                require(!GL11.glIsEnabled(GL11.GL_CULL_FACE), "preserve cutout model culling");
                throw abort;
            }
        };
        try {
            var skin = new ResourceLocation("textures/entity/player/wide/steve.png");
            fixture.render(new GeoModel(), null, YsmRenderType.layeredSkin(skin, false), 0, 1, 1, 1, 1);
            throw new AssertionError("expected draw hook rejection");
        } catch (IllegalStateException failure) {
            if (failure != abort) throw failure;
        }
        require(
            GL11.glIsEnabled(GL11.GL_ALPHA_TEST) && GL11.glGetInteger(GL11.GL_ALPHA_TEST_FUNC) == GL11.GL_GREATER
                && Math.abs(GL11.glGetFloat(GL11.GL_ALPHA_TEST_REF) - 0.1F) < 0.005F
                && !GL11.glIsEnabled(GL11.GL_BLEND)
                && GL11.glIsEnabled(GL11.GL_CULL_FACE),
            "restore host material");
    }

    private void material() {
        FixtureTexture texture = new FixtureTexture();
        RecordingTessellator tess = new RecordingTessellator();
        tess.startDrawing(GL11.GL_QUADS);
        MaterialDrawSession session = MaterialDrawSession.begin(false, YsmRenderType.translucent(null));
        try {
            session.restoreSource(texture, texture.getGlTextureId());
            session.setLit(false);
            Matrix4f model = new Matrix4f();
            model.setIdentity();
            Matrix3f normal = new Matrix3f();
            normal.setIdentity();
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 80, 80);
            require(session.collect(cube(), model, normal, 1, 1, 1, 1), "fixture must use classified path");
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 160, 160);
            require(session.collect(cube(), model, normal, 1, 1, 1, 1), "distinct classified light");
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 144, 208);
            GL11.glEnable(GL11.GL_LIGHTING);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_ALPHA_TEST);
            GL11.glEnable(GL11.GL_POLYGON_OFFSET_FILL);
            session.drain(tess);
            require(tess.lighting.equals(Arrays.asList(false, false)), "both faces unlit");
            require(
                tess.lightX.equals(Arrays.asList(80F, 160F)) && tess.lightY.equals(Arrays.asList(80F, 160F)),
                "deferred face retains lightmap");
            require(
                OpenGlHelper.lastBrightnessX == 144 && OpenGlHelper.lastBrightnessY == 208,
                "drain restores parent lightmap");
            require(tess.blend.equals(Arrays.asList(false, false)), "first opaque group disables blending");
            require(tess.alpha.equals(Arrays.asList(true, true)), "first opaque group enables alpha test");
            require(tess.offset.equals(Arrays.asList(false, false)), "first non-flat face disables polygon offset");
        } finally {
            session.close(tess);
            tess.draw();
            texture.deleteGlTexture();
        }
    }

    private void hurt(Minecraft mc) {
        int savedHurt = mc.thePlayer.hurtTime;
        mc.thePlayer.hurtTime = 5;
        try {
            for (boolean enabled : new boolean[] { false, true }) {
                OpenGlHelper.setActiveTexture(OpenGlHelper.lightmapTexUnit);
                if (enabled) GL11.glEnable(GL11.GL_TEXTURE_2D);
                else GL11.glDisable(GL11.GL_TEXTURE_2D);
                require(RenderHurtColor.set(mc.thePlayer, 0), "hurt pass starts");
                require(RenderHurtColor.set(mc.thePlayer, 0), "nested hurt pass starts");
                RenderHurtColor.unset();
                require(!GL11.glIsEnabled(GL11.GL_TEXTURE_2D), "nested pop preserves outer disabled texture");
                RenderHurtColor.unset();
                require(
                    GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE) == OpenGlHelper.lightmapTexUnit,
                    "active unit restored");
                require(GL11.glIsEnabled(GL11.GL_TEXTURE_2D) == enabled, "lightmap restored");
            }
        } finally {
            mc.thePlayer.hurtTime = savedHurt;
        }
    }

    private void visibility(Minecraft mc) {
        OverlayRenderer renderer = new OverlayRenderer();
        int savedHurt = mc.thePlayer.hurtTime;
        boolean invisible = mc.thePlayer.isInvisible();
        try {
            mc.thePlayer.hurtTime = 5;
            mc.thePlayer.setInvisible(false);
            renderer.doRender(mc.thePlayer, 0, 0, 0, 0, 0);
            require(
                renderer.bodies == 1 && renderer.overlays == 1,
                "visible body/overlay=" + renderer.bodies + "/" + renderer.overlays);
            renderer.retireAfterBody = true;
            renderer.bodies = renderer.overlays = 0;
            renderer.doRender(mc.thePlayer, 0, 0, 0, 0, 0);
            require(renderer.bodies == 1 && renderer.overlays == 0, "retired body cannot run the hurt pass");
            renderer.retireAfterBody = false;
            mc.thePlayer.setInvisible(true);
            renderer.bodies = renderer.overlays = 0;
            renderer.doRender(mc.thePlayer, 0, 0, 0, 0, 0);
            require(
                renderer.bodies == 0 && renderer.overlays == 0,
                "invisible body/overlay=" + renderer.bodies + "/" + renderer.overlays);
        } finally {
            mc.thePlayer.hurtTime = savedHurt;
            mc.thePlayer.setInvisible(invisible);
        }
    }

    @SuppressWarnings("unchecked")
    private void appliedArm(Minecraft mc) throws Exception {
        AppliedModelRegistry.Applied applied = AppliedModelRegistry.applied(mc.thePlayer);
        require(applied != null, "body must have an applied model");
        ResourceLocation root = ModelIdUtil.getModelIdFromMainId(applied.mainModelId());
        ResourceLocation pending = ClientModelManager.MODELS.keySet()
            .stream()
            .filter(id -> !id.equals(root))
            .findFirst()
            .orElseThrow();
        Set<ResourceLocation> ready = (Set<ResourceLocation>) field(ClientModelManager.class, "GEOMETRY_READY")
            .get(null);
        ExtendedModelInfo eep = ExtendedModelInfo.get(mc.thePlayer);
        require(eep != null && eep.hasSelection(), "arm probe needs a committed selection");
        ResourceLocation selected = eep.getModelId(), selectedTexture = eep.getSelectTexture();
        // ModelInfoCapability.java:28-36 and CommittedSelection.java:12-30 keep the publication, location
        // and producer together. Restoring only the render keys retires the capture's selection intent.
        var publication = eep.getSelection();
        var location = eep.getSelectionLocation();
        long intent = eep.getSelectionIntent();
        boolean dirty = eep.isDirty();
        int view = mc.gameSettings.thirdPersonView;
        boolean hiddenGui = mc.gameSettings.hideGUI;
        ItemRenderer items = mc.entityRenderer.itemRenderer;
        ItemStack held = items.itemToRender;
        boolean wasReady = ready.remove(pending);
        try {
            mc.gameSettings.thirdPersonView = 0;
            mc.gameSettings.hideGUI = false;
            items.itemToRender = null;
            eep.setModelAndTexture(pending, applied.textureId());
            Method resolve = FirstPersonHandRenderer.class.getDeclaredMethod(
                "getCustomHandRenderContext",
                Minecraft.class,
                EntityPlayer.class,
                ItemRenderer.class);
            resolve.setAccessible(true);
            Object context = resolve.invoke(null, mc, mc.thePlayer, items);
            require(context != null, "pending selection must retain applied arm");
            CustomPlayerEntity arm = (CustomPlayerEntity) field(context.getClass(), "customPlayer").get(context);
            require(
                applied.mainModelId()
                    .equals(arm.getMainModel()),
                "applied main id must not get a second /main");
            require(
                applied.textureId()
                    .equals(field(context.getClass(), "texture").get(context)),
                "applied texture retained");
        } finally {
            items.itemToRender = held;
            mc.gameSettings.thirdPersonView = view;
            mc.gameSettings.hideGUI = hiddenGui;
            if (wasReady) ready.add(pending);
            eep.commitSelection(selected, selectedTexture, publication, location, intent);
            eep.setDirty(dirty);
            // The hand lookup also replaced the player's requested target, independently of the applied body.
            ModelTargetRetention.request(mc.thePlayer, selected);
        }
        require(
            selected.equals(eep.getModelId()) && selectedTexture.equals(eep.getSelectTexture())
                && Objects.equals(publication, eep.getSelection())
                && Objects.equals(location, eep.getSelectionLocation())
                && intent == eep.getSelectionIntent()
                && dirty == eep.isDirty(),
            "arm probe must preserve the committed selection");
    }

    private static GeoCube cube() {
        GeoCube cube = GeoCube.createFromPolyMesh(null, null);
        cube.size.set(1, 1, 1);
        cube.quads = new GeoQuad[] { new GeoQuad(
            new GeoVertex[] { new GeoVertex(0, 0, 0), new GeoVertex(1, 0, 0), new GeoVertex(1, 1, 0),
                new GeoVertex(0, 1, 0) },
            new Vector3f(0, 0, 1)) };
        return cube;
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field result = owner.getDeclaredField(name);
        result.setAccessible(true);
        return result;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private interface Checked {

        void run() throws Exception;
    }

    /** Real vertex emission and real GL state; only GPU submission is replaced to record the batch boundary. */
    private static final class RecordingTessellator extends Tessellator {

        final List<Boolean> lighting = new ArrayList<>(), blend = new ArrayList<>(), alpha = new ArrayList<>(),
            offset = new ArrayList<>();
        final List<Float> lightX = new ArrayList<>(), lightY = new ArrayList<>();

        @Override
        public int draw() {
            try {
                int count = field(Tessellator.class, "vertexCount").getInt(this);
                if (count > 0) {
                    lighting.add(GL11.glIsEnabled(GL11.GL_LIGHTING));
                    lightX.add(OpenGlHelper.lastBrightnessX);
                    lightY.add(OpenGlHelper.lastBrightnessY);
                    blend.add(GL11.glIsEnabled(GL11.GL_BLEND));
                    alpha.add(GL11.glIsEnabled(GL11.GL_ALPHA_TEST));
                    offset.add(GL11.glIsEnabled(GL11.GL_POLYGON_OFFSET_FILL));
                }
                field(Tessellator.class, "isDrawing").setBoolean(this, false);
                for (String name : new String[] { "vertexCount", "rawBufferIndex", "addedVertices" })
                    field(Tessellator.class, name).setInt(this, 0);
                return count * 32;
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }
    }

    private static class FixtureRenderer implements IGeoRenderer<Object> {

        @Override
        public GeoModelProvider getGeoModelProvider() {
            return null;
        }

        @Override
        public ResourceLocation getTextureLocation(Object entity) {
            return null;
        }

        @Override
        public boolean renderBoneCubesNative(Tessellator tess, GeoBone bone, long geometry, int index, int argb,
            float r, float g, float b, float a) {
            renderBoneCubes(tess, bone, r, g, b, a);
            return true;
        }
    }

    private static final class FixtureTexture extends AbstractTexture implements MaterialSource {

        private final List<BakedFace> faces;

        FixtureTexture() {
            BufferedImage pixels = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
            pixels.setRGB(0, 0, 0xffffffff);
            faces = MaterialBake.bake(cube().quads, pixels, false);
        }

        @Override
        public void loadTexture(IResourceManager manager) {}

        @Override
        public boolean materialAvailable() {
            return true;
        }

        @Override
        public List<BakedFace> materialFaces(GeoCube cube, boolean cull) {
            return faces;
        }
    }

    private static final class FixtureModel extends AnimatedGeoModel<CustomPlayerEntity> {

        private final GeoModel model = new GeoModel();

        @Override
        public void setMolangQueries(IAnimatable entity, double tick) {}

        @Override
        public GeoModel getModel(ResourceLocation id) {
            return model;
        }

        @Override
        public ResourceLocation getModelLocation(CustomPlayerEntity entity) {
            return new ResourceLocation("ysmu", "default/main");
        }

        @Override
        public ResourceLocation getTextureLocation(CustomPlayerEntity entity) {
            return new ResourceLocation("ysmu", "default/default.png");
        }

        @Override
        public ResourceLocation getAnimationFileLocation(CustomPlayerEntity entity) {
            return null;
        }

        @Override
        public void setLivingAnimations(CustomPlayerEntity entity, Integer id, AnimationEvent event) {}
    }

    private static final class OverlayRenderer extends GeoReplacedEntityRenderer<CustomPlayerEntity> {

        int bodies, overlays;
        boolean retireAfterBody;

        OverlayRenderer() {
            super(new FixtureModel(), new CustomPlayerEntity());
        }

        @Override
        protected boolean canConsume(GeoModel model, EntityLivingBase target, CustomPlayerEntity owner) {
            return !retireAfterBody || bodies == 0;
        }

        @Override
        public void render(GeoModel model, Object entity, YsmRenderType type, float ticks, float r, float g, float b,
            float a) {
            bodies++;
        }

        @Override
        public void renderEarly(GeoModel model, Object entity, float ticks, float r, float g, float b, float a) {
            overlays++;
        }

        @Override
        public void renderAfter(GeoModel model, Object entity, float ticks, float r, float g, float b, float a) {}

        @Override
        protected void passSpecialRender(EntityLivingBase entity, double x, double y, double z) {}
    }
}
