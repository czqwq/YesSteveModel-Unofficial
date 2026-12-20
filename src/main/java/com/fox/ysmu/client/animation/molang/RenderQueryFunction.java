package com.fox.ysmu.client.animation.molang;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;

import software.bernie.geckolib3.core.molang.MolangParser;

/** RenderBuiltins.java:39-69. Both Molang spellings read the same frame binding. */
public final class RenderQueryFunction extends Function {

    public RenderQueryFunction(IValue[] values, String name) throws Exception {
        super(values, name);
    }

    @Override
    public int getRequiredArguments() {
        return 0;
    }

    @Override
    public double get() {
        var value = MolangParser.VARIABLES.get(name);
        return value == null ? 0 : value.get();
    }
}
