package net.minecraft.launchwrapper;

import java.util.HashMap;
import java.util.Map;

public final class Launch {
    public static final Map<String, Object> blackboard = new HashMap<>();
    static {
        blackboard.put("fml.deobfuscatedEnvironment", true);
    }
}
