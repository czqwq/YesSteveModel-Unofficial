package com.fox.ysmu.client.render;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;

import org.joml.Quaternionf;
import org.joml.Vector3f;

import com.fox.ysmu.nativebridge.NativePhysics;

import software.bernie.geckolib3.core.processor.IBone;
import software.bernie.geckolib3.geo.PhysicsRenderRoot;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * Render-order input and reversible deltas for the shared 1.7 GeoBone tree.
 * AnimatedGeoBone.java:9-17, world.cc:176-191,435-498 and model_state_impl.inc:170-180.
 */
public final class PhysicsBonePose {

    Object sample;
    PhysicsRenderRoot root;

    public Object sampleIdentity() {
        return sample;
    }

    public PhysicsRenderRoot renderRoot() {
        return root;
    }

    private final GeoBone[] bones;
    private final float[] attributes;
    private final Quaternionf rotation = new Quaternionf();
    private final Vector3f angles = new Vector3f();
    private final int[] changed;
    private int count;

    public PhysicsBonePose(GeoModel model, List<String> names, int dynamicCount) {
        bones = new GeoBone[names.size()];
        attributes = new float[14 * bones.length];
        changed = new int[dynamicCount];
        var pending = new ArrayDeque<>(model.topLevelBones);
        int index = 0;
        while (!pending.isEmpty()) {
            GeoBone bone = pending.removeFirst();
            if (index >= bones.length || !names.get(index)
                .equals(bone.getName())) throw new IllegalArgumentException("Physics render order differs at " + index);
            bones[index++] = bone;
            for (int i = bone.childBones.size() - 1; i >= 0; --i) pending.addFirst(bone.childBones.get(i));
        }
        if (index != bones.length) throw new IllegalArgumentException("Incomplete physics render tree");
    }

    boolean uses(Set<IBone> released) {
        return bones.length != 0 && released.contains(bones[0]);
    }

    public float[] capture() {
        int i = 0;
        for (GeoBone bone : bones) {
            attributes[i++] = bone.getRotationX();
            attributes[i++] = bone.getRotationY();
            attributes[i++] = bone.getRotationZ();
            attributes[i++] = bone.getPositionX();
            attributes[i++] = bone.getPositionY();
            attributes[i++] = bone.getPositionZ();
            attributes[i++] = bone.getScaleX();
            attributes[i++] = bone.getScaleY();
            attributes[i++] = bone.getScaleZ();
            attributes[i++] = bone.areCubesHidden() ? 1 : 0;
            attributes[i++] = bone.areChildrenHidden() ? 1 : 0;
            attributes[i++] = 0; // 1.7 locators are grouped by name, unused by the solver.
            attributes[i++] = bone.getRenderColor();
            attributes[i++] = bone.getRenderTransparency() | ((bone.getRenderGlow() & 255) << 8);
        }
        return attributes;
    }

    public void apply(NativePhysics binding, float[] delta) {
        for (int i = 0; i < changed.length; i++) {
            int slot = binding.boneIndex(i);
            int a = 14 * slot, d = 7 * i;
            GeoBone bone = bones[slot];
            changed[count++] = slot;
            bone.setPositionX(attributes[a + 3] - 16 * delta[d]);
            bone.setPositionY(attributes[a + 4] + 16 * delta[d + 1]);
            bone.setPositionZ(attributes[a + 5] + 16 * delta[d + 2]);
            if (delta[d + 3] == 0 && delta[d + 4] == 0 && delta[d + 5] == 0) continue;
            rotation.rotationZYX(attributes[a + 2], attributes[a + 1], attributes[a])
                .mul(delta[d + 3], delta[d + 4], delta[d + 5], delta[d + 6])
                .normalize()
                .getEulerAnglesZYX(angles);
            bone.setRotationX(angles.x);
            bone.setRotationY(angles.y);
            bone.setRotationZ(angles.z);
        }
    }

    public void restore() {
        while (count > 0) {
            int slot = changed[--count], a = slot * 14;
            GeoBone bone = bones[slot];
            bone.setRotationX(attributes[a]);
            bone.setRotationY(attributes[a + 1]);
            bone.setRotationZ(attributes[a + 2]);
            bone.setPositionX(attributes[a + 3]);
            bone.setPositionY(attributes[a + 4]);
            bone.setPositionZ(attributes[a + 5]);
        }
    }
}
