package software.bernie.geckolib3.molang.value;

import java.io.Serializable;
import java.util.List;

import software.bernie.geckolib3.molang.parser.ast.Expression;
import software.bernie.geckolib3.molang.runtime.ExpressionEvaluator;

public class MolangValue implements IValue, Serializable {

    private static final long serialVersionUID = 42L;
    private final List<Expression> expressions;
    private final boolean isUserFunc;

    public MolangValue(List<Expression> expressions, boolean isUserFunc) {
        this.expressions = expressions;
        this.isUserFunc = isUserFunc;
    }

    @Override
    public Object evalUnsafe(ExpressionEvaluator<?> evaluator) {
        return evaluator.evalMultiExpressionUnsafe(expressions, isUserFunc);
    }
}
