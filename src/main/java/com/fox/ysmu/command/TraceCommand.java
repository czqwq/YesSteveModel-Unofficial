package com.fox.ysmu.command;

import java.util.Locale;
import java.util.StringJoiner;
import java.util.function.Supplier;

import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.util.ChatComponentText;

import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.diagnostics.TraceScope;

/** TraceCommand.java:20-78. Shared syntax, separate logical endpoints. */
public final class TraceCommand {

    private TraceCommand() {}

    private static final String[] CLIENT = { "network", "storage", "resource", "entity", "animation", "gui" };
    private static final String[] SERVER = { "network", "storage", "resource", "entity" };

    static String[] suggestions(boolean client, int position) {
        if (position == 2) return client ? CLIENT : SERVER;
        if (position == 3) return new String[] { "true", "false" };
        return new String[0];
    }

    static boolean bool(String arg) {
        if (arg.equals("true")) return true;
        if (arg.equals("false")) return false;
        throw new WrongUsageException("commands.generic.boolean.invalid", arg);
    }

    static void run(ICommandSender sender, String[] args, TraceScope scope, Supplier<String> panel) {
        boolean client = panel != null;
        var values = new StringJoiner(", ");
        if (scope == null || args.length > 3) throw new WrongUsageException("commands.ysmu.trace.usage");
        for (String name : client ? CLIENT : SERVER) {
            if (args.length > 1 && !name.equals(args[1])) continue;
            var category = TraceCategory.valueOf(name.toUpperCase(Locale.ROOT));
            if (args.length == 3) scope.set(category, bool(args[2]));
            String value = name + "=" + scope.setting(category);
            if (category == TraceCategory.ANIMATION) {
                value += " (effective=" + switch (scope.animationRange()) {
                    case OFF -> "off";
                    case TARGET -> "target " + panel.get();
                    case GLOBAL -> "global";
                } + ")";
            }
            values.add(value);
        }
        if (values.length() == 0) throw new WrongUsageException("commands.ysmu.trace.usage");
        sender.addChatMessage(new ChatComponentText("YSM " + (client ? "client" : "server") + " trace: " + values));
    }
}
