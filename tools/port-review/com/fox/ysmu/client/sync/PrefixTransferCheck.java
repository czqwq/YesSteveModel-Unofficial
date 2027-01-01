package com.fox.ysmu.client.sync;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;

import com.fox.ysmu.client.sync.ClientMxcTransfers.PrefixReceiver;
import com.fox.ysmu.client.sync.ClientMxcTransfers.Transport;
import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.network.message.MxcAssetPacket;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;
import com.fox.ysmu.network.message.MxcAssetPacket.Page;
import com.fox.ysmu.network.message.MxcAssetPacket.Part;
import com.fox.ysmu.network.message.MxcAssetPacket.Prefix;

/** ClientMetadataActionContractTest.java:26-116. Control worker delivery independently of network order. */
public final class PrefixTransferCheck {

    private final ArrayDeque<Page> sent = new ArrayDeque<>();
    private final ArrayDeque<Long> cancelled = new ArrayDeque<>();
    private final ArrayDeque<Runnable> jobs = new ArrayDeque<>();
    private final ClientMxcTransfers owner = new ClientMxcTransfers(null, 0, null,
        new Transport(this::request, this::cancel));
    private boolean current = true;
    private boolean loopback;
    private int checks;

    public static void run() throws Exception {
        var fixture = new PrefixTransferCheck();
        try {
            fixture.pages();
            fixture.failures();
            fixture.retirement();
            fixture.disconnect();
            fixture.check(fixture.sent.isEmpty() && fixture.jobs.isEmpty() && fixture.cancelled.isEmpty(),
                "all requests and deliveries accounted for");
            System.out.println("PREFIX_TRANSFER_RESULT pass=" + fixture.checks + " fail=0");
        } finally {
            fixture.owner.close();
        }
    }

    private void request(Page page) {
        check(!Thread.holdsLock(owner), "request callback outside transfer lock");
        if (loopback) deliver(page);
        else sent.add(page);
    }

    private void cancel(long id) {
        check(!Thread.holdsLock(owner), "cancellation callback outside transfer lock");
        cancelled.add(id);
    }

    private CompletableFuture<Void> fetch(List<Prefix> action, PrefixReceiver receiver) {
        return owner.fetchPrefixes(action, () -> {
            check(!Thread.holdsLock(owner), "generation callback outside transfer lock");
            return current;
        }, jobs::add, receiver);
    }

    private static Prefix member(int n) {
        String hex = Integer.toHexString(n);
        var key = new PreviewKey("catalog/" + hex, "o:1:" + hex);
        return new Prefix(key, new Identity("Author/Model" + hex, "0".repeat(64 - hex.length()) + hex, 2 + n % 7));
    }

    private static byte[] data(Prefix member) {
        var bytes = new byte[member.identity().prefixLength()];
        Arrays.fill(bytes, (byte) member.key().model().hashCode());
        return bytes;
    }

    private void deliver(Page page) {
        for (int i = page.prefixes().size() - 1; i >= 0; i--) {
            byte[] bytes = data(page.prefixes().get(i));
            var tail = new Part(page.id(), i, 1, true, Arrays.copyOfRange(bytes, 1, bytes.length));
            owner.accept(tail);
            owner.accept(tail);
            check(jobs.isEmpty(), "holes and duplicate terminal ranges cannot schedule a partial page");
            owner.accept(new Part(page.id(), i, 0, false, Arrays.copyOf(bytes, 1)));
        }
    }

    private void pages() {
        var ordered = new ArrayList<Prefix>();
        for (int i = 0; i < 2 * MxcAssetPacket.MAX_MEMBERS + 3; i++) ordered.add(member(i));
        var input = new ArrayList<>(ordered);
        Collections.reverse(input);
        var received = new ArrayList<Prefix>();
        var pending = fetch(input, (member, bytes) -> {
            check(!Thread.holdsLock(owner) && sent.isEmpty(), "receiver precedes next request outside lock");
            check(Arrays.equals(bytes, data(member)), "exact member bytes");
            received.add(member);
        });
        input.clear();
        long previous = 0;
        int pages = 0;
        while (!pending.isDone()) {
            var page = sent.remove();
            check(page.id() == previous + 1 && page.chunks().isEmpty() && sent.isEmpty(), "one live child");
            previous = page.id();
            if (pages++ == 0) {
                var other = fetch(List.of(member(700)), (prefix, bytes) -> unexpected());
                var child = sent.remove();
                check(child.id() == previous + 1 && other.cancel(false) && cancelled.remove() == child.id(),
                    "concurrent action allocates the next live id");
                previous = child.id();
            }
            int before = received.size();
            deliver(page);
            owner.accept(Part.failure(page.id()));
            check(received.size() == before && jobs.size() == 1 && sent.isEmpty(), "whole page waits for worker");
            jobs.remove().run();
            check(received.size() == before + page.prefixes().size(), "worker delivers each slot once");
        }
        pending.join();
        check(pages >= 3 && received.equals(ordered), "out-of-order pages delivered in container order");

        received.clear();
        CompletableFuture<Void> partial;
        try (var binding = StorageTrace.batch(ResourceTrace.client())) {
            var origin = StorageTrace.capture();
            partial = fetch(ordered, (prefix, bytes) -> {
                if (StorageTrace.capture() != origin) throw new IOException("lost catalog trace");
                received.add(prefix);
            });
        }
        var first = sent.remove();
        deliver(first);
        jobs.remove().run();
        owner.accept(Part.failure(sent.remove().id()));
        failed(partial, IOException.class);
        check(received.equals(first.prefixes()) && sent.isEmpty(), "later rejection preserves completed page only");

        loopback = true;
        try {
            received.clear();
            var direct = owner.fetchPrefixes(ordered, () -> true, Runnable::run, (prefix, bytes) -> {
                check(!Thread.holdsLock(owner), "synchronous loopback receiver outside lock");
                received.add(prefix);
            });
            check(direct.isDone() && received.equals(ordered), "inline transport and executor drain all pages");
            direct.join();
        } finally {
            loopback = false;
        }
    }

