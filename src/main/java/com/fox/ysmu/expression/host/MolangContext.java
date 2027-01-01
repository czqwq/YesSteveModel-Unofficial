package com.fox.ysmu.expression.host;

import net.minecraft.entity.Entity;

import com.fox.ysmu.api.molang.MolangContextView;
import com.fox.ysmu.api.molang.MolangInputs;

import dev.semaweave.ChildContext;
import dev.semaweave.ExecutionFrame;
import dev.semaweave.ExecutionLimits;
import dev.semaweave.SubjectBinding;
import dev.semaweave.SubjectBindingFactory;
import software.bernie.geckolib3.core.molang.MolangActionPermission;

/** MolangContext.java:87-137,265-283,332-359,389-408. Borrowed for exactly one synchronous invocation. */
public final class MolangContext<E extends Entity> implements MolangContextView<E>, ExecutionFrame {

    private final E subject;
    private final SubjectSample sample;
    private final MolangInputs inputs;
    private final ExecutionLimits limits;
    private SubjectBinding originBinding;
    private boolean allowAction;
    private int userFunctionDepth;

    MolangContext(E subject, SubjectSample sample, MolangInputs inputs, ExecutionLimits limits) {
        this.subject = subject;
        this.sample = sample;
        this.inputs = inputs;
        this.limits = limits;
    }

    @Override
    public E subject() {
        return subject;
    }

    @Override
    public SubjectSample subjectSample() {
        return sample;
    }

    @Override
    public MolangInputs inputs() {
        return inputs;
    }

    public void bindOrigin(SubjectBinding binding) {
        originBinding = binding;
    }

    public static MolangContext origin(ExecutionFrame frame) {
        return (MolangContext) frame;
    }

    public static SubjectBinding originBinding(ExecutionFrame frame) {
        return origin(frame).originBinding;
    }

    public static Object subjectOrNull(MolangContext context) {
        return context.subject;
    }

    public static ChildContext<MolangContext> derive(MolangContext parent, Entity entity,
        SubjectBindingFactory bindings, ExecutionFrame frame) {
        var child = derive(origin(frame), entity);
        return child == null ? null : new ChildContext<>(child, bindings.bind(entity));
    }

    static boolean canDerive(Entity origin, Entity entity) {
        return entity != null && !entity.isDead && origin != null && entity.worldObj == origin.worldObj;
    }

    static MolangContext<Entity> derive(MolangContext<?> origin, Entity entity) {
        if (!canDerive(origin.subject, entity)) return null;
        // Upstream MolangContext.java:98-114 reads the completed sample even when an arrow points back to its root.
        var sample = entity instanceof SubjectSampleAccess access ? access.ysm$subjectSample() : SubjectSample.MISSING;
        return new MolangContext<>(entity, sample, origin.inputs, origin.limits);
    }

    @Override
    public void beginTopLevel(boolean entryAllowsAction) {
        allowAction = entryAllowsAction && MolangActionPermission.isAllowed();
        userFunctionDepth = 0;
    }

    @Override
    public void endTopLevel() {
        userFunctionDepth = 0;
        allowAction = false;
    }

    @Override
    public boolean actionAllowed() {
        return allowAction;
    }

    @Override
    public void enterUserFunction() {
        if (userFunctionDepth == limits.maxUserFunctionDepth()) {
            throw new UserFunctionDepthExceeded(limits.maxUserFunctionDepth());
        }
        userFunctionDepth++;
    }

    @Override
    public void exitUserFunction() {
        userFunctionDepth--;
    }

    public ExecutionLimits limits() {
        return limits;
    }

    /** The top-level host entry attaches the source of the expression that exceeded the limit. */
    public static final class UserFunctionDepthExceeded extends RuntimeException {

        private final int maximum;

        public UserFunctionDepthExceeded(int maximum) {
            super("user-function depth exceeded");
            this.maximum = maximum;
        }

        public int maximum() {
            return maximum;
        }
    }
}
