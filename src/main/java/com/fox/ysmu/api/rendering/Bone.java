package com.fox.ysmu.api.rendering;

import java.util.List;

import org.joml.Vector3f;

import software.bernie.geckolib3.core.processor.BoneView;

/**
 * Live bone for one model draw. Mirrors MoreAnimation 1.20.1 groom/GroomingGeometry.java:14-18,35-46
 * and groom/GroomingYsm.java:108-123. Both backends can implement this without sharing a GeckoLib class.
 * Keep snapshots, never bone references, between draws.
 */
public interface Bone {

    String name();

    /** Exact parent name, or the empty string for a root. */
    String parent();

    Pose pose();

    /**
     * Bone-local corners in blocks, after the cube's own rotation. Bits 0, 1 and 2 select the
     * X, Y and Z endpoints respectively. Treat the returned geometry as read-only.
     */
    List<Vector3f[]> cubes();

    /**
     * Bone-local quad faces in blocks, after the cube's own rotation. Also covers YSM poly-mesh geometry that
     * cannot be represented as eight-corner cuboids. Each returned array contains four vertices.
     */
    List<Vector3f[]> faces();

    /** Local visibility only. Ancestor visibility and scale are evaluated by the caller. */
    boolean visible();

    boolean childrenVisible();

    /** Set local XYZ rotation in radians for this draw. */
    void rotation(Vector3f value);

    /** Independent XYZ triples in rotation, position, scale order. */
    float[] snapshot();

    void apply(float[] values);

    /** Original local rotation in radians, independent of animation. */
    Vector3f bind();

    /**
     * Read-only location contract from TouhouLittleMaid 1.20 core/processor/ILocationBone.java:3-26
     * and YSM dev/1.20 geckolib3/core/processor/BoneView.java:8-36. Position and pivot use model pixels.
     */
    interface Pose extends BoneView {
    }

    /** Independent local flags, as in AnimatedGeoBone.java:205-214. */
    void setHidden(boolean cubesHidden, boolean childrenHidden);

    default void setHidden(boolean hidden) {
        setHidden(hidden, hidden);
    }

    void setColor(int red, int green, int blue);

    void setTransparency(int alpha);

    void setGlow(int level);
}
