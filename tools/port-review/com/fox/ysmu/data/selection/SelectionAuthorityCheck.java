package com.fox.ysmu.data.selection;

import net.minecraft.util.ResourceLocation;

/** Offline regression checks for same-producer texture authority and pending-intent retirement. */
public final class SelectionAuthorityCheck {

    private static int checks;

    public static void main(String[] args) {
        ResourceLocation model = new ResourceLocation("ysmu", "rabbit");
        ResourceLocation first = new ResourceLocation("ysmu", "rabbit/first.png");
        ResourceLocation second = new ResourceLocation("ysmu", "rabbit/second.png");
        require(
            ClientSelectionOwner.isStaleTextureAuthority(7, model, first, 7, model, second),
            "older same-token texture response is rejected after the newer choice committed");
        require(
            !ClientSelectionOwner.isStaleTextureAuthority(7, model, second, 7, model, second),
            "matching authority response is accepted");
        require(
            !ClientSelectionOwner.isStaleTextureAuthority(0, model, first, 7, model, second),
            "zero-token authority reset remains accepted");
        require(
            !ClientSelectionOwner.isStaleTextureAuthority(7, model, first, 6, model, second),
            "different producer token remains governed by the ordinary intent floor");
        require(
            !ClientSelectionOwner.pendingIsSuperseded(7, model, first, 7, model, second),
            "an older reply does not retire a newer pending texture for the same producer");
        require(
            ClientSelectionOwner.pendingIsSuperseded(7, model, second, 7, model, second),
            "the matching response retires its pending intent");
        require(
            ClientSelectionOwner.pendingIsSuperseded(8, model, second, 7, model, second),
            "a later producer response retires an older pending intent");
        System.out.println("SELECTION_AUTHORITY_RESULT checks=" + checks + " fail=0");
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }
}
