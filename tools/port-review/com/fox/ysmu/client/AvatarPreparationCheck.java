package com.fox.ysmu.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelMetadataRegistry.Author;
import com.fox.ysmu.client.ClientModelMetadataRegistry.PresentationSource;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.mxc.MxcPresentation;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawImage;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawMetadata;

import software.bernie.geckolib3.geo.raw.pojo.ExtraInfo;

/** Drive the same pending jobs as the author page without creating a graphics context. */
public final class AvatarPreparationCheck {

    private static final ResourceLocation MODEL = new ResourceLocation("ysmu", "avatar-fixture");

    private AvatarPreparationCheck() {}

    public static CompletableFuture<RawImage> pending(ResourceLocation model, Author author) {
        var source = new Source(model, author.avatarIndex());
        source.reply = new CompletableFuture<>();
        source.draw(author);
        if (source.requests != 1) throw new AssertionError("page must have acquired a detached avatar");
        return source.reply;
    }

    public static void verify() {
        var raw = new RawMetadata.Author();
        raw.name = "First";
        raw.avatarImage = new RawImage();
        raw.avatarImage.format = -1;
        raw.avatarImage.width = 1;
        raw.avatarImage.height = 1;
        raw.avatarImage.data = new byte[] { 1, 2, 3, 4 };
        try {
            inline(raw);
            remote(raw.avatarImage);
            catalogReplacement(raw.avatarImage);
            metadataReplacement(raw.avatarImage);
            absent();
        } finally {
            ClientModelMetadataRegistry.clear();
        }
    }

    private static void inline(RawMetadata.Author raw) {
        var source = new Source(-1);
        var jobs = source.jobs;
        source.draw(new Author("Flat", "", "", Map.of()));
        ClientModelMetadataRegistry.acceptStructuredAuthors(MODEL, List.of(raw));
        var author = ClientModelMetadataRegistry.get(MODEL).authors.get(0);
        for (int i = 0; i < 3; i++) {
            if (source.draw(author) != null) {
                throw new AssertionError("pending avatar cannot be displayed");
            }
        }
        if (jobs.size() != 1) throw new AssertionError("one decode per visible author");
        ClientModelMetadataRegistry.releaseAvatar(author);
        ClientModelMetadataRegistry.releaseAvatar(author);
        source.draw(author);
        if (jobs.size() != 2) throw new AssertionError("a cancelled page may request the avatar again");
        ClientModelMetadataRegistry.acceptStructuredAuthors(MODEL, List.of(raw));
        jobs.forEach(Runnable::run);
        source.draw(author);
        if (jobs.size() != 2 || author.avatar != null) throw new AssertionError("replaced author cannot publish or retry");
        var replacement = ClientModelMetadataRegistry.get(MODEL).authors.get(0);
        source.draw(replacement);
        if (jobs.size() != 3) throw new AssertionError("replacement owns a fresh request");
        ClientModelMetadataRegistry.clear();
        jobs.get(2).run();
        source.draw(replacement);
        if (jobs.size() != 3 || replacement.avatar != null) throw new AssertionError("disconnect retires the request");
        jobs.clear();
        ClientModelMetadataRegistry.acceptStructuredAuthors(MODEL, List.of(raw));
        var current = ClientModelMetadataRegistry.get(MODEL).authors.get(0);
        source.draw(current);
        jobs.get(0).run();
        if (current.avatar != null) throw new AssertionError("the worker cannot publish a prepared image");
        var texture = source.draw(current);
        if (texture == null || texture != current.avatar) throw new AssertionError("owner publishes the raw RGBA avatar");
        ClientModelMetadataRegistry.releaseAvatar(current);
        if (current.avatar != null) throw new AssertionError("page close releases the avatar");
        if (!texture.equals(source.draw(current)) || jobs.size() != 1) {
            throw new AssertionError("returning before expiry reuses the resident avatar without decoding it again");
        }
        ClientModelMetadataRegistry.clear();
    }