    private void failures() {
        var one = member(1);
        PrefixReceiver never = (prefix, bytes) -> unexpected();
        failed(fetch(List.of(), never), IllegalArgumentException.class);
        failed(fetch(List.of(one, one), never), IllegalArgumentException.class);
        failed(fetch(Collections.nCopies(MxcAssetPacket.MAX_METADATA_MEMBERS + 1, one), never),
            IllegalArgumentException.class);
        check(sent.isEmpty(), "invalid action rejected before dispatch");

        var conflict = fetch(List.of(one, member(2)), never);
        var page = sent.remove();
        owner.accept(new Part(page.id(), 0, 0, true, data(one)));
        var changed = data(one);
        changed[0]++;
        owner.accept(new Part(page.id(), 0, 0, true, changed));
        owner.accept(Part.failure(page.id()));
        failed(conflict, IOException.class);
        check(jobs.isEmpty() && cancelled.remove() == page.id(), "conflicting completed member cancels page once");

        var stray = fetch(List.of(one), never);
        var single = sent.remove();
        owner.accept(new Part(single.id(), 1, 0, true, data(one)));
        failed(stray, IOException.class);
        check(cancelled.remove() == single.id(), "unknown slot rejected");

        var stalled = fetch(List.of(one), never);
        var idle = sent.remove();
        owner.expire(Long.MAX_VALUE, 1000);
        check(!stalled.isDone(), "first byte can wait behind other actions");
        owner.accept(new Part(idle.id(), 0, 0, false, new byte[1]));
        owner.expire(Long.MAX_VALUE, 1000);
        failed(stalled, IOException.class);
        check(cancelled.remove() == idle.id(), "partial page shares the idle timeout");

        var refused = fetch(List.of(one), never);
        owner.accept(Part.failure(sent.remove().id()));
        failed(refused, IOException.class);
        check(cancelled.isEmpty(), "remote rejection needs no cancellation");

        var busy = owner.fetchPrefixes(List.of(one), () -> true, task -> {
            throw new RejectedExecutionException("injected full worker queue");
        }, never);
        deliver(sent.remove());
        failed(busy, RejectedExecutionException.class);
        var rejected = fetch(List.of(one, member(2)), (prefix, bytes) -> {
            throw new IOException("injected receiver failure");
        });
        deliver(sent.remove());
        jobs.remove().run();
        failed(rejected, IOException.class);
    }

    private void retirement() {
        var action = List.of(member(1), member(2));
        PrefixReceiver never = (prefix, bytes) -> unexpected();
        var abandoned = fetch(action, never);
        var page = sent.remove();
        abandoned.cancel(false);
        abandoned.cancel(false);
        check(abandoned.isCancelled() && cancelled.remove() == page.id() && cancelled.isEmpty(), "cancel once");
        var replacement = fetch(action, never);
        deliver(page);
        check(!replacement.isDone() && jobs.isEmpty(), "retired fragments cannot complete a replacement");
        deliver(sent.remove());
        replacement.cancel(false);
        jobs.remove().run();
        check(replacement.isCancelled() && cancelled.isEmpty(), "no receiver or wire cancel after assembly");

        var calls = new ArrayList<Prefix>();
        var stale = fetch(action, (prefix, bytes) -> {
            calls.add(prefix);
            current = false;
        });
        deliver(sent.remove());
        jobs.remove().run();
        check(stale.isCancelled() && calls.equals(List.of(member(1))), "generation checked between callbacks");
        check(fetch(action, never).isCancelled() && sent.isEmpty(), "retired generation rejects a new action");
        current = true;
    }

    private void disconnect() {
        var action = List.of(member(3));
        PrefixReceiver never = (prefix, bytes) -> unexpected();
        var queued = fetch(action, never);
        deliver(sent.remove());
        var active = fetch(action, never);
        long id = sent.remove().id();
        owner.close();
        owner.close();
        check(active.isCancelled() && queued.isCancelled(), "disconnect retires live and worker-queued actions");
        check(cancelled.remove() == id && cancelled.isEmpty(), "only in-flight page cancelled");
        jobs.remove().run();
        check(fetch(action, never).isCompletedExceptionally() && sent.isEmpty(), "closed channel stays sealed");
    }

    private void failed(CompletableFuture<Void> action, Class<? extends Throwable> expected) {
        check(action.isCompletedExceptionally(), "future failed");
        try {
            action.join();
            throw new AssertionError("unexpected transfer success");
        } catch (CompletionException failure) {
            check(expected.isInstance(failure.getCause()), "expected " + expected.getSimpleName() + " got " + failure);
        }
    }

    private static void unexpected() {
        throw new AssertionError("unexpected prefix delivery");
    }

    private void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
    }
}
