package com.fox.ysmu.model.resource.mxc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Output counterpart to MixelMessage. Reuses the CC0 physics wire primitives and preserves explicit zero values. */
final class MxcProto {

    private final Buffer out = new Buffer();

    // The 1.7 encoder mirrors the nested Quickbuf messages in AnimationBuilder.java:86-127.
    // Copy an embedded message straight into its parent. Only encode() hands out a byte array.
    private static final class Buffer extends ByteArrayOutputStream {

        void messageHeader(int tag, int length) {
            varint(this, ((long) tag << 3) | 2);
            varint(this, length);
        }

        void message(int tag, Buffer source) {
            int length = source.count;
            messageHeader(tag, length);
            write(source.buf, 0, length);
        }
    }

    MxcProto number(int tag, int value) {
        PhysicsWire.number(out, tag, value);
        return this;
    }

    MxcProto flag(int tag, boolean value) {
        return number(tag, value ? 1 : 0);
    }

    MxcProto number(int tag, long value) {
        varint(out, (long) tag << 3);
        varint(out, value);
        return this;
    }

    MxcProto scalar(int tag, float value) {
        PhysicsWire.scalar(out, tag, value);
        return this;
    }

    MxcProto floats(int tag, float[] values) {
        ByteBuffer data = ByteBuffer.allocate(Math.multiplyExact(values.length, Float.BYTES))
            .order(ByteOrder.LITTLE_ENDIAN);
        for (float value : values) data.putFloat(value);
        return bytes(tag, data.array());
    }

    MxcProto integers(int tag, int[] values) {
        var packed = new ByteArrayOutputStream(values.length);
        for (int value : values) varint(packed, Integer.toUnsignedLong(value));
        return bytes(tag, packed.toByteArray());
    }

    MxcProto text(int tag, String value) {
        return bytes(tag, value.getBytes(StandardCharsets.UTF_8));
    }

    MxcProto message(int tag, MxcProto value) {
        out.message(tag, value.out);
        return this;
    }

    // AnimationBuilder.java:119-127. The number arm of ExpressionValue is always present, even
    // for +0.0. Its nested message consists of a one-byte field-1 key and a fixed32.
    void numericExpression(int tag, float value) {
        out.messageHeader(tag, 1 + Float.BYTES);
        PhysicsWire.scalar(out, 1, value);
    }

    void reset() {
        out.reset();
    }

    MxcProto append(byte[] fields) {
        out.write(fields, 0, fields.length);
        return this;
    }

    MxcProto entry(int tag, String key, byte[] value) {
        return message(
            tag,
            new MxcProto().text(1, key)
                .bytes(2, value));
    }

    MxcProto strings(int tag, Map<String, String> values) {
        values.forEach(
            (key, value) -> message(
                tag,
                new MxcProto().text(1, key)
                    .text(2, value)));
        return this;
    }

    MxcProto bytes(int tag, byte[] value) {
        PhysicsWire.bytes(out, tag, value);
        return this;
    }

    byte[] encode() {
        return out.toByteArray();
    }

    int size() {
        return out.size();
    }

    static void varint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7fL) != 0) {
            out.write((int) value | 128);
            value >>>= 7;
        }
        out.write((int) value);
    }

    /** ModelExporter.java:81-90 updates only Info.export, preserving original unknown fields on re-export. */
    static byte[] replaceMessage(byte[] data, int field, byte[] replacement) throws IOException {
        var input = ByteBuffer.wrap(data);
        var result = new ByteArrayOutputStream(data.length);
        while (input.hasRemaining()) {
            int start = input.position();
            long tag = MixelMessage.varint(input);
            int kind = (int) (tag & 7);
            long length = switch (kind) {
                case 0 -> {
                    MixelMessage.varint(input);
                    yield 0L;
                }
                case 1 -> 8L;
                case 2 -> MixelMessage.varint(input);
                case 5 -> 4L;
                default -> throw new IOException("Unsupported wire type in model manifest");
            };
            if (length < 0 || length > input.remaining()) throw new IOException("Truncated model manifest field");
            input.position(input.position() + (int) length);
            if ((tag >>> 3) != field) result.write(data, start, input.position() - start);
            else if (kind != 2) throw new IOException("Expected message field " + field);
        }
        PhysicsWire.bytes(result, field, replacement);
        return result.toByteArray();
    }
}
