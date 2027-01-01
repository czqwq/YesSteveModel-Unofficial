package software.bernie.geckolib3.geo;

/** YSM 9f11443f geckolib3/geo/RenderContext.java:9-43. The legacy default is a mutable level pass. */
public record RenderContext(boolean level, boolean irisShadow, boolean firstPersonMod, boolean inventory,
    boolean paperDoll, boolean offScreen, boolean immutable) {

    public RenderContext(boolean firstPersonMod, boolean inventory, boolean paperDoll, boolean immutable,
        boolean irisShadow) {
        this(
            !firstPersonMod && !inventory && !paperDoll && !irisShadow,
            irisShadow,
            firstPersonMod,
            inventory,
            paperDoll,
            false,
            immutable);
    }

    public RenderContext(boolean firstPersonMod, boolean inventory, boolean paperDoll, boolean immutable) {
        this(firstPersonMod, inventory, paperDoll, immutable, false);
    }

    public static final RenderContext SHADOW = new RenderContext(false, false, false, false, true);

    /**
     * The context of a pass that declared nothing: no GUI flag set and mutable - i.e. exactly the behaviour of every
     * animatable before this type existed. It is what
     * {@code software.bernie.geckolib3.core.event.predicate.AnimationEvent} carries until a caller attaches a real
     * context.
     */
    public static final RenderContext NONE = new RenderContext(false, false, false, false);

    /**
     * A model-selection or texture-screen tile, i.e. the inventory pass that
     * {@code com.fox.ysmu.client.animation.FrameRenderQueries} describes. Immutability is not
     * part of it: a tile that must not re-pose mid-frame declares it the way it can - through the animatable that
     * draws it (upstream's route, {@code CustomGuiPlayerEntity#determineImmutableContext}) or, while it draws a plain
     * world animatable, through {@code inventoryPass().withImmutable(true)}.
     */
    public static RenderContext inventoryPass() {
        return new RenderContext(false, true, false, false);
    }

    /** The HUD extra-player overlay, upstream's {@code paperDoll()} ({@code util/RenderUtil.java:444-470}). */
    public static RenderContext paperDollPass() {
        return new RenderContext(false, false, true, false);
    }

    /**
     * The first-person pass, upstream's {@code firstPersonMod} flag ({@code FirstPersonCompat.isRenderingPlayer()},
     * consumed by {@code variable/FirstPersonModHideVariable.java}). Like upstream, it is not immutable: the pass
     * follows the live player.
     */
    public static RenderContext firstPersonPass() {
        return new RenderContext(true, false, false, false);
    }

    public static RenderContext levelImmutable() {
        return new RenderContext(true, false, false, false, false, false, true);
    }

    public RenderContext withImmutable(boolean value) {
        if (immutable == value) {
            return this;
        }
        return new RenderContext(level, irisShadow, firstPersonMod, inventory, paperDoll, offScreen, value);
    }

    public boolean isWorldBody() {
        return level && !irisShadow && !firstPersonMod && !inventory && !paperDoll && !offScreen;
    }

    public boolean observesWorldPhysics() {
        return (level || irisShadow || offScreen) && !firstPersonMod && !inventory && !paperDoll;
    }

    public RenderContextType nativeType() {
        if (irisShadow) {
            return RenderContextType.IRIS_SHADOW;
        }
        if (inventory || paperDoll) {
            return RenderContextType.GUI;
        }
        return level || firstPersonMod || offScreen ? RenderContextType.LEVEL : RenderContextType.GUI;
    }

    public boolean guiEvaluation() {
        return inventory || paperDoll || nativeType() == RenderContextType.GUI;
    }
}
