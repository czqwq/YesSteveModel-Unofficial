package cpw.mods.fml.common;

public final class FMLCommonHandler {
    public static String side = "CLIENT";
    public static FMLCommonHandler instance() {
        return new FMLCommonHandler();
    }
    public String getSide() {
        return side;
    }
}
