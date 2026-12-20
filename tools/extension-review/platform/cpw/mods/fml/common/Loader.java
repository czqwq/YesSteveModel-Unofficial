package cpw.mods.fml.common;

/** Only visible to the test checker's isolated loader. */
public final class Loader {
    public static boolean loaded = true;
    public static boolean isModLoaded(String modId) {
        return loaded && "ysmu".equals(modId);
    }
}
