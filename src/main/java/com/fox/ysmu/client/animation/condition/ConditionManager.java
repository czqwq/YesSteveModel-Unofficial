package com.fox.ysmu.client.animation.condition;

import java.util.Map;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.AnimationDomain;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.ysmu;
import com.google.common.collect.Maps;

public class ConditionManager {

    public static Map<ResourceLocation, ConditionalSwing> SWING = Maps.newHashMap();
    // A-02: 1.20.1 keeps a second swing table for the off hand (swing_offhand$/#/: prefixes). Without it every
    // swing_offhand* name was silently unregistered and unusable.
    public static Map<ResourceLocation, ConditionalSwing> SWING_OFFHAND = Maps.newHashMap();
    public static Map<ResourceLocation, ConditionalUse> USE_MAINHAND = Maps.newHashMap();
    public static Map<ResourceLocation, ConditionalUse> USE_OFFHAND = Maps.newHashMap();
    public static Map<ResourceLocation, ConditionalHold> HOLD_MAINHAND = Maps.newHashMap();
    public static Map<ResourceLocation, ConditionalHold> HOLD_OFFHAND = Maps.newHashMap();
    public static Map<ResourceLocation, ConditionArmor> ARMOR = Maps.newHashMap();
    // B-04: upstream also classifies the riding names (`vehicle$…` / `passenger$…`) and drives two dedicated
    // controllers with them (ConditionManager.java:14-16,26-29 there). The port had no route for either prefix, so a
    // pack's per-vehicle and per-passenger clips could never play.
    public static Map<ResourceLocation, ConditionalVehicle> VEHICLE = Maps.newHashMap();
    public static Map<ResourceLocation, ConditionalPassenger> PASSENGER = Maps.newHashMap();
    /**
     * Upstream keeps one {@code ConditionTAC} per entity's manager ({@code ConditionManager.java:13} there); here one
     * per animation file id.
     */
    public static Map<ResourceLocation, ConditionTAC> TAC = Maps.newHashMap();

    /**
     * ModelRenderTargetAssembler.java:47-54 constructs a fresh table for each installed domain.
     * The 1.7 registry uses animation-file ids, which can survive a reload of that same model.
     */
    public static void install(ResourceLocation id, AnimationStore store) {
        release(id);
        if (store == null || store.isClosed()) return;
        boolean arm = AnimationDomain.isFirstPersonId(id);
        var declared = store.localNames();
        for (String name : store.names()) {
            try {
                if (arm) FPArmConditionManager.addTest(id, name, declared.contains(name));
                else addTest(id, name, declared.contains(name));
            } catch (RuntimeException failure) {
                ysmu.LOG.warn("Failed to register animation condition {} for model {}", name, id, failure);
            }
        }
    }

    /** Retire the exact domain only, leaving the other hand/body store and other models untouched. */
    public static void release(ResourceLocation id) {
        if (AnimationDomain.isFirstPersonId(id)) {
            FPArmConditionManager.release(id);
            return;
        }
        SWING.remove(id);
        SWING_OFFHAND.remove(id);
        USE_MAINHAND.remove(id);
        USE_OFFHAND.remove(id);
        HOLD_MAINHAND.remove(id);
        HOLD_OFFHAND.remove(id);
        ARMOR.remove(id);
        VEHICLE.remove(id);
        PASSENGER.remove(id);
        TAC.remove(id);
    }

    /** ConditionManager.java:6-27 gives each classifier every name, including inherited defaults. */
    public static void addTest(ResourceLocation id, String name, boolean declaredByModel) {
        SWING.computeIfAbsent(id, ignored -> new ConditionalSwing(true))
            .addTest(name);
        SWING_OFFHAND.computeIfAbsent(id, ignored -> new ConditionalSwing(false))
            .addTest(name);
        USE_MAINHAND.computeIfAbsent(id, ignored -> new ConditionalUse(true))
            .addTest(name);
        USE_OFFHAND.computeIfAbsent(id, ignored -> new ConditionalUse(false))
            .addTest(name);
        HOLD_MAINHAND.computeIfAbsent(id, ignored -> new ConditionalHold(true))
            .addTest(name);
        HOLD_OFFHAND.computeIfAbsent(id, ignored -> new ConditionalHold(false))
            .addTest(name);
        ARMOR.computeIfAbsent(id, ignored -> new ConditionArmor())
            .addTest(name);
        VEHICLE.computeIfAbsent(id, ignored -> new ConditionalVehicle())
            .addTest(name);
        PASSENGER.computeIfAbsent(id, ignored -> new ConditionalPassenger())
            .addTest(name);
        TAC.computeIfAbsent(id, ignored -> new ConditionTAC())
            .addTest(name);
        ConditionNameDiagnostics.warnIfUnclassifiable(id, name, declaredByModel);
    }

