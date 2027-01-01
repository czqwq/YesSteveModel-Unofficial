package com.fox.ysmu.api.rendering.event;

import java.util.List;

import org.joml.Vector3f;

import com.fox.ysmu.api.rendering.Bone;

import software.bernie.geckolib3.geo.render.built.GeoBone;

/** MoreAnimation groom/GroomingGeometry.java:35-47,89-92. This port owns the shared pose only for one draw. */
final class GeoBoneAdapter implements Bone, Bone.Pose {

    private final GeoBone bone;
    private float[] original;
    private List<Vector3f[]> cubes;
    private List<Vector3f[]> faces;
    private boolean closed;
    private boolean visibilityEdited;
    private boolean hidden;
    private boolean cubesHidden;
    private boolean childrenHidden;
    private boolean materialEdited;
    private int color;
    private int alpha;
    private int glow;

    private void checkOpen() {
        if (closed) throw new IllegalStateException("Model draw has ended");
    }

    GeoBoneAdapter(GeoBone bone) {
        this.bone = bone;
    }

    @Override
    public String name() {
        checkOpen();
        return bone.getName();
    }

    @Override
    public String parent() {
        checkOpen();
        return bone.parent == null ? "" : bone.parent.getName();
    }

    @Override
    public Pose pose() {
        checkOpen();
        return this;
    }

    @Override
    public boolean visible() {
        return !areCubesHidden();
    }

    @Override
    public boolean childrenVisible() {
        return !areChildrenHidden();
    }

    @Override
    public Vector3f bind() {
        return new Vector3f(getInitialRotationX(), getInitialRotationY(), getInitialRotationZ());
    }

    @Override
    public List<Vector3f[]> cubes() {
        checkOpen();
        if (cubes == null) cubes = CubeCorners.collect(bone);
        return cubes;
    }

    @Override
    public List<Vector3f[]> faces() {
        checkOpen();
        if (faces == null) faces = CubeCorners.faces(bone);
        return faces;
    }

    @Override
    public float[] snapshot() {
        checkOpen();
        return new float[] { bone.getRotationX(), bone.getRotationY(), bone.getRotationZ(), bone.getPositionX(),
            bone.getPositionY(), bone.getPositionZ(), bone.getScaleX(), bone.getScaleY(), bone.getScaleZ() };
    }

    private void beforeWrite() {
        checkOpen();
        if (original == null) original = snapshot();
    }

    @Override
    public void rotation(Vector3f value) {
        beforeWrite();
        bone.setRotationX(value.x);
        bone.setRotationY(value.y);
        bone.setRotationZ(value.z);
    }

    @Override
    public void apply(float[] values) {
        if (values.length != 9) throw new IllegalArgumentException("Expected XYZ rotation, position and scale");
        beforeWrite();
        setPose(values);
    }

    private void setPose(float[] values) {
        bone.setRotationX(values[0]);
        bone.setRotationY(values[1]);
        bone.setRotationZ(values[2]);
        bone.setPositionX(values[3]);
        bone.setPositionY(values[4]);
        bone.setPositionZ(values[5]);
        bone.setScaleX(values[6]);
        bone.setScaleY(values[7]);
        bone.setScaleZ(values[8]);
    }

    @Override
    public void setHidden(boolean cubes, boolean children) {
        checkOpen();
        if (!visibilityEdited) {
            hidden = bone.isHidden();
            cubesHidden = bone.cubesAreHidden();
            childrenHidden = bone.childBonesAreHiddenToo();
            visibilityEdited = true;
        }
        bone.setHidden(false, children);
        bone.setCubesHidden(cubes);
    }

    private void beforeMaterialWrite() {
        checkOpen();
        if (materialEdited) return;
        color = bone.getRenderColor();
        alpha = bone.getRenderTransparency();
        glow = bone.getRenderGlow();
        materialEdited = true;
    }

    @Override
    public void setColor(int red, int green, int blue) {
        beforeMaterialWrite();
        bone.setRenderColor(red, green, blue);
    }

    @Override
    public void setTransparency(int value) {
        beforeMaterialWrite();
        bone.setRenderTransparency(value);
    }

    @Override
    public void setGlow(int value) {
        beforeMaterialWrite();
        bone.setRenderGlow(value);
    }

    void restore() {
        if (original != null) setPose(original);
        if (visibilityEdited) {
            bone.setHidden(hidden, childrenHidden);
            bone.setCubesHidden(cubesHidden);
        }
        if (materialEdited) {
            bone.setRenderColor(color, color >>> 8, color >>> 16);
            bone.setRenderTransparency(alpha);
            bone.setRenderGlow(glow);
        }
        closed = true;
    }

    @Override
    public String getName() {
        checkOpen();
        return bone.getName();
    }

    @Override
    public int getPooledName() {
        checkOpen();
        return bone.getPooledName();
    }

    @Override
    public float getPositionX() {
        checkOpen();
        return bone.getPositionX();
    }

    @Override
    public float getPositionY() {
        checkOpen();
        return bone.getPositionY();
    }

    @Override
    public float getPositionZ() {
        checkOpen();
        return bone.getPositionZ();
    }

    @Override
    public float getInitialRotationX() {
        checkOpen();
        return bone.getInitialRotationX();
    }

    @Override
    public float getInitialRotationY() {
        checkOpen();
        return bone.getInitialRotationY();
    }

    @Override
    public float getInitialRotationZ() {
        checkOpen();
        return bone.getInitialRotationZ();
    }

    @Override
    public float getScaleX() {
        checkOpen();
        return bone.getScaleX();
    }

    @Override
    public float getScaleY() {
        checkOpen();
        return bone.getScaleY();
    }

    @Override
    public float getScaleZ() {
        checkOpen();
        return bone.getScaleZ();
    }

    @Override
    public float getRotationX() {
        checkOpen();
        return bone.getRotationX();
    }

    @Override
    public float getRotationY() {
        checkOpen();
        return bone.getRotationY();
    }

    @Override
    public float getRotationZ() {
        checkOpen();
        return bone.getRotationZ();
    }

    @Override
    public float getPivotX() {
        checkOpen();
        return bone.getPivotX();
    }

    @Override
    public float getPivotY() {
        checkOpen();
        return bone.getPivotY();
    }

    @Override
    public float getPivotZ() {
        checkOpen();
        return bone.getPivotZ();
    }

    @Override
    public boolean areCubesHidden() {
        checkOpen();
        return bone.areCubesHidden();
    }

    @Override
    public boolean areChildrenHidden() {
        checkOpen();
        return bone.areChildrenHidden();
    }
}
