package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile.Key;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/** Rebuild the contract independently from the packaged raw files and exercise strict index validation. */
public final class DefaultAnimationIndexCheck {

    private DefaultAnimationIndexCheck() {}

    public static void run() throws IOException {
        // Match ScanBenchmark. Forge has already initialized the logger before loading this index.
        Objects.requireNonNull(ysmu.LOG);
        long start = System.nanoTime();
        var index = DefaultAnimationProfile.builtin();
        long load = System.nanoTime() - start;
        String generated;
        try (var stream = Objects.requireNonNull(DefaultAnimationProfile.class.getResourceAsStream(
            DefaultAnimationProfile.INDEX), "missing generated animation index")) {
            generated = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        start = System.nanoTime();
        var rebuilt = DefaultAnimationProfile.materialize();
        long materialize = System.nanoTime() - start;
        if (!generated.equals(write(rebuilt)) || !generated.equals(write(index))
            || !rebuilt.summary().equals(index.summary())) {
            throw new AssertionError("generated index, live contract and builtin clips must agree");
        }
        checkHistory();
        // Compare both parsers in the same warmed VM without charging the first read for logging.
        int samples = 5;
        long[] reads = new long[samples];
        long[] rebuilds = new long[samples];
        for (int i = 0; i < samples; i++) {
            start = System.nanoTime();
            DefaultAnimationProfile read;
            try (var stream = DefaultAnimationProfile.class.getResourceAsStream(DefaultAnimationProfile.INDEX);
                var input = new InputStreamReader(Objects.requireNonNull(stream), StandardCharsets.UTF_8)) {
                read = DefaultAnimationProfile.readIndex(input);
            }
            reads[i] = System.nanoTime() - start;
            start = System.nanoTime();
            var dynamic = DefaultAnimationProfile.materialize();
            rebuilds[i] = System.nanoTime() - start;
            if (!read.summary().equals(dynamic.summary()) || !read.profileHash().equals(dynamic.profileHash()))
                throw new AssertionError("warmed default animation inputs must agree");
        }
        Arrays.sort(reads);
        Arrays.sort(rebuilds);
        System.out.println("DEFAULT_ANIMATION_INDEX_RESULT clips=" + index.summary().getInt(0)
            + " bytes=" + index.summary().remaining() + " loadNanos=" + load + " rebuildNanos=" + materialize
            + " samples=" + samples + " medianParseNanos=" + reads[samples / 2]
            + " medianRebuildNanos=" + rebuilds[samples / 2]);
    }

    private static void checkHistory() throws IOException {
        var first = new Key("player/main", "first");
        var last = new Key("player/main", "last");
        byte[] current = { 1 };
        byte[] historical = { 2 };
        var hex = HexFormat.of();
        String now = hex.formatHex(MxcContainerWriter.hash(current));
        String old = hex.formatHex(MxcContainerWriter.hash(historical));
        var clips = Map.of(first, now, last, now);
        var history = json("""
            {"animations":[{"domain":"player/main","name":"first","payloadHashes":["%s"]}]}
            """.formatted(old));
        String canonical = write(new DefaultAnimationProfile(clips, history));
        var indexed = DefaultAnimationProfile.readIndex(new StringReader(canonical));
        var noHistory = new DefaultAnimationProfile(clips, json("{\"animations\":[]}"));
        if (!indexed.accepts(first.domain(), first.name(), historical) || indexed.isCurrent(first, historical)
            || !indexed.isCurrent(first, current) || !indexed.summary().equals(noHistory.summary())
            || indexed.profileHash().equals(noHistory.profileHash())) {
            throw new AssertionError("historical hashes belong only to the deduplication profile");
        }
        reject(canonical, root -> root.addProperty("formatVersion", "1"));
        reject(canonical, root -> root.addProperty("formatVersion", 2));
        reject(canonical, root -> root.addProperty("extra", "text"));
        reject(canonical, root -> root.addProperty("dedupProfileHash", now));
        reject(canonical, root -> first(root).addProperty("extra", false));
        reject(canonical, root -> first(root).addProperty("name", ""));
        reject(canonical, root -> first(root).addProperty("currentPayloadHash", "0".repeat(64)));
        reject(canonical, root -> first(root).add("acceptedPayloadHashes", new JsonArray()));
        reject(canonical, root -> first(root).getAsJsonArray("acceptedPayloadHashes").add(new JsonPrimitive(now)));
        reject(canonical, root -> first(root).add("acceptedPayloadHashes",
            reverse(first(root).getAsJsonArray("acceptedPayloadHashes"))));
        reject(canonical, root -> root.add("defaultAnimations", reverse(root.getAsJsonArray("defaultAnimations"))));
        reject(canonical, root -> root.getAsJsonArray("defaultAnimations").add(first(root)));
    }

    private static JsonArray reverse(JsonArray pair) {
        var reversed = new JsonArray();
        reversed.add(pair.get(1));
        reversed.add(pair.get(0));
        return reversed;
    }

    private static JsonObject first(JsonObject root) {
        return root.getAsJsonArray("defaultAnimations").get(0).getAsJsonObject();
    }

    private static JsonObject json(String value) {
        return new JsonParser().parse(value).getAsJsonObject();
    }

    private static String write(DefaultAnimationProfile profile) throws IOException {
        var result = new StringWriter();
        profile.writeIndex(result);
        return result.toString();
    }

    private static void reject(String canonical, Consumer<JsonObject> change) {
        var root = json(canonical);
        change.accept(root);
        try {
            DefaultAnimationProfile.readIndex(new StringReader(root.toString()));
            throw new AssertionError("accepted malformed animation index " + root);
        } catch (IOException expected) {}
    }
}
