package software.bernie.geckolib3.core.molang.functions;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;

import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;

/**
 * {@code bone_glow(bone, level)} - the per-bone emissive level, -1 (not emissive) or 0..15.
 * EffectBuiltins.java:28-33 and AnimatedGeoBone.java:47,225-228. Explicit -1 selects the parent
 * light even for a ysmGlow bone whose initial level is 15.
 */
public class BoneGlow extends Function {

    public BoneGlow(IValue[] values, String name) throws Exception {
        super(values, name);
    }

    @Override
    public int getRequiredArguments() {
        return 2;
    }

    @Override
    public double get() {
        MolangPhysicsRuntime.boneGlow((int) getArg(0), getArg(1));
        return 0.0D;
    }
}
