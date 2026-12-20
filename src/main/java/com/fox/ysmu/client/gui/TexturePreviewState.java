package com.fox.ysmu.client.gui;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelMetadataRegistry;
import com.fox.ysmu.client.animation.AnimationRegister;

/** PlayerTextureScreen.java:40-73,216-258,339-354,405-455 in upstream 9f11443. */
final class TexturePreviewState {

    static final int TEXTURES_PER_PAGE = 4;
    static final int ANIMATIONS_PER_PAGE = 11;

    List<ResourceLocation> textures = Collections.emptyList();
    List<String> animations = Collections.emptyList();
    int texturePage;
    int animationPage;
    ResourceLocation texture;
    String selectedAnimation;
    float posX;
    float posY;
    float scale;
    float yaw;
    float pitch;
    boolean showGround = true;

    TexturePreviewState() {
        resetView();
    }

    void resetView() {
        posX = 0;
        posY = -60;
        scale = 80;
        yaw = 165;
        pitch = -5;
    }

    void textures(List<ResourceLocation> source, ResourceLocation current) {
        // The connection's list order also determines the default texture. Only sort the copy owned by this page.
        var sorted = new ArrayList<>(source);
        sorted.sort(Comparator.comparing(ClientModelMetadataRegistry::textureName));
        textures = sorted;
        texturePage = Math.min(texturePage, maxTexturePage());
        if (!textures.contains(texture)) {
            texture = textures.contains(current) ? current : textures.isEmpty() ? null : textures.get(0);
        }
    }

    void animations(Collection<String> names) {
        var sorted = new ArrayList<String>();
        for (String name : names) {
            if (!name.startsWith("——")) sorted.add(name);
        }
        Collections.sort(sorted);
        animations = sorted;
        if (!animations.contains(selectedAnimation)) selectedAnimation = null;
        animationPage = Math.min(animationPage, maxAnimationPage());
    }

    int maxTexturePage() {
        return Math.max(0, (textures.size() - 1) / TEXTURES_PER_PAGE);
    }

    int maxAnimationPage() {
        return Math.max(0, (animations.size() - 1) / ANIMATIONS_PER_PAGE);
    }

    String previewAnimation() {
        return selectedAnimation == null ? AnimationRegister.IDLE : selectedAnimation;
    }

    boolean soundInteraction(boolean previewHovered) {
        return selectedAnimation != null || previewHovered;
    }

    void drag(int button, float dx, float dy) {
        if (button == 0) {
            yaw += 1.5f * dx;
            pitch = Math.max(-90, Math.min(90, pitch - dy));
        } else if (button == 1) {
            posX += dx;
            posY += dy;
        }
    }

    void zoom(float delta) {
        scale = Math.max(18, Math.min(360, scale + delta * 0.07f * scale));
    }
}
