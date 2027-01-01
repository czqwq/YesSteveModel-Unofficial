package software.bernie.geckolib3.geo.material;

/** Native bake partitions (baked_model.cc:612-664). */
public enum MaterialPartition {

    CUTOUT(true, false),
    CUTOUT_NO_CULLING(false, false),
    TRANSLUCENT(false, true),
    TRANSLUCENT_CULLING(true, true);

    private static final int SORTED_FORCE_CULLING_VERSION = 18;

    public final boolean culling;
    public final boolean translucent;

    MaterialPartition(boolean culling, boolean translucent) {
        this.culling = culling;
        this.translucent = translucent;
    }

    /** baked_model.cc:27,617-629. Model origin is independent of the version of the UV input. */
    public static boolean forceCutoutMaterial(boolean forceCulling, Integer originVersion) {
        return forceCulling && originVersion != null && originVersion < SORTED_FORCE_CULLING_VERSION;
    }

    /** render_state_impl.inc:99-103,234-246. Only translucent partitions multiply by the bone's alpha. */
    public static float alpha(boolean translucent, float modelAlpha, int boneOpacity) {
        if (!translucent || boneOpacity == 255) return modelAlpha;
        int parent = Math.max(0, Math.min(255, (int) (modelAlpha * 255.0F)));
        return ((parent * boneOpacity + 127) / 255) / 255.0F;
    }
}
