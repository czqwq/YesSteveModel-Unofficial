package com.fox.ysmu.client.render;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import com.fox.ysmu.api.rendering.BonePoseView;

import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * YSM 9f11443f client/entity/PlayerPoses.java:204-221 and EntityRenderOutputs.java:50-62.
 * The 1.7 renderer restores its shared bones immediately after sampling. Copy their final local
 * values now and compose only requested paths, without replaying the animation or touching GL.
 */
public final class WorldPose {

    private final GeoModel model;

    private final Thread owner = Thread.currentThread();
    private final Map<String, Integer> indices = new HashMap<>();
    private final List<Entry> bones = new ArrayList<>();
    private final Vector3f pivot = new Vector3f();
    private View view;

    public WorldPose(GeoModel model) {
        this.model = model;
        for (GeoBone root : model.topLevelBones) add(root, -1);
    }

    private void add(GeoBone bone, int parent) {
        int index = bones.size();
        var entry = new Entry(bone, parent);
        indices.put(entry.name, index);
        bones.add(entry);
        for (GeoBone child : bone.childBones) add(child, index);
    }

    public boolean matches(GeoModel current) {
        return model == current;
    }

    public void extract() {
        invalidate();
        for (int i = 0; i < bones.size(); i++) bones.get(i)
            .capture();
        view = new View(this);
    }

    public void invalidate() {
        if (view != null) view.state = null;
        view = null;
    }

    public BonePoseView borrow() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("WORLD pose requires the client thread");
        return view;
    }

    double bonePivot(String name, char axis) {
        var current = borrow();
        if (current == null) return 0;
        int index = current.getBoneIndex(name);
        if (index < 0 || !current.hasPose(index)) return 0;
        current.getPivot(index, pivot)
            .mul(1f / 16);
        bones.get(index).pose.transformPosition(pivot);
        if (!pivot.isFinite()) return 0;
        return (axis == 'x' ? -pivot.x : axis == 'y' ? pivot.y : pivot.z) * 16;
    }

    private static final class Entry {

        final GeoBone bone;
        final String name;
        final int parent;
        float x, y, z, rx, ry, rz, sx, sy, sz, px, py, pz;
        int color, glow;
        boolean hidden, hideChildren;
        boolean resolved, valid, uniform;
        float orientation, normalScale;
        Matrix4f pose;
        Matrix3f normal;

        Entry(GeoBone bone, int parent) {
            this.bone = bone;
            name = bone.getName();
            this.parent = parent;
        }

        void capture() {
            x = -bone.getPositionX() / 16;
            y = bone.getPositionY() / 16;
            z = bone.getPositionZ() / 16;
            rx = bone.getRotationX();
            ry = bone.getRotationY();
            rz = bone.getRotationZ();
            sx = bone.getScaleX();
            sy = bone.getScaleY();
            sz = bone.getScaleZ();
            px = bone.getPivotX();
            py = bone.getPivotY();
            pz = bone.getPivotZ();
            color = bone.getRenderColor() | (bone.getRenderTransparency() << 24);
            glow = bone.getRenderGlow();
            hidden = bone.areCubesHidden();
            hideChildren = bone.areChildrenHidden();
            resolved = false;
        }

        // Native-dev modules/gfx/src/renderer/model_state_impl.inc:146-225 and
        // math/pose_stack_impl.inc:62-84. Hidden cubes preserve the transform for their children.
        boolean resolve(List<Entry> entries) {
            if (resolved) return valid;
            resolved = true;
            valid = false;
            if (sx == 0 || sy == 0 || sz == 0) return false;
            Entry ancestor = parent < 0 ? null : entries.get(parent);
            if (ancestor != null && (ancestor.hideChildren || !ancestor.resolve(entries))) return false;
            if (pose == null) {
                pose = new Matrix4f();
                normal = new Matrix3f();
            }
            if (ancestor == null) {
                pose.identity();
                normal.identity();
                uniform = true;
                orientation = normalScale = 1;
            } else {
                pose.set(ancestor.pose);
                normal.set(ancestor.normal);
                uniform = ancestor.uniform;
                orientation = ancestor.orientation;
                normalScale = ancestor.normalScale;
            }
            pose.translate(x, y, z)
                .translate(px / 16, py / 16, pz / 16)
                .rotateZYX(rz, ry, rx)
                .scale(sx, sy, sz)
                .translate(-px / 16, -py / 16, -pz / 16);
            normal.rotateZYX(rz, ry, rx);
            if (Math.abs(sx) == Math.abs(sy) && Math.abs(sy) == Math.abs(sz)) {
                normalScale *= Math.abs(sx);
                normal.scale(Math.signum(sx), Math.signum(sy), Math.signum(sz));
            } else {
                uniform = false;
                normal.scale(1 / sx, 1 / sy, 1 / sz);
            }
            if ((sx < 0) ^ (sy < 0) ^ (sz < 0)) orientation = -orientation;
            valid = pose.isFinite() && normal.isFinite();
            return valid;
        }
    }

    // A retained borrower cannot read the next extraction or keep retired geometry alive.
    private static final class View implements BonePoseView {

        private WorldPose state;

        View(WorldPose state) {
            this.state = state;
        }

        @Override
        public boolean isValid() {
            return state != null && Thread.currentThread() == state.owner;
        }

        private WorldPose current() {
            if (!isValid()) throw new IllegalStateException("Invalid WORLD pose borrow");
            return state;
        }

        private Entry entry(int index) {
            return current().bones.get(index);
        }

        private Entry resolved(int index) {
            Entry entry = entry(index);
            if (!entry.resolve(state.bones)) throw new IllegalStateException("Skipped bone " + index);
            return entry;
        }

        @Override
        public int getBoneCount() {
            return current().bones.size();
        }

        @Override
        public int getBoneIndex(String name) {
            return current().indices.getOrDefault(name, -1);
        }

        @Override
        public String getBoneName(int index) {
            return entry(index).name;
        }

        @Override
        public int getParentIndex(int index) {
            return entry(index).parent;
        }

        @Override
        public boolean hasPose(int index) {
            return entry(index).resolve(state.bones);
        }

        @Override
        public boolean isVisible(int index) {
            return hasPose(index) && !entry(index).hidden;
        }

        @Override
        public Matrix4f getPose(int index, Matrix4f destination) {
            return destination.set(resolved(index).pose);
        }

        @Override
        public Matrix3f getNormal(int index, Matrix3f destination) {
            return destination.set(resolved(index).normal);
        }

        @Override
        public Vector3f getPivot(int index, Vector3f destination) {
            Entry entry = entry(index);
            return destination.set(entry.px, entry.py, entry.pz);
        }

        @Override
        public boolean isUniformScale(int index) {
            return resolved(index).uniform;
        }

        @Override
        public float getTangentOrientation(int index) {
            return resolved(index).orientation;
        }

        @Override
        public float getNormalScale(int index) {
            return resolved(index).normalScale;
        }

        @Override
        public int getColor(int index) {
            return entry(index).color;
        }

        @Override
        public int getLightLevel(int index) {
            return entry(index).glow;
        }
    }
}
