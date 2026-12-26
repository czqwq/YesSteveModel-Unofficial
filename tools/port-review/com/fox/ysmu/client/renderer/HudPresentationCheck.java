package com.fox.ysmu.client.renderer;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.render.AppliedModelRegistry.Applied;
import com.fox.ysmu.client.renderer.HudPreviewCache.Presentation;

public final class HudPresentationCheck {

    private HudPresentationCheck() {}

    public static void verify() {
        var fallback = new Presentation(false, null);
        var vanilla = new Presentation(true, null);
        if (fallback.equals(vanilla) || vanilla.equals(fallback))
            throw new AssertionError("Disabling and restoring the intrinsic fallback must both refresh the HUD");
        var model = new ResourceLocation("ysmu", "m");
        var applied = new Applied(model, new ResourceLocation("ysmu", "m/a.png"));
        var changed = new Applied(model, new ResourceLocation("ysmu", "m/b.png"));
        if (!vanilla.equals(new Presentation(true, applied)))
            throw new AssertionError("Changes to a hidden model must not invalidate vanilla");
        var shown = new Presentation(false, applied);
        if (shown.equals(vanilla) || shown.equals(fallback) || shown.equals(new Presentation(false, changed))
            || !shown.equals(new Presentation(false, applied)))
            throw new AssertionError("HUD presentation must compare visible model and texture");
    }
}
