package com.fox.ysmu.command;

/**
 * ModelSelectorArgument.java:15-30 and RoamingCommand.java:16-21 at 9f11443.
 * Forge 1.7 already split on literal spaces, including spaces inside quoted names.
 */
public final class ModelSelectorArgument {

    private ModelSelectorArgument() {}

    public record Parsed(String value, int next) {}

    /** Read one selector. The next index is available for commands with a following texture argument. */
    public static Parsed parse(String[] args, int from) {
        return parse(args, from, false);
    }

    /** MolangCommand.java:49-62 and ExportCommand.java:36-51 both use Brigadier string arguments. */
    public static Parsed stringArgument(String[] args, int from) {
        return parse(args, from, true);
    }

    static String exportPattern(String[] args) {
        if (args.length == 1) return null;
        var pattern = stringArgument(args, 1);
        if (pattern.next() != args.length) throw new IllegalArgumentException("Expected a single pattern");
        return pattern.value();
    }

    private static Parsed parse(String[] args, int from, boolean singleQuotes) {
        if (from < 0 || from >= args.length || args[from].isEmpty())
            throw new IllegalArgumentException("Expected selector");
        String first = args[from];
        char delimiter = first.charAt(0);
        if (delimiter != '"' && !(singleQuotes && delimiter == '\'')) {
            for (int i = 0; i < first.length(); i++) {
                if (Character.isWhitespace(first.charAt(i)))
                    throw new IllegalArgumentException("Unexpected whitespace");
            }
            return new Parsed(first, from + 1);
        }
        StringBuilder value = new StringBuilder();
        for (int index = from; index < args.length; index++) {
            if (index != from) value.append(' ');
            String token = args[index];
            for (int i = index == from ? 1 : 0; i < token.length(); i++) {
                char next = token.charAt(i);
                if (next == delimiter) {
                    if (i + 1 != token.length()) throw new IllegalArgumentException("Expected argument separator");
                    return new Parsed(value.toString(), index + 1);
                }
                if (next == '\\') {
                    if (++i == token.length() || (token.charAt(i) != '\\' && token.charAt(i) != delimiter))
                        throw new IllegalArgumentException("Invalid selector escape");
                    next = token.charAt(i);
                }
                value.append(next);
            }
        }
        throw new IllegalArgumentException("Unclosed selector");
    }

    public static String quote(String value) {
        return value.indexOf(' ') >= 0 ? '"' + value.replace("\\", "\\\\")
            .replace("\"", "\\\"") + '"' : value;
    }
}
