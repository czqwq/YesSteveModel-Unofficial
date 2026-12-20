package com.fox.ysmu.client.model;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;

import javax.vecmath.Vector3f;

import net.minecraft.util.EnumFacing;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import software.bernie.geckolib3.geo.raw.pojo.ModelProperties;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoCube;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.geo.render.built.GeoQuad;
import software.bernie.geckolib3.geo.render.built.GeoVertex;

/**
 * BakedModelCache.java:170-213. The 1.7 Java renderer consumes a full host mesh, so persist only its bake
 * fields. A preorder stream with explicit depths makes cycles or cross-links unrepresentable. Handles, poses,
 * texture overrides, physics and bound locators are session resources. Cache limits only decline reuse.
 */
final class BakedGeometryCodec {

    private static final Gson METADATA = new GsonBuilder().serializeNulls()
        .create();
    private static final int MAX_PROPERTIES = 4 * 1024 * 1024;
    private static final int MAX_NAME = 1 << 20;
    private static final int MAX_DEPTH = 512;
    private static final int MAX_BONES = 65536;
    private static final int MAX_CUBES = 1 << 18;
    private static final int MAX_SLOTS = 1 << 21;
    private static final EnumFacing[] FACES = EnumFacing.values();

    private BakedGeometryCodec() {}

    private record Pending(GeoBone bone, int depth) {}

    static void write(DataOutputStream out, GeoModel model) throws IOException {
        SharedBakeCache.writeText(out, METADATA.toJson(model.properties), MAX_PROPERTIES);
        ArrayDeque<Pending> pending = new ArrayDeque<>();
        for (GeoBone root : model.topLevelBones) pending.addLast(new Pending(root, 0));
        int bones = 0;
        int cubes = 0;
        int slots = 0;
        while (!pending.isEmpty()) {
            var next = pending.removeFirst();
            if (next.depth >= MAX_DEPTH || ++bones > MAX_BONES) throw new IOException("Oversize skeleton");
            GeoBone bone = next.bone;
            out.writeShort(next.depth);
            SharedBakeCache.writeText(out, bone.getName(), MAX_NAME);
            out.writeInt(bone.nativeBoneIndex);
            writeFlag(out, bone.mirror);
            writeFlag(out, bone.dontRender);
            writeFlag(out, bone.reset);
            out.writeBoolean(bone.inflate != null);
            if (bone.inflate != null) out.writeDouble(bone.inflate);
            out.writeFloat(bone.rotationPointX);
            out.writeFloat(bone.rotationPointY);
            out.writeFloat(bone.rotationPointZ);
            out.writeFloat(bone.getRotationX());
            out.writeFloat(bone.getRotationY());
            out.writeFloat(bone.getRotationZ());
            out.writeInt(bone.childCubes.size());
            for (GeoCube cube : bone.childCubes) {
                if (cube.nativeGeometry != 0 || ++cubes > MAX_CUBES || cube.quads.length > MAX_SLOTS - slots)
                    throw new IOException("Unsupported geometry cache input");
                slots += cube.quads.length;
                writeCube(out, cube);
            }
            for (int i = bone.childBones.size() - 1; i >= 0; --i)
                pending.addFirst(new Pending(bone.childBones.get(i), next.depth + 1));
        }
        out.writeShort(-1);
    }

    static GeoModel read(DataInputStream in) throws IOException {
        GeoModel model = new GeoModel();
        model.properties = METADATA.fromJson(SharedBakeCache.readText(in, MAX_PROPERTIES), ModelProperties.class);
        if (model.properties == null || model.properties.getWidthScale() == null
            || model.properties.getHeightScale() == null
            || !Double.isFinite(model.properties.getWidthScale())
            || !Double.isFinite(model.properties.getHeightScale())) throw new IOException("Invalid model properties");
        GeoBone[] ancestors = new GeoBone[MAX_DEPTH];
        int previous = -1;
        int bones = 0;
        int cubes = 0;
        int slots = 0;
        for (int depth = in.readShort(); depth != -1; depth = in.readShort()) {
            if (depth < 0 || depth >= MAX_DEPTH || depth > previous + 1 || ++bones > MAX_BONES)
                throw new IOException("Invalid skeleton depth or size");
            previous = depth;
            GeoBone bone = new GeoBone();
            ancestors[depth] = bone;
            if (depth == 0) model.topLevelBones.add(bone);
            else {
                bone.parent = ancestors[depth - 1];
                bone.parent.childBones.add(bone);
            }
            bone.setModelRendererName(SharedBakeCache.readText(in, MAX_NAME));
            bone.nativeBoneIndex = in.readInt();
            if (bone.nativeBoneIndex != -1 && bone.nativeBoneIndex != bones - 1)
                throw new IOException("Invalid bone index");
            bone.mirror = readFlag(in);
            bone.dontRender = readFlag(in);
            bone.reset = readFlag(in);
            bone.inflate = flag(in) ? in.readDouble() : null;
            bone.rotationPointX = in.readFloat();
            bone.rotationPointY = in.readFloat();
            bone.rotationPointZ = in.readFloat();
            bone.setRotationX(in.readFloat());
            bone.setRotationY(in.readFloat());
            bone.setRotationZ(in.readFloat());
            int count = SharedBakeCache.count(in, MAX_CUBES - cubes, 51);
            cubes += count;
            for (int i = 0; i < count; ++i) {
                GeoCube cube = readCube(in, model.properties, MAX_SLOTS - slots);
                slots += cube.quads.length;
                bone.childCubes.add(cube);
            }
        }
        // GeoBuilder.java:42-66 and rust/ysmu_native/src/geometry/bake.rs:418-450 derive these from the tree.
        chain(model, "LeftHandLocator", model.leftHandBones);
        chain(model, "RightHandLocator", model.rightHandBones);
        chain(model, "ElytraLocator", model.elytraBones);
        model.firstPersonHead = model.getBone("AllHead")
            .orElse(null);
        model.firstPersonViewLocator = model.getBone("ViewLocator")
            .orElse(null);
        return model;
    }

