package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded protobuf wire reader for the CC0 Mixel schemas in upstream src/main/proto. */
final class MixelMessage {

    private record Field(int wire, Object value) {}

    private final Map<Integer, List<Field>> fields = new LinkedHashMap<>();

    private static final class Budget {

        int fields = 1_000_000;
        long copied = 256L * 1024 * 1024;
    }

    private final Budget budget;
    private final int depth;

    private MixelMessage(Budget budget, int depth) {
        this.budget = budget;
        this.depth = depth;
    }

    static MixelMessage read(byte[] bytes) throws IOException {
        return read(bytes, new Budget(), 0);
    }

    private static MixelMessage read(byte[] bytes, Budget budget, int depth) throws IOException {
        if (depth > 64) throw new IOException("Protobuf nesting limit");
        MixelMessage result = new MixelMessage(budget, depth);
        ByteBuffer input = ByteBuffer.wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN);
        while (input.hasRemaining()) {
            long tag = varint(input);
            int field = (int) (tag >>> 3);
            int wire = (int) (tag & 7);
            if (tag < 0 || (tag >>> 3) > 0x1fffffff || field <= 0 || --budget.fields < 0)
                throw new IOException("Invalid protobuf tag/count");
            Object value;
            switch (wire) {
                case 0 -> value = varint(input);
                case 1 -> {
                    require(input, 8);
                    value = input.getLong();
                }
                case 2 -> {
                    long length = varint(input);
                    if (length < 0 || length > input.remaining())
                        throw new IOException("Protobuf length exceeds input");
                    if (length > budget.copied) throw new IOException("Protobuf allocation limit");
                    budget.copied -= length;
                    byte[] data = new byte[(int) length];
                    input.get(data);
                    value = data;
                }
                case 5 -> {
                    require(input, 4);
                    value = input.getInt();
                }
                default -> throw new IOException("Unsupported protobuf wire type " + wire);
            }
            result.fields.computeIfAbsent(field, ignored -> new ArrayList<>())
                .add(new Field(wire, value));
        }
        return result;
    }

    static long varint(ByteBuffer input) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            require(input, 1);
            int next = input.get() & 255;
            if (shift == 63 && (next & 254) != 0) throw new IOException("Protobuf varint overflow");
            value |= (long) (next & 127) << shift;
            if (next < 128) return value;
        }
        throw new IOException("Protobuf varint overflow");
    }

    private static void require(ByteBuffer input, int length) throws IOException {
        if (input.remaining() < length) throw new IOException("Truncated protobuf field");
    }

    boolean has(int id) {
        return fields.containsKey(id);
    }

    private Field last(int id) {
        List<Field> values = fields.get(id);
        return values == null ? null : values.get(values.size() - 1);
    }

    long number(int id) throws IOException {
        Field field = last(id);
        if (field == null) return 0;
        if (field.wire != 0) throw new IOException("Expected protobuf integer " + id);
        return (Long) field.value;
    }

    int integer(int id) throws IOException {
        long value = number(id);
        if (value < 0 || value > Integer.MAX_VALUE) throw new IOException("Protobuf integer out of range");
        return (int) value;
    }

    /** AssetFileView.java:105-108 treats blob IDs as unsigned uint32, unlike array indices. */
    int unsignedInteger(int id) throws IOException {
        long value = number(id);
        if (value < 0 || value > 0xffff_ffffL) throw new IOException("Protobuf uint32 out of range");
        return (int) value;
    }

    float scalar(int id) throws IOException {
        Field field = last(id);
        if (field == null) return 0;
        if (field.wire != 5) throw new IOException("Expected protobuf float " + id);
        float value = Float.intBitsToFloat((Integer) field.value);
        if (!Float.isFinite(value)) throw new IOException("Non-finite model value");
        return value;
    }

    byte[] bytes(int id) throws IOException {
        Field field = last(id);
        if (field == null) return new byte[0];
        if (field.wire != 2) throw new IOException("Expected protobuf bytes " + id);
        return (byte[]) field.value;
    }

    static String utf8(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString();
    }

    String text(int id) throws IOException {
        return utf8(bytes(id));
    }

    MixelMessage message(int id) throws IOException {
        return read(bytes(id), budget, depth + 1);
    }

    List<MixelMessage> messages(int id) throws IOException {
        List<MixelMessage> result = new ArrayList<>();
        for (Field field : fields.getOrDefault(id, List.of())) {
            if (field.wire != 2) throw new IOException("Expected protobuf message " + id);
            result.add(read((byte[]) field.value, budget, depth + 1));
        }
        return result;
    }

    List<String> texts(int id) throws IOException {
        List<String> result = new ArrayList<>();
        for (Field field : fields.getOrDefault(id, List.of())) {
            if (field.wire != 2) throw new IOException("Expected protobuf string " + id);
            result.add(utf8((byte[]) field.value));
        }
        return result;
    }

    float[] floats(int id) throws IOException {
        List<Float> result = new ArrayList<>();
        for (Field field : fields.getOrDefault(id, List.of())) {
            if (field.wire == 5) result.add(Float.intBitsToFloat((Integer) field.value));
            else if (field.wire == 2) {
                ByteBuffer packed = ByteBuffer.wrap((byte[]) field.value)
                    .order(ByteOrder.LITTLE_ENDIAN);
                if (packed.remaining() % 4 != 0) throw new IOException("Invalid packed floats");
                while (packed.hasRemaining()) result.add(packed.getFloat());
            } else throw new IOException("Expected packed floats");
        }
        float[] values = new float[result.size()];
        for (int i = 0; i < values.length; i++) {
            values[i] = result.get(i);
            if (!Float.isFinite(values[i])) throw new IOException("Non-finite packed float");
        }
        return values;
    }

    List<Integer> integers(int id) throws IOException {
        return integers(id, Integer.MAX_VALUE);
    }

    List<Integer> unsignedIntegers(int id) throws IOException {
        return integers(id, 0xffff_ffffL);
    }

    private List<Integer> integers(int id, long maximum) throws IOException {
        List<Integer> result = new ArrayList<>();
        for (Field field : fields.getOrDefault(id, List.of())) {
            if (field.wire == 0) {
                long value = (Long) field.value;
                if (value < 0 || value > maximum) throw new IOException("Integer out of range");
                result.add((int) value);
            } else if (field.wire == 2) {
                ByteBuffer packed = ByteBuffer.wrap((byte[]) field.value);
                while (packed.hasRemaining()) {
                    long value = varint(packed);
                    if (value < 0 || value > maximum) throw new IOException("Packed integer out of range");
                    result.add((int) value);
                }
            } else throw new IOException("Expected packed integers");
        }
        return result;
    }
}
