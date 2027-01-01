package software.bernie.geckolib3.core.processor;

import software.bernie.geckolib3.core.molang.MolangStringPool;
import software.bernie.geckolib3.core.snapshot.BoneSnapshot;

public interface IBone extends BoneView {

    // AnimatedGeoBone.java:70-77,162-199. Keep the existing name pool used by ysm.bone_*.
    @Override
    default int getPooledName() {
        return MolangStringPool.intern(getName());
    }

    @Override
    default float getInitialRotationX() {
        return getInitialSnapshot() == null ? getRotationX() : getInitialSnapshot().rotationValueX;
    }

    @Override
    default float getInitialRotationY() {
        return getInitialSnapshot() == null ? getRotationY() : getInitialSnapshot().rotationValueY;
    }

    @Override
    default float getInitialRotationZ() {
        return getInitialSnapshot() == null ? getRotationZ() : getInitialSnapshot().rotationValueZ;
    }

    @Override
    default boolean areCubesHidden() {
        return isHidden() || cubesAreHidden();
    }

    @Override
    default boolean areChildrenHidden() {
        return childBonesAreHiddenToo();
    }

    void setRotationX(float value);

    void setRotationY(float value);

    void setRotationZ(float value);

    void setPositionX(float value);

    void setPositionY(float value);

    void setPositionZ(float value);

    void setScaleX(float value);

    void setScaleY(float value);

    void setScaleZ(float value);

    void setPivotX(float value);

    void setPivotY(float value);

    void setPivotZ(float value);

    boolean isHidden();

    boolean cubesAreHidden();

    boolean childBonesAreHiddenToo();

    void setHidden(boolean hidden);

    void setCubesHidden(boolean hidden);

    void setHidden(boolean selfHidden, boolean skipChildRendering);

    void setModelRendererName(String modelRendererName);

    void saveInitialSnapshot();

    BoneSnapshot getInitialSnapshot();

    default BoneSnapshot saveSnapshot() {
        return new BoneSnapshot(this);
    }
}
