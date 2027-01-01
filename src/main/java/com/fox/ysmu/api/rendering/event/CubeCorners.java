package com.fox.ysmu.api.rendering.event;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.vecmath.Matrix3f;
import javax.vecmath.Matrix4f;

import org.joml.Quaternionf;
import org.joml.Vector3f;

import com.fox.ysmu.nativebridge.NativeFaces;

import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoCube;
import software.bernie.geckolib3.geo.render.built.GeoQuad;

/**
 * MoreAnimation groom/GroomingYsm.java:80-87 and TLM 1.20 GeoMesh.java:83-122. The 1.7.10 bake
 * retains axis-aligned face positions and a separate cube rotation instead of position/dx/dy/dz.
 */
final class CubeCorners {

    private static final Matrix4f IDENTITY = new Matrix4f();
    private static final Matrix3f NORMAL = new Matrix3f();

    static {
        IDENTITY.setIdentity();
        NORMAL.setIdentity();
    }

    private CubeCorners() {}

    static List<Vector3f[]> collect(GeoBone bone) {
        if (bone.childCubes.isEmpty()) return Collections.emptyList();
        List<Vector3f[]> result = new ArrayList<>(bone.childCubes.size());
        for (GeoCube cube : bone.childCubes) {
            if (cube.mesh) continue;
            Vector3f[] corners = corners(cube, cube.mirror == null ? bone.mirror : cube.mirror);
            if (corners != null) {
                result.add(corners);
                applyTransform(cube, result, result.size() - 1);
            }
        }
        return Collections.unmodifiableList(result);
    }

    static List<Vector3f[]> faces(GeoBone bone) {
        if (bone.childCubes.isEmpty()) return Collections.emptyList();
        List<Vector3f[]> result = new ArrayList<>();
        for (GeoCube cube : bone.childCubes) {
            int first = result.size();
            if (cube.nativeGeometry != 0) {
                NativeFaces.Stream stream = NativeFaces
                    .transform(cube, IDENTITY, NORMAL, null, null, false, null, false);
                for (int i = 0; i < stream.count(); i++) {
                    Vector3f[] face = new Vector3f[4];
                    for (int v = 0; v < 4; v++) {
                        int offset = 3 * v;
                        face[v] = new Vector3f(
                            stream.get(i, offset),
                            stream.get(i, offset + 1),
                            stream.get(i, offset + 2));
                    }
                    result.add(face);
                }
            } else if (cube.quads != null) {
                for (GeoQuad quad : cube.quads) {
                    if (quad == null) continue;
                    Vector3f[] face = new Vector3f[4];
                    for (int v = 0; v < 4; v++) {
                        var p = quad.vertices[v].position;
                        face[v] = new Vector3f(p.x, p.y, p.z);
                    }
                    result.add(face);
                }
            }
            applyTransform(cube, result, first);
        }
        return result.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(result);
    }

    private static Vector3f[] corners(GeoCube cube, Boolean mirror) {
        Vector3f low = new Vector3f(Float.POSITIVE_INFINITY);
        Vector3f high = new Vector3f(Float.NEGATIVE_INFINITY);
        Vector3f[] face = { new Vector3f(), new Vector3f(), new Vector3f(), new Vector3f() };
        int count = 0;
        if (cube.nativeGeometry != 0) {
            // Skeleton-only models have no Java quads. Consume the borrowed stream before the next JNI call.
            NativeFaces.Stream stream = NativeFaces.transform(cube, IDENTITY, NORMAL, null, null, false, null, false);
            for (int i = 0; i < stream.count(); i++) {
                for (int v = 0; v < 4; v++) {
                    int offset = 3 * v;
                    face[v].set(stream.get(i, offset), stream.get(i, offset + 1), stream.get(i, offset + 2));
                }
                include(face, low, high);
                count++;
            }
        } else {
            for (GeoQuad quad : cube.quads) {
                if (quad == null) continue;
                for (int v = 0; v < 4; v++) {
                    var p = quad.vertices[v].position;
                    face[v].set(p.x, p.y, p.z);
                }
                include(face, low, high);
                count++;
            }
        }
        if (count == 0) return null;
        if (count == 1) {
            // A single UV face omits the opposite plane. Its winding identifies the outward direction
            // even for mirrored layouts (GeoCube.java:273-365), and the bake retains the signed size.
            Vector3f normal = face[1].sub(face[0])
                .cross(face[2].sub(face[0]));
            float inflate = (float) (2 * cube.inflate);
            extend(low, high, 0, normal.x, Math.abs(cube.size.x) / 16 + inflate);
            extend(low, high, 1, normal.y, Math.abs(cube.size.y) / 16 + inflate);
            extend(low, high, 2, normal.z, Math.abs(cube.size.z) / 16 + inflate);
        }

        Vector3f[] corners = new Vector3f[8];
        for (int k = 0; k < 8; k++) {
            float x = ((k & 1) != 0) ^ Boolean.TRUE.equals(mirror) ? high.x : low.x;
            corners[k] = new Vector3f(x, (k & 2) != 0 ? high.y : low.y, (k & 4) != 0 ? high.z : low.z);
        }
        return corners;
    }

    // GeoBuilder.java:131-133,301-321 bakes the transform into every vertex. The 1.7.10 engine
    // stores it separately until MatrixStack.beginCube. Return the same bone-local space for both views.
    private static void applyTransform(GeoCube cube, List<Vector3f[]> geometry, int first) {
        var r = cube.rotation;
        if (first == geometry.size() || (r.x == 0 && r.y == 0 && r.z == 0)) return;
        var p = cube.pivot;
        Vector3f pivot = new Vector3f(p.x, p.y, p.z).div(16);
        Quaternionf rotation = new Quaternionf().rotationZYX(r.z, r.y, r.x);
        for (int i = first; i < geometry.size(); i++) {
            for (Vector3f point : geometry.get(i)) point.sub(pivot)
                .rotate(rotation)
                .add(pivot);
        }
    }

    private static void include(Vector3f[] face, Vector3f low, Vector3f high) {
        for (Vector3f point : face) {
            low.min(point);
            high.max(point);
        }
    }

    private static void extend(Vector3f low, Vector3f high, int axis, float normal, float size) {
        if (normal > 0) low.setComponent(axis, high.get(axis) - size);
        if (normal < 0) high.setComponent(axis, low.get(axis) + size);
    }
}
