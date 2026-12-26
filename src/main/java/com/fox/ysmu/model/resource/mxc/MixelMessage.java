package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Bounded protobuf wire reader for the CC0 Mixel schemas in upstream src/main/proto. */
final class MixelMessage {

    // animation.proto:22-41 and AnimationBuilder.java:86-127. The 1.7 reader has no generated
    // Quickbuf accessors. Keep all BoneAnimation and BoneKeyFrame fields inline, including repeated
    // pre/post vectors. Larger records (geo_model.proto:8-39) use a small tail, high tags stay sparse.
    private static final int SMALL_TAGS = 8;
    private Field one, two, three, four;
    private Field[] small;
    private Map<Integer, Field> other;

    private abstract static class Field {

        Field next;
        Field last = this;
    }

    private static final class Numeric extends Field {

        final int wire;
        final long value;

        Numeric(int wire, long value) {
            this.wire = wire;
            this.value = value;
        }
    }

    // ProtoUtil.java:19-24, ModelFileView.java:250-265 and AssetFileView.java:111-120 borrow a bounded
    // input while its owner is alive. Here a child can outlive its parent, and bytes() exposes a mutable
    // array. Only borrow private storage. A caller-owned input is copied and an exposed field is always
    // parsed as caller-owned, so an earlier child remains independent of edits to its parent.
    private static final class Bytes extends Field {

        final byte[] data;
        final int offset;
        final int length;
        private boolean shared;
        private volatile byte[] exposed;

        Bytes(ByteBuffer input, int length, boolean borrow) {
            this.length = length;
            this.shared = borrow;
            if (borrow) {
                data = input.array();
                offset = input.position();
                input.position(offset + length);
            } else {
                data = new byte[length];
                offset = 0;
                input.get(data);
            }
        }

        synchronized byte[] expose() {
            if (exposed == null) exposed = shared ? Arrays.copyOfRange(data, offset, offset + length) : data;
            return exposed;
        }

        ByteBuffer buffer() {
            var visible = exposed;
            return visible == null ? ByteBuffer.wrap(data, offset, length) : ByteBuffer.wrap(visible);
        }

        synchronized MixelMessage parse(Budget budget, int depth, ByteBuffer siblings) throws IOException {
            if (exposed != null) return read(ByteBuffer.wrap(exposed), budget, depth, false);
            shared = true;
            if (siblings == null || siblings.array() != data) return read(buffer(), budget, depth, true);
            // ProtoUtil.java:19-24. Only the backing array and offsets survive read(). Reuse the
            // local cursor for this list, always restricting it to this child's exact byte range.
            siblings.limit(offset + length);
            siblings.position(offset);
            return read(siblings, budget, depth, true);
        }

        // animation.proto:22-33, AnimationBuilder.java:119-127. The canonical float branch is
        // precisely one fixed32 field. Programs and noncanonical encodings still use the full reader.
        synchronized Object expression(Budget budget, int depth) throws IOException {
            byte[] visible = exposed == null ? data : exposed;
            int p = exposed == null ? offset : 0;
            if (length != 5 || visible[p] != 13) return parse(budget, depth, null);
            if (depth > 64) throw new IOException("Protobuf nesting limit");
            if (--budget.fields < 0) throw new IOException("Invalid protobuf tag/count");
            int bits = (visible[p + 1] & 255) | (visible[p + 2] & 255) << 8
                | (visible[p + 3] & 255) << 16
                | visible[p + 4] << 24;
            float value = Float.intBitsToFloat(bits);
            if (!Float.isFinite(value)) throw new IOException("Non-finite model value");
            return value;
        }
    }

    private static final class Budget {

        int fields = 1_000_000;
        long copied = 256L * 1024 * 1024;
    }

    private final Budget budget;
    private final int depth;

    private MixelMessage(Budget budget, int depth) throws IOException {
        if (depth > 64) throw new IOException("Protobuf nesting limit");
        this.budget = budget;
        this.depth = depth;
    }

    static MixelMessage read(byte[] bytes) throws IOException {
        return read(ByteBuffer.wrap(bytes), new Budget(), 0, false);
    }

