package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/** Inverts upstream MolangSourceParser's lowering for the existing interpreter, without executing imported code. */
final class PortableMolang {

    private static final String[] BINARY = { "", "&&", "||", "<", "<=", ">", ">=", "==", "!=", "+", "-", "*", "/" };
    private static final String[] MATH = { "", "abs", "clamp", "cos", "exp", "floor", "lerp", "max", "min_angle", "min",
        "mod", "pow", "round", "sin", "sqrt" };
    private final ByteBuffer input;
    private int nodes;

    private PortableMolang(byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > 1048576) throw new IOException("Portable program size limit");
        input = ByteBuffer.wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN);
    }

    static String source(MixelMessage envelope) throws IOException {
        if (envelope.has(3) && envelope.integer(1) == 0 && !envelope.has(2)) return envelope.text(3);
        if (envelope.integer(1) != 1 || !envelope.has(2)) throw new IOException("Unsupported model program format");
        PortableMolang reader = new PortableMolang(envelope.bytes(2));
        int count = reader.count(4096);
        if (count == 0) throw new IOException("Empty portable program");
        List<String> roots = new ArrayList<>();
        for (int i = 0; i < count; i++) roots.add(reader.node(1));
        if (reader.input.hasRemaining()) throw new IOException("Trailing portable program bytes");
        return roots.size() == 1 ? roots.get(0) : String.join(";", roots) + ";";
    }

    private String node(int depth) throws IOException {
        if (depth > 256 || ++nodes > 65535) throw new IOException("Portable program node limit");
        return switch (next()) {
            case 1 -> {
                require(4);
                float value = input.getFloat();
                if (!Float.isFinite(value)) throw new IOException("Non-finite program literal");
                // The port's interpreter does not tokenize scientific notation as a numeric literal.
                yield new BigDecimal(Float.toString(value)).toPlainString();
            }
            case 2 -> bool() ? "1" : "0";
            case 3 -> "'" + text(65535).replace("\\", "\\\\")
                .replace("'", "\\'") + "'";
            case 4 -> "null";
            case 5 -> {
                String ref = symbol();
                int access = next();
                if (access == 0) yield ref;
                if (access != 1) throw new IOException("Unknown symbol access");
                yield ref + "(" + children(count(255), depth) + ")";
            }
            case 6 -> node(depth + 1) + "." + identifier();
            case 7 -> node(depth + 1) + "[" + node(depth + 1) + "]";
            case 8 -> {
                int op = next();
                if (op < 1 || op > 3) throw new IOException("Unknown unary operator");
                yield (op == 1 ? "!" : op == 2 ? "-" : "+") + "(" + node(depth + 1) + ")";
            }
            case 9 -> {
                int op = next();
                if (op < 1 || op >= BINARY.length) throw new IOException("Unknown binary operator");
                yield "(" + node(depth + 1) + BINARY[op] + node(depth + 1) + ")";
            }
            case 10 -> "(" + node(depth + 1) + "??" + node(depth + 1) + ")";
            case 11 -> "(" + node(depth + 1) + "?" + node(depth + 1) + ":" + node(depth + 1) + ")";
            case 12 -> "(" + node(depth + 1) + "=" + node(depth + 1) + ")";
            case 13 -> {
                int count = count(4096);
                List<String> values = new ArrayList<>();
                for (int i = 0; i < count; i++) values.add(node(depth + 1));
                yield "{" + String.join(";", values) + ";}";
            }
            case 14 -> {
                int control = next();
                if (control == 1) yield bool() ? "return " + node(depth + 1) : "return";
                if (control == 2) yield "break";
                if (control == 3) yield "continue";
                throw new IOException("Unknown control operator");
            }
            case 15 -> "loop(" + node(depth + 1) + "," + node(depth + 1) + ")";
            case 16 -> "for_each(" + symbol() + "," + node(depth + 1) + "," + node(depth + 1) + ")";
            case 17 -> "(" + node(depth + 1) + "->" + node(depth + 1) + ")";
            case 18 -> {
                int op = next();
                if (op < 1 || op >= MATH.length) throw new IOException("Unknown math operator");
                int count = count(255);
                int expected = op == 2 || op == 6 ? 3 : op == 7 || op >= 9 && op <= 11 ? 2 : 1;
                if (count != expected) throw new IOException("Invalid math arity");
                yield "math." + MATH[op] + "(" + children(count, depth) + ")";
            }
            default -> throw new IOException("Unknown portable program node");
        };
    }

    private String children(int count, int depth) throws IOException {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < count; i++) values.add(node(depth + 1));
        return String.join(",", values);
    }

    private String symbol() throws IOException {
        int domain = next();
        String name = text(domain >= 3 ? 256 : 128);
        if (domain == 1) {
            if (name.startsWith("__ysm_roaming_")) return "v.roaming." + name.substring(14);
            return "v." + checkedIdentifier(name);
        }
        if (domain == 2)
            return "_this".equals(name) ? "this" : "args".equals(name) ? "args" : "t." + checkedIdentifier(name);
        if (domain == 3 || domain == 4) {
            if (!name.matches("[a-z_][a-z0-9_.]*:[a-z_][a-z0-9_]*")) throw new IOException("Invalid namespaced symbol");
            int colon = name.indexOf(':');
            if (domain == 4) return "fn." + name.substring(colon + 1);
            if (name.startsWith("global:")) return name.substring(7);
            if (name.startsWith("ysm.context:")) return "context." + name.substring(12);
            return name.replace(':', '.');
        }
        throw new IOException("Unknown program symbol domain");
    }

    private String identifier() throws IOException {
        return checkedIdentifier(text(128));
    }

    private static String checkedIdentifier(String text) throws IOException {
        if (!text.matches("[a-z_][a-z0-9_]{0,127}")) throw new IOException("Invalid program identifier");
        return text;
    }

    private int count(int maximum) throws IOException {
        long count = MixelMessage.varint(input);
        if (count < 0 || count > maximum || count > input.remaining())
            throw new IOException("Portable program count limit");
        return (int) count;
    }

    private int next() throws IOException {
        require(1);
        return input.get() & 255;
    }

    private boolean bool() throws IOException {
        int value = next();
        if (value > 1) throw new IOException("Invalid program boolean");
        return value != 0;
    }

    private String text(int maximum) throws IOException {
        int count = count(maximum);
        byte[] bytes = new byte[count];
        input.get(bytes);
        return MixelMessage.utf8(bytes);
    }

    private void require(int count) throws IOException {
        if (input.remaining() < count) throw new IOException("Truncated portable program");
    }
}