    /**
     * The armor classifier the asking animatable's own domain registered, which is the choice upstream makes by
     * handing the two entities different managers: the player's own controllers read its {@code ConditionManager}
     * ({@code PlayerModelResources#conditionManager}) and the first-person arm's read its {@code FPArmConditionManager}
     * ({@code client/animation/predicate/FPArmArmorPredicate.java:36}). The port has one caller
     * ({@code AnimationManager#findArmorAnimation}) for both families, so the domain decision lives here, keyed by the
     * same animation-file id the registries are keyed by.
     *
     * @param animationFileId the animatable's animation-file id ({@code CustomPlayerEntity#getAnimation})
     * @return the classifier, or {@code null} when this domain has no table for the model yet
     */
    public static ConditionArmor armorFor(ResourceLocation animationFileId) {
        return AnimationDomain.isFirstPersonId(animationFileId) ? FPArmConditionManager.getArmor(animationFileId)
            : getArmor(animationFileId);
    }

    public static void clear() {
        // The first-person arm's table belongs to the same models and the same connection, so the two are always
        // dropped together; a caller clearing one and not the other would leave the arm testing a stale model's names.
        FPArmConditionManager.clear();
        SWING.clear();
        SWING_OFFHAND.clear();
        USE_MAINHAND.clear();
        USE_OFFHAND.clear();
        HOLD_MAINHAND.clear();
        HOLD_OFFHAND.clear();
        ARMOR.clear();
        VEHICLE.clear();
        PASSENGER.clear();
        TAC.clear();
        ConditionNameDiagnostics.clear();
    }

    public static ConditionalSwing getSwing(ResourceLocation id) {
        return SWING.get(id);
    }

    /**
     * The swing classifier for one hand (A-02). 1.7.10 has no vanilla off-hand slot - Backhand provides it - but
     * the two prefix sets are still kept apart, matching 1.20.1's getSwingMainhand/getSwingOffhand.
     */
    public static ConditionalSwing getSwing(ResourceLocation id, boolean isMainHand) {
        return isMainHand ? SWING.get(id) : SWING_OFFHAND.get(id);
    }

    public static ConditionalSwing getSwingOffhand(ResourceLocation id) {
        return SWING_OFFHAND.get(id);
    }

    public static ConditionalUse getUseMainhand(ResourceLocation id) {
        return USE_MAINHAND.get(id);
    }

    public static ConditionalUse getUseOffhand(ResourceLocation id) {
        return USE_OFFHAND.get(id);
    }

    public static ConditionalHold getHoldMainhand(ResourceLocation id) {
        return HOLD_MAINHAND.get(id);
    }

    public static ConditionalHold getHoldOffhand(ResourceLocation id) {
        return HOLD_OFFHAND.get(id);
    }

    public static ConditionArmor getArmor(ResourceLocation id) {
        return ARMOR.get(id);
    }

    /** The riding classifier for one model, or {@code null} before the model registers any name. */
    public static ConditionalVehicle getVehicle(ResourceLocation id) {
        return VEHICLE.get(id);
    }

    /** The passenger classifier for one model, or {@code null} before the model registers any name. */
    public static ConditionalPassenger getPassenger(ResourceLocation id) {
        return PASSENGER.get(id);
    }

    /**
     * The TacZ per-gun override classifier for one animation file, or {@code null} before the model registers any
     * name. Upstream keeps the instance on the entity's {@code ConditionManager}
     * ({@code ConditionManager.java:13,58-60}
     * there); this port keys it by the same animation-file id as every other classifier here.
     */
    public static ConditionTAC tacFor(ResourceLocation animationFileId) {
        return TAC.get(animationFileId);
    }
}
