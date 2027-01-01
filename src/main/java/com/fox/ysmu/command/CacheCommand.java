package com.fox.ysmu.command;

import java.nio.file.FileSystemException;
import java.util.ArrayDeque;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;

import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.util.ChatComponentTranslation;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.storage.CacheMaintenance;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.ysmu;

/**
 * Upstream command/sub/CacheCommand.java:21-108 and client/command/sub/ClientCacheCommand.java:16-31.
 * Each host ticks its own feedback queue. Retiring a sender only drops feedback for a submitted storage job.
 */
public final class CacheCommand implements AutoCloseable {

    public static final CacheCommand CLIENT = new CacheCommand("ysmclient");
    public static final CacheCommand SERVER = new CacheCommand("ysm");

    private record Pending(ICommandSender sender, BooleanSupplier current, String region,
        CompletableFuture<Void> result) {}

    private final String root;
    private final ArrayDeque<Pending> pending = new ArrayDeque<>();

    private CacheCommand(String root) {
        this.root = root;
    }

    public static String[] suggestions(String[] args) {
        if (args.length == 2) return new String[] { "prune-next" };
        if (args.length == 3 && "prune-next".equalsIgnoreCase(args[1])) return new String[] { "all" };
        return new String[0];
    }

    public void execute(ICommandSender sender, String[] args, BooleanSupplier current) {
        if (args.length == 1) {
            sender.addChatMessage(new ChatComponentTranslation("commands.ysm.cache.help", root));
            return;
        }
        if (args.length < 2 || args.length > 3
            || !"prune-next".equalsIgnoreCase(args[1])
            || args.length == 3 && !"all".equalsIgnoreCase(args[2]))
            throw new WrongUsageException("commands.ysm.cache.help", root);
        try (var binding = StorageTrace.use(this == CLIENT ? ResourceTrace.client() : ResourceTrace.server())) {
            schedule(sender, current, false, false);
            if (GlobalCache.enabled()) schedule(sender, current, true, args.length == 3);
            else if (current.getAsBoolean())
                sender.addChatMessage(new ChatComponentTranslation("commands.ysm.cache.global_disabled"));
        }
    }

    private void schedule(ICommandSender sender, BooleanSupplier current, boolean global, boolean all) {
        String region = global ? "commands.ysm.cache.global" : "commands.ysm.cache.local";
        try {
            var result = global ? GlobalCache.pruneNext(all) : CacheMaintenance.pruneNext(false);
            pending.addLast(new Pending(sender, current, region, result));
        } catch (RuntimeException failure) {
            if (current.getAsBoolean()) reportFailure(sender, region, failure);
        }
    }

    public void tick() {
        for (int remaining = pending.size(); remaining > 0; remaining--) {
            var command = pending.removeFirst();
            if (!command.current()
                .getAsBoolean()) continue;
            if (!command.result()
                .isDone()) {
                pending.addLast(command);
                continue;
            }
            try {
                command.result()
                    .join();
                command.sender()
                    .addChatMessage(
                        new ChatComponentTranslation(
                            "commands.ysm.cache.scheduled",
                            new ChatComponentTranslation(command.region())));
            } catch (CompletionException | CancellationException failure) {
                reportFailure(command.sender(), command.region(), failure);
            }
        }
    }

    private static void reportFailure(ICommandSender sender, String region, Throwable failure) {
        ysmu.LOG.warn("Cache prune-next reset failed", failure);
        String key = "commands.ysm.cache.invalid";
        // PublicFailure.java:10-23 never exposes a host path or exception message in chat.
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof FileSystemException || cause instanceof SecurityException) {
                key = "commands.ysm.cache.inaccessible";
                break;
            }
            if (cause.getCause() == cause) break;
        }
        sender.addChatMessage(
            new ChatComponentTranslation(
                "commands.ysm.cache.failure",
                new ChatComponentTranslation(region),
                new ChatComponentTranslation(key)));
    }

    @Override
    public void close() {
        pending.clear();
    }
}
