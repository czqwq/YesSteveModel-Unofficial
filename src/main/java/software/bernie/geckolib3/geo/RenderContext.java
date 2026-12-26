package software.bernie.geckolib3.geo;

/** Pass flags from upstream RenderContext.java:9-21. A regular world pass has no special flags. */
public record RenderContext(boolean firstPersonMod, boolean inventory, boolean paperDoll, boolean immutable,
    boolean irisShadow) {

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

    /**
     * The same pass with a different {@code immutable} bit, or {@code this} when nothing changes - upstream's method
     * of the same name ({@code RenderContext.java:16-21}).
     */
    public RenderContext withImmutable(boolean value) {
        if (immutable == value) {
            return this;
        }
        return new RenderContext(firstPersonMod, inventory, paperDoll, value, irisShadow);
    }
}
