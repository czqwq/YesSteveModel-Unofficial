package software.bernie.geckolib3.core.molang.functions;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;

import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;

public class FirstOrder extends Function {

    public FirstOrder(IValue[] values, String name) throws Exception {
        super(values, name);
    }

    @Override
    public int getRequiredArguments() {
        return 2;
    }

    @Override
    public double get() {
        int nameId = (int) this.getArg(0);
        double input = this.getArg(1);
        double response = this.args.length >= 3 ? this.getArg(2) : 1.0D;
        double b = this.args.length >= 4 ? this.getArg(3) : 1.0D;
        double c = this.args.length >= 5 ? this.getArg(4) : 1.0D;
        for (int i = 5; i < args.length; i++) getArg(i);
        // ModelBuiltins.java:110-185 passes all three coefficients to a shared named filter.
        MolangPhysicsBridge.Physics physics = MolangPhysicsBridge.physics;
        return physics == null ? MolangPhysicsRuntime.firstOrder(nameId, input, response, b, c)
            : physics.firstOrder(nameId, input, response);
    }
}
