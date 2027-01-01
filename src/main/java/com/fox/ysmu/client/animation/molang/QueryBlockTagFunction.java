package com.fox.ysmu.client.animation.molang;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;

import net.minecraft.entity.Entity;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;
import com.fox.ysmu.Config;
import com.fox.ysmu.util.ModAvailability;
import com.fox.ysmu.ysmu;

/**
 * WorldBuiltins.java:113-158. Both variants read the frame subject. Forge 1.7.10 has no data-driven tag
 * registry, so only the existing minecraft:replaceable mapping is available.
 */
public class QueryBlockTagFunction extends Function {

    private static final Set<String> REPORTED_TAGS = Collections
        .newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    public QueryBlockTagFunction(IValue[] values, String name) throws Exception {
        super(values, name);
    }

    @Override
    public int getRequiredArguments() {
        return 4;
    }

    @Override
    public double get() {
        return query(
            MolangFrameContext.getFrameEntity(),
            getArg(0),
            getArg(1),
            getArg(2),
            name.endsWith("_all_tags"),
            args.length,
            this::getStringArg);
    }

    public static double query(Entity subject, double x, double y, double z, boolean all, int argc,
        IntFunction<String> argument) {
        if (argc < 4) return 0;
        RelativeBlock target = RelativeBlock.at(subject, x, y, z);
        if (target == null) return 0;
        return testTags(
            all,
            argc,
            argument,
            () -> target.block()
                .isReplaceable(target.world(), target.x(), target.y(), target.z())
                || target.block()
                    .isAir(target.world(), target.x(), target.y(), target.z())) ? 1 : 0;
    }

    static boolean testTags(boolean all, int argc, IntFunction<String> argument, BooleanSupplier replaceable) {
        for (int i = 3; i < argc; i++) {
            String tag = RelativeBlock.id(argument.apply(i));
            if (tag == null) return false;
            boolean supported = "minecraft:replaceable".equals(tag);
            if (!supported) reportUnsupported(tag);
            boolean matches = supported && replaceable.getAsBoolean();
            if (matches != all) return !all;
        }
        return all;
    }

    private static void reportUnsupported(String tag) {
        if (!REPORTED_TAGS.add(tag)) {
            return;
        }
        if (ModAvailability.isUnavailable(tag)) {
            ysmu.LOG.warn(
                "[YSMU-QUERY] block tag '{}' is ineffective: mod '{}' is not installed (matches nothing on 1.7.10)",
                tag,
                ModAvailability.namespaceOf(tag));
            return;
        }
        if (!Config.DEBUG_CONTROLLER) {
            return;
        }
        ysmu.LOG.info(
            "[YSMU-QUERY] relative block tags: no 1.7.10 mapping for block tag '{}' (only minecraft:replaceable is supported)",
            tag);
    }
}
