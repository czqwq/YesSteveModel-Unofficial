package software.bernie.geckolib3.core.processor;

/** Read-only animated bone, YSM 9f11443f BoneView.java:3-40. Positions and pivots use pixels. */
public interface BoneView {

    String getName();

    int getPooledName();

    float getPositionX();

    float getPositionY();

    float getPositionZ();

    float getInitialRotationX();

    float getInitialRotationY();

    float getInitialRotationZ();

    float getScaleX();

    float getScaleY();

    float getScaleZ();

    float getRotationX();

    float getRotationY();

    float getRotationZ();

    float getPivotX();

    float getPivotY();

    float getPivotZ();

    boolean areCubesHidden();

    boolean areChildrenHidden();
}