    private static void chain(GeoModel model, String name, List<GeoBone> chain) {
        for (GeoBone bone = model.getBone(name)
            .orElse(null); bone != null; bone = bone.parent) chain.add(bone);
        Collections.reverse(chain);
    }

    private static void writeCube(DataOutputStream out, GeoCube cube) throws IOException {
        writeVector(out, cube.size);
        writeVector(out, cube.pivot);
        writeVector(out, cube.rotation);
        out.writeDouble(cube.inflate);
        writeFlag(out, cube.mirror);
        out.writeBoolean(cube.mesh);
        out.writeBoolean(cube.hasNegSize);
        out.writeInt(cube.quads.length);
        for (GeoQuad quad : cube.quads) {
            out.writeBoolean(quad != null);
            if (quad == null) continue;
            if (quad.vertices.length != 4) throw new IOException("Invalid quad");
            out.writeByte(quad.direction == null ? -1 : quad.direction.ordinal());
            writeVector(out, quad.normalVector);
            out.writeInt(quad.uvRotation);
            for (GeoVertex vertex : quad.vertices) {
                writeVector(out, vertex.position);
                out.writeFloat(vertex.textureU);
                out.writeFloat(vertex.textureV);
            }
        }
    }

    private static GeoCube readCube(DataInputStream in, ModelProperties properties, int remaining) throws IOException {
        GeoCube cube = GeoCube.createFromPolyMesh(null, properties);
        cube.size = readVector(in);
        cube.pivot = readVector(in);
        cube.rotation = readVector(in);
        cube.inflate = in.readDouble();
        cube.mirror = readFlag(in);
        cube.mesh = flag(in);
        cube.hasNegSize = flag(in);
        int count = SharedBakeCache.count(in, remaining, 1);
        if (!cube.mesh && count != 6) throw new IOException("Invalid cube faces");
        cube.quads = new GeoQuad[count];
        for (int i = 0; i < count; ++i) {
            if (!flag(in)) continue;
            int direction = in.readByte();
            if (direction < -1 || direction >= FACES.length) throw new IOException("Invalid face direction");
            Vector3f normal = readVector(in);
            int rotation = in.readInt();
            GeoVertex[] vertices = new GeoVertex[4];
            for (int v = 0; v < 4; ++v) vertices[v] = new GeoVertex(readVector(in), in.readFloat(), in.readFloat());
            GeoQuad quad = new GeoQuad(vertices, normal);
            quad.direction = direction == -1 ? null : FACES[direction];
            quad.uvRotation = rotation;
            cube.quads[i] = quad;
        }
        return cube;
    }

    private static void writeVector(DataOutputStream out, Vector3f vector) throws IOException {
        out.writeFloat(vector.x);
        out.writeFloat(vector.y);
        out.writeFloat(vector.z);
    }

    private static Vector3f readVector(DataInputStream in) throws IOException {
        return new Vector3f(in.readFloat(), in.readFloat(), in.readFloat());
    }

    private static void writeFlag(DataOutputStream out, Boolean value) throws IOException {
        out.writeByte(value == null ? -1 : value ? 1 : 0);
    }

    private static Boolean readFlag(DataInputStream in) throws IOException {
        return switch (in.readByte()) {
            case -1 -> null;
            case 0 -> false;
            case 1 -> true;
            default -> throw new IOException("Invalid optional flag");
        };
    }

    private static boolean flag(DataInputStream in) throws IOException {
        Boolean value = readFlag(in);
        if (value == null) throw new IOException("Missing flag");
        return value;
    }
}
