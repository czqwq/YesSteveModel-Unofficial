package com.fox.ysmu.api.rendering;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Read-only borrow of one completed WORLD output. Client thread only. Query again after another
 * extraction or installation change. The supplied destinations are yours to retain across frames.
 * Indices are in model pre-order and belong to this model only.
 *
 * YSM 9f11443f natives/render/BonePoseView.java:12-25,54-94. The Java backend also exposes the
 * model's names and pivots here so consumers never need access to the shared mutable GeoModel.
 */
public interface BonePoseView {

    boolean isValid();

    int getBoneCount();

    /** Exact name, or -1 if absent. */
    int getBoneIndex(String name);

    String getBoneName(int index);

    /** -1 for a root. */
    int getParentIndex(int index);

    /** False for skipped subtrees, including collapsed or non-finite transforms. */
    boolean hasPose(int index);

    /** Whether the bone's own geometry and locators participate in this pose. */
    boolean isVisible(int index);

    /** Accumulated model-space transform in blocks, before entity and camera transforms. Requires hasPose. */
    Matrix4f getPose(int index, Matrix4f destination);

    /** Model-space normal transform. Requires hasPose. */
    Matrix3f getNormal(int index, Matrix3f destination);

    /** Untransformed pivot in model pixels. Divide by 16 before transforming with getPose. */
    Vector3f getPivot(int index, Vector3f destination);

    boolean isUniformScale(int index);

    float getTangentOrientation(int index);

    float getNormalScale(int index);

    /** Packed ABGR, independent of parent color. */
    int getColor(int index);

    /** -1 for ordinary lighting, otherwise 0..15. */
    int getLightLevel(int index);

    default int getLightmapUv(int index) {
        int light = getLightLevel(index);
        return light < 0 ? -1 : (light << 20) | (light << 4);
    }
}
