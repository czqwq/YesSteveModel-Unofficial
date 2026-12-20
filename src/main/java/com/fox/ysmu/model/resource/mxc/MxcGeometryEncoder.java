package com.fox.ysmu.model.resource.mxc;

import java.util.LinkedHashMap;

import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawCube;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawGeometry;

/**
 * GeoBuilder.java:28-58,71-94,290-336. The 1.7 folder reader already bakes the mirrored pivot,
 * radians and cube transforms. Keep those values, and index the position and UV streams separately.
 */
final class MxcGeometryEncoder {

    private MxcGeometryEncoder() {}

    static byte[] encode(RawGeometry source) {
        var geometry = new MxcProto();
        var cubes = new MxcProto();
        for (var bone : source.bones) {
            var entry = new MxcProto().text(1, bone.name);
            if (bone.parentName != null && !bone.parentName.isEmpty()) entry.text(2, bone.parentName);
            entry.floats(3, bone.pivot)
                .floats(4, bone.rotation)
                .number(6, bone.cubes.size());
            geometry.message(1, entry);
            for (var cube : bone.cubes) cubes.message(1, cube(cube));
        }
        var properties = new MxcProto().scalar(1, source.textureHeight)
            .scalar(2, source.textureWidth);
        return geometry.message(2, properties)
            .message(3, cubes)
            .encode();
    }

    private record Position(float x, float y, float z) {}

    private record Uv(float u, float v) {}

    private static MxcProto cube(RawCube cube) {
        int count = cube.faces.size();
        var result = new MxcProto().number(1, count);
        if (count == 0) return result;
        var positions = new LinkedHashMap<Position, Integer>();
        var uvs = new LinkedHashMap<Uv, Integer>();
        var positionIndices = new int[count * 4];
        var uvIndices = new int[count * 4];
        var normals = new float[count * 3];
        for (int f = 0; f < count; f++) {
            var face = cube.faces.get(f);
            System.arraycopy(face.normal, 0, normals, f * 3, 3);
            for (int v = 0; v < 4; v++) {
                float[] p = face.positions[v];
                var position = new Position(p[0], p[1], p[2]);
                var uv = new Uv(face.u[v], face.v[v]);
                positionIndices[4 * f + v] = positions.computeIfAbsent(position, ignored -> positions.size());
                uvIndices[4 * f + v] = uvs.computeIfAbsent(uv, ignored -> uvs.size());
            }
        }
        var xyz = new float[positions.size() * 3];
        positions.forEach((value, i) -> {
            xyz[i * 3] = value.x();
            xyz[i * 3 + 1] = value.y();
            xyz[i * 3 + 2] = value.z();
        });
        var uv = new float[uvs.size() * 2];
        uvs.forEach((value, i) -> {
            uv[i * 2] = value.u();
            uv[i * 2 + 1] = value.v();
        });
        return result.floats(2, xyz)
            .integers(3, positionIndices)
            .floats(4, uv)
            .integers(5, uvIndices)
            .floats(6, normals);
    }

    static MxcProto stats(RawGeometry main) {
        int cubes = 0;
        int faces = 0;
        for (var bone : main.bones) {
            cubes += bone.cubes.size();
            for (var cube : bone.cubes) faces += cube.faces.size();
        }
        return new MxcProto().number(1, main.bones.size())
            .number(2, cubes)
            .number(3, faces);
    }
}
