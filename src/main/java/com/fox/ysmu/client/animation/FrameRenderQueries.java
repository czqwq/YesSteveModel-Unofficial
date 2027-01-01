package com.fox.ysmu.client.animation;

import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.molang.MolangFrameContext;
import com.fox.ysmu.client.entity.CustomGuiPlayerEntity;
import com.fox.ysmu.client.entity.CustomPlayerEntity;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.MolangStringPool;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.molang.util.PersonView;

/** Upstream RenderBuiltins.java:32-69. Manual sub-model passes have no player animation event. */
public final class FrameRenderQueries {

    private FrameRenderQueries() {}

    public static final Set<String> FUNCTIONS = Set.of(
        "ysm.person_view",
        "query.is_first_person",
        "ysm.rendering_in_inventory",
        "ysm.rendering_in_paperdoll",
        "ysm.rendering_in_shadow",
        "ysm.texture_name");

    static int personView(boolean local, int camera, RenderContext pass) {
        // 1.7 has no level bit. The unmarked context is the level pass.
        return local && (pass.firstPersonMod() || !pass.inventory() && !pass.paperDoll() && !pass.irisShadow()) ? camera
            : PersonView.THIRD_PERSON_FRONT;
    }

    public static void bind(MolangParser parser, Entity subject, AnimationEvent<?> event) {
        var pass = event == null ? MolangFrameContext.getRenderContext() : event.getRenderContext();
        var mc = Minecraft.getMinecraft();
        boolean local = mc != null && subject != null && subject == mc.thePlayer;
        bind(parser, event, pass, local, local ? mc.gameSettings.thirdPersonView : PersonView.THIRD_PERSON_FRONT);
    }

    static void bind(MolangParser parser, AnimationEvent<?> event, RenderContext pass, boolean local, int camera) {
        int view = personView(local, camera, pass);
        parser.setValue("ysm.person_view", view);
        parser.setValue("query.is_first_person", view == PersonView.FIRST_PERSON ? 1 : 0);
        parser.setValue("ysm.rendering_in_shadow", pass.irisShadow() ? 1 : 0);
        parser.setValue(
            "ysm.rendering_in_inventory",
            pass.inventory() || event != null && event.getAnimatable() instanceof CustomGuiPlayerEntity ? 1 : 0);
        parser.setValue("ysm.rendering_in_paperdoll", pass.paperDoll() ? 1 : 0);
        parser.setValue("ysm.texture_name", event == null ? MolangStringPool.EMPTY_ID : textureName(event));
    }

    /**
     * The pooled id of the frame animatable's selected texture name, or 0 - the pooled empty string, upstream's answer
     * for an animatable that is not a {@code CustomPlayerEntity} - when there is none.
     */
    public static double textureName(AnimationEvent<?> animationEvent) {
        if (animationEvent == null || !(animationEvent.getAnimatable() instanceof CustomPlayerEntity customPlayer)) {
            return MolangStringPool.EMPTY_ID;
        }
        return MolangStringPool.intern(textureNameOf(customPlayer.getTexture()));
    }

    /**
     * Upstream's {@code removeExtension(baseName(path))} ({@code RawModelAssembler.java:526-528}): the last path
     * segment of the texture id with its extension removed. The port's texture ids are {@code <modelId>/<name>}
     * ({@code ClientModelManager#uploadTextures:1834} over the {@code ModelIdUtil#getSubModelId} rule), and that
     * {@code <name>} is the pack's own texture key with its file extension (folder models keep it -
     * {@code YSMFolderDeserializer:364} stores the file name with extension), so removing the extension is what
     * reproduces the key a pack writes in its animation files.
     */
    public static String textureNameOf(ResourceLocation textureId) {
        if (textureId == null) {
            return "";
        }
        String name = ModelIdUtil.getSubNameFromId(textureId);
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