    private static MixelMessage read(ByteBuffer input, Budget budget, int depth, boolean borrow) throws IOException {
        MixelMessage result = new MixelMessage(budget, depth);
        input.order(ByteOrder.LITTLE_ENDIAN);
        while (input.hasRemaining()) {
            long tag = varint(input);
            int field = (int) (tag >>> 3);
            int wire = (int) (tag & 7);
            if (tag < 0 || (tag >>> 3) > 0x1fffffff || field <= 0 || --budget.fields < 0)
                throw new IOException("Invalid protobuf tag/count");
            Field value;
            switch (wire) {
                case 0 -> value = new Numeric(wire, varint(input));
                case 1 -> {
                    require(input, 8);
                    value = new Numeric(wire, input.getLong());
                }
                case 2 -> {
                    long length = varint(input);
                    if (length < 0 || length > input.remaining())
                        throw new IOException("Protobuf length exceeds input");
                    // Charge the same logical length on every parse, even when the child borrows it.
                    if (length > budget.copied) throw new IOException("Protobuf allocation limit");
                    budget.copied -= length;
                    value = new Bytes(input, (int) length, borrow);
                }
                case 5 -> {
                    require(input, 4);
                    value = new Numeric(wire, input.getInt());
                }
                default -> throw new IOException("Unsupported protobuf wire type " + wire);
            }
            result.append(field, value);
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
        return first(id) != null;
    }

    private Field first(int id) {
        return switch (id) {
            case 1 -> one;
            case 2 -> two;
            case 3 -> three;
            case 4 -> four;
            default -> {
                if (id <= SMALL_TAGS) yield id < 5 || small == null ? null : small[id - 5];
                yield other == null ? null : other.get(id);
            }
        };
    }

    // A single field needs no list. Repeated reads follow wire order, singular reads use the last tag.
    private void append(int id, Field value) {
        Field head = first(id);
        if (head != null) {
            head.last.next = value;
            head.last = value;
            return;
        }
        switch (id) {
            case 1 -> one = value;
            case 2 -> two = value;
            case 3 -> three = value;
            case 4 -> four = value;
            default -> {
                if (id <= SMALL_TAGS) {
                    if (small == null) small = new Field[SMALL_TAGS - 4];
                    small[id - 5] = value;
                } else {
                    if (other == null) other = new HashMap<>();
                    other.put(id, value);
                }
            }
        }
    }

    private Field last(int id) {
        Field head = first(id);
        return head == null ? null : head.last;
    }

    long number(int id) throws IOException {
        Field field = last(id);
        if (field == null) return 0;
        if (!(field instanceof Numeric number) || number.wire != 0)
            throw new IOException("Expected protobuf integer " + id);
        return number.value;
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
        if (!(field instanceof Numeric number) || number.wire != 5)
            throw new IOException("Expected protobuf float " + id);
        float value = Float.intBitsToFloat((int) number.value);
        if (!Float.isFinite(value)) throw new IOException("Non-finite model value");
        return value;
    }

    private Bytes lastBytes(int id) throws IOException {
        Field field = last(id);
        if (field == null) return null;
        if (!(field instanceof Bytes bytes)) throw new IOException("Expected protobuf bytes " + id);
        return bytes;
    }

    byte[] bytes(int id) throws IOException {
        Bytes field = lastBytes(id);
        return field == null ? new byte[0] : field.expose();
    }

    static String utf8(byte[] bytes) throws IOException {
        return utf8(ByteBuffer.wrap(bytes));
    }

    private static String utf8(ByteBuffer input) throws IOException {
        return StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(input)
            .toString();
    }

    String text(int id) throws IOException {
        Bytes field = lastBytes(id);
        return field == null ? "" : utf8(field.buffer());
    }

    MixelMessage message(int id) throws IOException {
        Bytes field = lastBytes(id);
        return field == null ? new MixelMessage(budget, depth + 1) : field.parse(budget, depth + 1, null);
    }

    List<MixelMessage> messages(int id) throws IOException {
        Field head = first(id);
        if (head == null) return List.of();
        ByteBuffer siblings = head instanceof Bytes first && head.next instanceof Bytes second
            && first.data == second.data ? ByteBuffer.wrap(first.data) : null;
        List<MixelMessage> result = new ArrayList<>();
        for (Field field = head; field != null; field = field.next) {
            if (!(field instanceof Bytes bytes)) throw new IOException("Expected protobuf message " + id);
            result.add(bytes.parse(budget, depth + 1, siblings));
        }
        return result;
    }

    /** Vector3v.java:24-41. Store common numeric components directly in the final keyframe array. */
    Object[] expressionVector(int id) throws IOException {
        Field first = first(id);
        int count = 0;
        for (Field field = first; field != null; field = field.next) count++;
        if (count != 1 && count != 3) throw new IOException("Invalid MXC keyframe vector");
        Object[] values = new Object[count];
        int i = 0;
        for (Field field = first; field != null; field = field.next) {
            if (!(field instanceof Bytes bytes)) throw new IOException("Expected protobuf message " + id);
            values[i++] = bytes.expression(budget, depth + 1);
        }
        return values;
    }

    List<String> texts(int id) throws IOException {
        List<String> result = new ArrayList<>();
        for (Field field = first(id); field != null; field = field.next) {
            if (!(field instanceof Bytes bytes)) throw new IOException("Expected protobuf string " + id);
            result.add(utf8(bytes.buffer()));
        }
        return result;
    }

    float[] floats(int id) throws IOException {
        // The byte and field budgets bound the sum. Validate all layouts before checking finiteness.
        int count = 0;
        Field head = first(id);
        for (Field field = head; field != null; field = field.next) {
            if (field instanceof Numeric number && number.wire == 5) count++;
            else if (field instanceof Bytes bytes) {
                if (bytes.length % Float.BYTES != 0) throw new IOException("Invalid packed floats");
                count += bytes.length / Float.BYTES;
            } else throw new IOException("Expected packed floats");
        }
        float[] values = new float[count];
        int index = 0;
        for (Field field = head; field != null; field = field.next) {
            if (field instanceof Bytes bytes) {
                ByteBuffer packed = bytes.buffer()
                    .order(ByteOrder.LITTLE_ENDIAN);
                while (packed.hasRemaining()) values[index++] = packed.getFloat();
            } else values[index++] = Float.intBitsToFloat((int) ((Numeric) field).value);
        }
        for (float value : values) if (!Float.isFinite(value)) throw new IOException("Non-finite packed float");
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
        for (Field field = first(id); field != null; field = field.next) {
            if (field instanceof Numeric number && number.wire == 0) {
                long value = number.value;
                if (value < 0 || value > maximum) throw new IOException("Integer out of range");
                result.add((int) value);
            } else if (field instanceof Bytes bytes) {
                ByteBuffer packed = bytes.buffer();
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
