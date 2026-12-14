package com.fox.ysmu.client.animation.condition;

import java.util.Map;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.AnimationDomain;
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
     * Registers one animation name of the model proper with every classifier that may later ask for it.
     *
     * @param declaredByModel {@code false} when the name reached the model through the default-animation fallback
     *                        rather than from one of the model's own files; it is still registered (a default clip is
     *                        selectable for every model), but it is not reported against this model - the built-in
     *                        default model's own registration reports it once. See
     *                        {@link ConditionNameDiagnostics#needsWarning}.
     */
    public static void addTest(ResourceLocation id, String name, boolean declaredByModel) {
        SWING.putIfAbsent(id, new ConditionalSwing(true));
        SWING_OFFHAND.putIfAbsent(id, new ConditionalSwing(false));
        USE_MAINHAND.putIfAbsent(id, new ConditionalUse(true)); // true表示主手
        USE_OFFHAND.putIfAbsent(id, new ConditionalUse(false)); // false表示副手
        HOLD_MAINHAND.putIfAbsent(id, new ConditionalHold(true));
        HOLD_OFFHAND.putIfAbsent(id, new ConditionalHold(false));
        ARMOR.putIfAbsent(id, new ConditionArmor());
        VEHICLE.putIfAbsent(id, new ConditionalVehicle());
        PASSENGER.putIfAbsent(id, new ConditionalPassenger());
        TAC.putIfAbsent(id, new ConditionTAC());

        ConditionalSwing conditionalSwing = SWING.get(id);
        ConditionalSwing conditionalSwingOffhand = SWING_OFFHAND.get(id);
        ConditionalUse conditionalUseMainhand = USE_MAINHAND.get(id);
        ConditionalUse conditionalUseOffhand = USE_OFFHAND.get(id);
        ConditionalHold conditionalHoldMainhand = HOLD_MAINHAND.get(id);
        ConditionalHold conditionalHoldOffhand = HOLD_OFFHAND.get(id);
        ConditionArmor conditionArmor = ARMOR.get(id);
        ConditionalVehicle conditionalVehicle = VEHICLE.get(id);
        ConditionalPassenger conditionalPassenger = PASSENGER.get(id);
        ConditionTAC conditionTAC = TAC.get(id);

        conditionalSwing.addTest(name);
        conditionalSwingOffhand.addTest(name);
        conditionalUseMainhand.addTest(name);
        conditionalUseOffhand.addTest(name);
        conditionalHoldMainhand.addTest(name);
        conditionalHoldOffhand.addTest(name);
        conditionArmor.addTest(name);
        conditionalVehicle.addTest(name);
        conditionalPassenger.addTest(name);
        conditionTAC.addTest(name);

        // A-07: a name that is a condition name but has no route through any of the classifiers above would be
        // dropped silently; report each (model, name) once, with the reason. A name the model merely inherited from
        // the built-in default is not this model's to report - see the parameter's javadoc.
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
