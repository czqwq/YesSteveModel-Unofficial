package software.bernie.geckolib3.geo;

import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.entity.EntityLivingBase;

import org.lwjgl.opengl.GL11;

import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * Applies the vanilla 1.7.10 hurt/death red overlay to Geo models.
 */
public final class RenderHurtColor {

    private RenderHurtColor() {}

    public static boolean set(EntityLivingBase entity, float partialTicks) {
        if (!shouldRender(entity)) {
            return false;
        }

        // Upstream carries the hurt tint as a packed overlay, without changing the surrounding texture state
        // (GeoReplacedEntityRenderer.java:121-153). This extra pass is a 1.7.10 adaptation: preserve the actual
        // host state, including GUI draws with the lightmap disabled and callers using another active unit.
        float brightness = entity.getBrightness(partialTicks);
        GL11.glPushAttrib(
            GL11.GL_ENABLE_BIT | GL11.GL_TEXTURE_BIT
                | GL11.GL_COLOR_BUFFER_BIT
                | GL11.GL_DEPTH_BUFFER_BIT
                | GL11.GL_CURRENT_BIT);
        OpenGlHelper.setActiveTexture(OpenGlHelper.lightmapTexUnit);
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        OpenGlHelper.setActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glDisable(GL11.GL_ALPHA_TEST);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glDepthFunc(GL11.GL_EQUAL);
        GL11.glColor4f(brightness, 0.0F, 0.0F, 0.4F);
        return true;
    }

    public static void unset() {
        GL11.glPopAttrib();
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    public static boolean render(IGeoRenderer renderer, GeoModel model, Object animatable, EntityLivingBase entity,
        float partialTicks) {
        if (!set(entity, partialTicks)) {
            return false;
        }

        try {
            float brightness = entity.getBrightness(partialTicks);
            renderer.renderEarly(model, animatable, partialTicks, brightness, 0.0F, 0.0F, 0.4F);
            try {
                renderer.renderLate(model, animatable, partialTicks, brightness, 0.0F, 0.0F, 0.4F);
                Tessellator tessellator = Tessellator.instance;
                tessellator.startDrawing(GL11.GL_QUADS);
                for (GeoBone group : model.topLevelBones) {
                    renderer.renderRecursively(tessellator, animatable, group, brightness, 0.0F, 0.0F, 0.4F);
                }
                tessellator.draw();
            } finally {
                renderer.renderAfter(model, animatable, partialTicks, brightness, 0.0F, 0.0F, 0.4F);
            }
        } finally {
            unset();
        }

        return true;
    }

    public static boolean shouldRender(EntityLivingBase entity) {
        return entity.hurtTime > 0 || entity.deathTime > 0;
    }

}
