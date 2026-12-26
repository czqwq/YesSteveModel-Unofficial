package com.fox.ysmu.client.animation.molang;

import java.util.function.IntFunction;

import net.minecraft.block.Block;
import net.minecraft.entity.Entity;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;

import software.bernie.geckolib3.core.molang.MolangStringPool;

/**
 * {@code ysm.relative_block_name(dx, dy, dz)} - the registry name of the block at the frame entity's position plus an
 * offset, and {@code ysm.relative_block_name_any(dx, dy, dz, name...)} - whether that block is one of the named ones.
 * <p>
 * Ported from OpenYSM's {@code RelativeBlockName} / {@code RelativeBlockNameAny}, whose lookup is
 * {@code MolangUtils#getRelativeBlockState}: the offset is rounded after subtracting {@code 0.5} (so {@code 0} means
 * the block the entity stands in) and any axis beyond five blocks answers nothing. The result is returned as a
 * {@link MolangStringPool} id, which is exactly how this runtime compares strings - the pack writes
 * {@code ysm.relative_block_name(0,0,0)==('minecraft:ladder')} and both sides end up as the same pooled id.
 * <p>
 * The name comes from 1.7.10's block registry ({@code minecraft:ladder}). Nothing is read from a chunk that is not
 * loaded, so a query can never force client-side generation.
 */
public class YsmRelativeBlockNameFunction extends Function {

    private final IValue[] arguments;
    private final boolean matchAny;

    // 必须实现这个特定签名的构造函数，供 MathBuilder 反射调用
    public YsmRelativeBlockNameFunction(IValue[] values, String name) throws Exception {
        super(values, name);
        this.arguments = values;
        this.matchAny = name != null && name.endsWith("_any");
    }

    @Override
    public double get() {
        if (arguments.length < 3) return 0;
        return query(
            MolangFrameContext.getFrameEntity(),
            getArg(0),
            getArg(1),
            getArg(2),
            matchAny,
            arguments.length,
            this::getStringArg);
    }

    public static double query(Entity subject, double x, double y, double z, boolean any, int argc,
        IntFunction<String> argument) {
        if (any ? argc < 4 : argc != 3) return 0;
        RelativeBlock target = RelativeBlock.at(subject, x, y, z);
        if (target == null) return 0;
        Object key = Block.blockRegistry.getNameForObject(target.block());
        if (key == null) return 0;
        String id = key.toString();
        if (!any) return MolangStringPool.intern(id);
        for (int i = 3; i < argc; i++) {
            String candidate = argument.apply(i);
            // Forge 1.7.10 registry keys can retain mixed case, so preserve direct matches too.
            if (id.equals(candidate) || id.equals(RelativeBlock.id(candidate))) return 1;
        }
        return 0;
    }
}