    private static Author detached() {
        var raw = new RawMetadata.Author();
        raw.name = "Remote";
        ClientModelMetadataRegistry.acceptStructuredAuthors(MODEL, List.of(new RawMetadata.Author(), raw));
        return ClientModelMetadataRegistry.get(MODEL).authors.get(0);
    }

    private static void remote(RawImage image) {
        var source = new Source(1);
        var author = detached();
        var pending = source.reply = new CompletableFuture<>();
        if (source.draw(author) != null || source.draw(author) != null || source.requests != 1 || !source.jobs.isEmpty()) {
            throw new AssertionError("one visible request, no decode until the source arrives");
        }
        ClientModelMetadataRegistry.releaseAvatar(author);
        if (!pending.isCancelled() || pending.complete(image)) throw new AssertionError("closing cancels the source");
        var old = source.reply = new CompletableFuture<>();
        source.draw(author);
        var replacement = detached();
        if (!old.isCancelled() || source.draw(author) != null || source.requests != 2) {
            throw new AssertionError("a replacement retires the old request even for the same index and name");
        }
        source.reply = new CompletableFuture<>();
        source.draw(replacement);
        source.reply.complete(image);
        if (!source.jobs.isEmpty()) throw new AssertionError("the transport callback cannot publish or decode");
        source.draw(replacement);
        source.draw(replacement);
        if (source.requests != 3 || source.jobs.size() != 1) throw new AssertionError("one decode after arrival");
        source.jobs.remove(0).run();
        var current = detached();
        if (source.draw(replacement) != null || current.avatar != null) {
            throw new AssertionError("retired pixels cannot appear on the next author");
        }
        source.reply = CompletableFuture.completedFuture(image);
        source.draw(current);
        source.jobs.remove(0).run();
        var id = source.draw(current);
        if (id == null || !id.equals(source.draw(current))) throw new AssertionError("publish remote pixels once");
        ClientModelMetadataRegistry.releaseAvatar(current);
        if (!id.equals(source.draw(current)) || source.requests != 4 || !source.jobs.isEmpty()) {
            throw new AssertionError("a retained remote avatar needs no second transfer");
        }
        ClientModelMetadataRegistry.clear();
    }

    private static void catalogReplacement(RawImage image) {
        var source = new Source(1);
        var author = detached();
        var pending = source.reply = new CompletableFuture<>();
        source.draw(author);
        source.owner = new Object();
        source.reply = CompletableFuture.completedFuture(image);
        source.draw(author);
        if (!pending.isCancelled() || source.requests != 2) throw new AssertionError("catalog change cancels transport");
        source.jobs.remove(0).run();
        var first = source.draw(author);
        if (first == null) throw new AssertionError("new catalog member publishes");
        source.owner = null;
        if (source.draw(author) != null || author.avatar != null || source.requests != 2) {
            throw new AssertionError("lost catalog ownership retires the displayed image");
        }
        source.owner = new Object();
        if (source.draw(author) != null || source.requests != 3 || source.jobs.size() != 1) {
            throw new AssertionError("an old resident cannot be reused for a different catalog member");
        }
        ClientModelMetadataRegistry.clear();
    }

    private static void register(String signature, ExtraInfo info, Map<String, Map<String, String>> languages) {
        var declarations = WheelDeclarations.from(null, null, info);
        var data = new ModelData(MODEL.getResourcePath(), Type.FOLDER, Map.of(), Map.of("skin.png", new byte[0]),
            Map.of(), Map.of(), declarations, Map.of(), Map.of(), null, false, languages);
        ClientModelManager.registerAll(data, signature, false, false);
    }

