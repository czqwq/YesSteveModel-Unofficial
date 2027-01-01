package com.eliotlash.mclib.math.functions.utility;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;

import software.bernie.geckolib3.core.molang.MolangRandom;

/** Upstream expression/host/builtin/RandomBuiltins.java:24-135. */
public class DieRoll extends Function {

    public DieRoll(IValue[] values, String name) throws Exception {
        super(values, name);
    }

    @Override
    public int getRequiredArguments() {
        return 3;
    }

    @Override
    public double get() {
        return MolangRandom.dieRoll(getArg(0), getArg(1), getArg(2));
    }
}
