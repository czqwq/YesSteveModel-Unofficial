package com.eliotlash.mclib.math.functions.utility;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;

import software.bernie.geckolib3.core.molang.MolangRandom;

/** Upstream expression/host/builtin/RandomBuiltins.java:24-135. */
public class Random extends Function {

    public Random(IValue[] values, String name) throws Exception {
        super(values, name);
    }

    @Override
    public int getRequiredArguments() {
        return 2;
    }

    @Override
    public double get() {
        return MolangRandom.random(getArg(0), getArg(1));
    }
}