    private static void metadataReplacement(RawImage image) {
        var initial = new ExtraInfo();
        initial.setName("Original");
        initial.setTips("First");
        initial.setLicense("Original license");
        var languages = Map.of("en_us", Map.of("metadata.name", "Translated", "metadata.authors.1.name", "Alice"));
        register("o:avatar-original", initial, languages);
        var source = new Source(1);
        var author = detached();
        var pending = source.reply = new CompletableFuture<>();
        source.draw(author);
        var metadata = ClientModelMetadataRegistry.get(MODEL);
        int revision = metadata.revision();
        register("o:avatar-original", initial, languages);
        if (ClientModelMetadataRegistry.get(MODEL) != metadata || revision != metadata.revision() || pending.isDone()) {
            throw new AssertionError("an identical member keeps its author page and request");
        }
        var geometry = new ExtraInfo();
        geometry.setTips("Geometry");
        geometry.setLicense("");
        geometry.setAuthors(new String[] { "Flat" });
        ClientModelMetadataRegistry.acceptExtraInfo(MODEL, geometry);
        if (!metadata.tips.equals("Geometry") || !metadata.license.equals("Original license")
            || !metadata.name.equals("Original") || !metadata.matchesSearch("en_us", "@alice")
            || metadata.authors.get(0) != author || pending.isDone()) {
            throw new AssertionError("late geometry supplements the current member without retiring richer metadata");
        }
        register("o:avatar-flat", geometry, Map.of());
        ClientModelMetadataRegistry.acceptStructuredAuthors(MODEL, List.of());
        ClientModelMetadataRegistry.acceptStructuredAuthors(MODEL, List.of(new RawMetadata.Author()));
        var flat = ClientModelMetadataRegistry.get(MODEL);
        if (!pending.isCancelled() || pending.complete(image) || source.draw(author) != null || source.requests != 1
            || !source.jobs.isEmpty() || !flat.languageFiles.isEmpty() || !flat.name.isEmpty() || !flat.license.isEmpty()
            || !flat.tips.equals("Geometry") || flat.authors.size() != 1 || !flat.authors.get(0).name.equals("Flat")
            || flat.authors.get(0).avatarIndex() != -1 || flat.matchesSearch("en_us", "@alice")
            || !"leaf".equals(ClientModelMetadataRegistry.displayName(MODEL, "en_us", "leaf"))) {
            throw new AssertionError("replacement keeps only its own flat metadata and cancels the previous avatar");
        }
        int version = ClientModelMetadataRegistry.version();
        register("o:avatar-empty", null, Map.of());
        if (ClientModelMetadataRegistry.get(MODEL) != null || version == ClientModelMetadataRegistry.version()) {
            throw new AssertionError("a member without metadata invalidates the open page");
        }
    }

    private static void absent() {
        var source = new Source(1);
        var author = detached();
        for (int step = 0; step < 3; step++) {
            // Unsupported channel, missing declaration and failed acquisition.
            if (step == 1) source.reply = CompletableFuture.completedFuture(null);
            if (step == 2) source.reply = CompletableFuture.failedFuture(new IllegalStateException("test failure"));
            if (source.draw(author) != null || source.draw(author) != null || source.requests != step + 1
                || !source.jobs.isEmpty()) throw new AssertionError("missing images do not retry or decode");
            ClientModelMetadataRegistry.releaseAvatar(author);
        }
        source.reply = new CompletableFuture<>();
        source.draw(author);
        ClientModelMetadataRegistry.clear();
        if (!source.reply.isCancelled()) throw new AssertionError("disconnect cancels detached avatar transport");
    }

    private static final class Source implements PresentationSource {

        final int index;
        final List<Runnable> jobs = new ArrayList<>();
        Object owner = new Object();
        CompletableFuture<RawImage> reply;
        int requests;

        private final ResourceLocation expectedModel;

        Source(int index) {
            this(MODEL, index);
        }

        Source(ResourceLocation expectedModel, int index) {
            this.expectedModel = expectedModel;
            this.index = index;
        }

        @Override
        public CompletableFuture<RawImage> request(ResourceLocation model, MxcPresentation.Kind kind, int requestedIndex) {
            if (index < 0 || !expectedModel.equals(model) || kind != MxcPresentation.Kind.AUTHOR_AVATAR || requestedIndex != index) {
                throw new AssertionError("unexpected author request " + model + "/" + kind + "/" + requestedIndex);
            }
            requests++;
            return reply;
        }

        ResourceLocation draw(Author author) {
            return ClientModelMetadataRegistry.ensureAvatar(author, owner, this, jobs::add);
        }
    }
}
