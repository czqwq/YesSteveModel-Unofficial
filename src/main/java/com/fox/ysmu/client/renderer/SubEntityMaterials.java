package com.fox.ysmu.client.renderer;

import java.util.List;

import javax.annotation.Nullable;

import net.geckominecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;

import org.lwjgl.opengl.GL11;

import com.fox.ysmu.client.ClientModelManager;

import software.bernie.geckolib3.geo.IGeoRenderer;
import software.bernie.geckolib3.geo.YsmRenderType;
import software.bernie.geckolib3.geo.material.MaterialDrawSession;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.util.TessellatorBufferKeep;

/** GeoProjectilesRenderer.java:35-58 and GeoEntityRenderer.java:33-54 select materials per target. */
final class SubEntityMaterials {

    private SubEntityMaterials() {}

    // AnimatableEntity.java:767-769 and ModelManifestLookup.java:13-28. Neither role requests a player skin.
    @Nullable
    static ResourceLocation texture(ResourceLocation geometry, GeoModel model,
        @Nullable List<ResourceLocation> textures) {
        if (textures == null || textures.isEmpty()) return null;
        String prefix = geometry.getResourcePath() + "_";
        String name = model.properties == null ? null : model.properties.getDefaultTexture();
        String selected = name == null || name.isEmpty() ? null : prefix + name;
        ResourceLocation first = null;
        for (ResourceLocation texture : textures) {
            String path = texture.getResourcePath();
            if (!geometry.getResourceDomain()
                .equals(texture.getResourceDomain()) || !path.startsWith(prefix)) continue;
            if (path.equals(selected)) return texture;
            if (first == null) first = texture;
        }
        return first;
    }

    static YsmRenderType renderType(IGeoRenderer<?> renderer, ResourceLocation texture) {
        return renderer.getRenderType(texture, true, false, ClientModelManager.TRANSLUCENT_TEXTURES.contains(texture));
    }

    // The shared player renderEarly() would apply the player's width/height scale a second time.
    // Preserve the dispatcher transform and collect all roots of this target in the same material pass.
    @SuppressWarnings("unchecked")
    static void draw(IGeoRenderer<?> renderer, Entity entity, GeoModel model, ResourceLocation texture) {
        YsmRenderType type = renderType(renderer, texture);
        Tessellator builder = Tessellator.instance;
        builder.startDrawing(GL11.GL_QUADS);
        try {
            if (type.isCull()) GlStateManager.enableCull();
            else GlStateManager.disableCull();
            if (type.isAlphaTest()) {
                GlStateManager.enableAlpha();
                GlStateManager.alphaFunc(GL11.GL_GREATER, type.getAlphaRef());
            } else {
                GlStateManager.disableAlpha();
            }
            if (type.isBlend()) {
                GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                GlStateManager.enableBlend();
            } else {
                GlStateManager.disableBlend();
            }
            GL11.glEnable(GL11.GL_TEXTURE_2D);
            MaterialDrawSession session = MaterialDrawSession.begin(model, type, 1.0F);
            try {
                for (var root : model.topLevelBones) {
                    ((IGeoRenderer<Entity>) renderer).renderRecursively(builder, entity, root, 1, 1, 1, 1);
                }
            } finally {
                session.close(builder);
            }
            TessellatorBufferKeep.draw(builder);
        } catch (Throwable failure) {
            // startDrawing succeeded, so only our batch is discarded before the dispatcher tries vanilla.
            try {
                TessellatorDrawRecovery.discardOwnedBatch(builder);
            } catch (Throwable recoveryFailure) {
                failure.addSuppressed(recoveryFailure);
            }
            throw failure;
        } finally {
            GlStateManager.disableBlend();
            GlStateManager.enableAlpha();
            GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1F);
            GlStateManager.enableCull();
        }
    }
}
