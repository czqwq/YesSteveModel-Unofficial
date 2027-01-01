package com.fox.ysmu.client.sync;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import javax.imageio.ImageIO;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientModelMetadataRegistry;
import com.fox.ysmu.client.ClientPerfTimeline;
import com.fox.ysmu.client.ModelTargetRetention;
import com.fox.ysmu.client.animation.molang.ProjectileQueries;
import com.fox.ysmu.client.gui.ModelConfigRegistry;
import com.fox.ysmu.client.roaming.ClientRoamingKeys;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.format.ModelIndexCache;
import com.fox.ysmu.model.format.MxcCatalogSource;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcManagedCompiler;
import com.fox.ysmu.model.resource.mxc.MxcModelExporter;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import com.fox.ysmu.model.resource.mxc.MxcPresentation;
import com.fox.ysmu.model.resource.mxc.MxcPresentation.Kind;
import com.fox.ysmu.model.resource.mxc.RemoteModelStore;
import com.fox.ysmu.model.resource.mxc.RenderTargetChunkPlan;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawImage;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawMetadata.Author;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawTexture;
import com.fox.ysmu.model.roaming.ModelRoamingKey;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.network.message.C2SCompleteFeedback17;
import com.fox.ysmu.network.message.CatalogAddressCodec;
import com.fox.ysmu.network.message.MxcAssetPacket;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;
import com.fox.ysmu.network.message.MxcAssetPacket.Page;
import com.fox.ysmu.network.message.MxcAssetPacket.Part;
import com.fox.ysmu.network.message.PresentationPacket;
import com.fox.ysmu.network.message.PresentationPacket.Icon;
import com.fox.ysmu.network.sync.OpenYsmAssetChannel;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YSMClientCache;
import rip.ysm.security.YsmCrypt;

/**
 * ClientAssetTransfer.java:148-184,366-390,512-546,714-735 and RemoteModelContent.java:109-148,182-203.
 * Run the 1.7 handshake, direct and managed MXC demand, publication and cache reopen without Minecraft or GL.
 * Only the transport and the client-thread dispatcher are substituted.
 */
public final class ClientMxcTransfersCheck {

    private static final String NAME = "direct_mxc";
    private static final ResourceLocation MODEL = new ResourceLocation(ysmu.MODID, NAME);
    private static final CatalogLocation ADDRESS = CatalogLocation.parse("local:Direct.mxc");
    private static final long FOLDER = System.nanoTime();
    private static final OpenYsmSyncInfo INFO = new OpenYsmSyncInfo(NAME, "", FOLDER, -0x1234L, 32, false);
    private static final PreviewKey KEY = PreviewKey.of(NAME, null, INFO);
    private static final byte[] CLIENT_KEY = bytes(97);
    private static final ConcurrentLinkedQueue<Runnable> CLIENT = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<Page> REQUESTS = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<Long> CANCELLED = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<Picture> PICTURES = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger REPLIES = new AtomicInteger();
    private static final AtomicInteger LEGACY = new AtomicInteger();
    private static long imagePage;
    private static int passed;

    private record Picture(Icon icon, CompletableFuture<byte[]> content) {}

    private record Row(String name, long hash, Identity identity, String sourceRevision) {
        Row(String name, long hash, Identity identity) {
            this(name, hash, identity, null);
        }

        ResourceLocation id() { return new ResourceLocation(ysmu.MODID, name); }

        CatalogLocation address() {
            if (sourceRevision != null) return CatalogLocation.parse("local:" + name);
            return NAME.equals(name) ? ADDRESS : CatalogLocation.parse("local:" + name + ".mxc");
        }

        PreviewKey key() {
            var info = new OpenYsmSyncInfo(name, "", hash, INFO.getHash2(), INFO.getFormat(), false);
            return PreviewKey.of(name, null, info);
        }

        Path cache(Path directory) {
            return directory.resolve(YSMClientCache.generateCacheFileName(hash, INFO.getHash2(), CLIENT_KEY));
        }
    }

    public static void main(String[] args) {
        try {
            run();
            System.out.println("CLIENT_MXC_TRANSFERS_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.out.println("CLIENT_MXC_TRANSFERS_RESULT pass=" + passed + " fail=1");
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        PrefixTransferCheck.run();
        pagedFetch();
        var original = sourceBytes();
        var source = new MxcContainer(original);
        var identity = new Identity(source.modelId(), source.containerId(), source.metadataPrefixLength());
        var primary = new Row(NAME, INFO.getHash1(), identity);
        var directory = ServerModelManager.CACHE_CLIENT.resolve(Long.toHexString(FOLDER));
        var file = primary.cache(directory);
        check(!Files.exists(directory), "cache folder is private to this process");
        ServerModelManager.OPEN_YSM_SERVER_KEY = bytes(11);
        OpenYsmModelSyncClient.installTestTransportForTest(CLIENT::add, ignored -> REPLIES.incrementAndGet(),
            ignored -> LEGACY.incrementAndGet());
        OpenYsmModelSyncClient.installMxcTransportForTest(REQUESTS::add, CANCELLED::add);
        OpenYsmModelSyncClient.installPresentationTransportForTest(icon -> {
            var picture = new Picture(icon, new CompletableFuture<>());
            PICTURES.add(picture);
            return picture.content();
        });
        var slots = (Semaphore) field("DOWNLOAD_PARSE_SLOTS").get(null);
        int available = slots.availablePermits();
        try {
            var first = coldCatalog(101, primary);
            OpenYsmModelSyncClient.tickOnDemandDownloads(Long.MAX_VALUE);
            check(CANCELLED.isEmpty() && OpenYsmModelSyncClient.requestModelCache(MODEL)
                && OpenYsmModelSyncClient.requestPresentation(MODEL, Kind.MODEL_ICON, 0) == null
                && slots.availablePermits() == available && REQUESTS.isEmpty(),
                "pending activation does not reserve a runtime slot, duplicate the prefix or expire before first data");
            var abandoned = ClientMxcTransfers.channel(null);
            var prefix = source.metadataPrefix();
            var tail = new Part(first.id(), 0, 1, true, Arrays.copyOfRange(prefix, 1, prefix.length));
            ClientMxcTransfers.receive(null, tail);
            ClientMxcTransfers.receive(null, tail);
            check(REQUESTS.isEmpty() && CLIENT.isEmpty() && slots.availablePermits() == available
                && !OpenYsmModelSyncClient.cacheProcessingCompleteForTest() && !ClientModelManager.hasModelContent(MODEL),
                "a duplicate terminal range leaves the leading hole and the activation pending");
            OpenYsmModelSyncClient.clearConnectionState();
            check(ClientMxcTransfers.channel(null) == null && Long.valueOf(first.id()).equals(CANCELLED.poll())
                && slots.availablePermits() == available, "disconnect cancels the activation page without a permit");
            check(!Files.exists(file) && !ClientModelManager.hasReloadableClientCache(MODEL),
                "a cancelled prefix cannot install a model cache");

            var second = coldCatalog(102, primary);
            check(abandoned != ClientMxcTransfers.channel(null), "a replacement catalog owns its own asset channel");
            // Give the stale handler the current id. Its response must not retire the new transfer.
            ClientMxcTransfers.receive(null, abandoned, Part.failure(second.id()));
            sendRanges(second, 0, prefix);
            completeCatalog(1, 1, 0);
            verifyCatalog(primary);
            verifyImage(source, identity, Kind.GUI_BACKGROUND, 0, 0xff1100bb);
            var body = withdrawDemand(source, primary, slots, available);
            OpenYsmModelSyncClient.tickOnDemandDownloads(Long.MAX_VALUE);
            check(CANCELLED.isEmpty() && slots.availablePermits() == available - 1,
                "first runtime page has its own queue wait after a completed prefix");
            check(body.id() > second.id() && body.chunks().equals(RenderTargetChunkPlan.runtimeChunks(source)),
                "only referenced runtime chunks follow verified metadata");
            // This model has one target, one skin and no sound. Its first render needs every runtime blob.
            check(body.chunks().equals(RenderTargetChunkPlan.chunks(source, "player", null))
                && RenderTargetChunkPlan.publicationChunks(source).size() == body.chunks().size() + 5,
                "ordinary demand excludes the thumbnail, icon, avatar and two GUI images");
            check(!Files.exists(file) && !ClientModelManager.hasReloadableClientCache(MODEL),
                "verified metadata alone cannot publish the body");
            sendBody(source, body, true);
            await(() -> slots.availablePermits() == available, "rejected body releases its permit");
            check(!Files.exists(file) && CLIENT.isEmpty() && !ClientModelManager.hasReloadableClientCache(MODEL)
                && REQUESTS.isEmpty() && LEGACY.get() == 0,
                "one corrupt chunk rejects the complete batch without publishing or switching transport");

            var mainPrefix = coldCatalog(103, primary);
            sendRanges(mainPrefix, 0, prefix);
            completeCatalog(1, 1, 0);
            verifyCatalog(primary);
            withdrawQueued(source, identity, slots, available);
            sendBody(source, begin(identity), false);
            await(() -> !CLIENT.isEmpty(), "client publication");
            check(!ClientModelManager.hasReloadableClientCache(MODEL)
                && OpenYsmModelSyncClient.requestModelCache(MODEL) && REQUESTS.isEmpty(),
                "queued publication still owns the demand");
            CLIENT.remove().run();
            await(() -> slots.availablePermits() == available, "worker release");
            verifyPublished(source, primary, file);
            check(REQUESTS.isEmpty() && CANCELLED.isEmpty() && LEGACY.get() == 0,
                "no duplicate page, late cancellation or whole-cache fallback");
            presentationRounds(source, identity, slots, available);
            verifyPublished(source, primary, file);
            localActivation(original, identity, directory, slots, available);
            managedActivation(directory, slots, available);
            mixedActivation(source, identity);
            withdrawWholeCache(slots, available);
        } finally {
            ClientModelAccess.clear();
            OpenYsmModelSyncClient.clearConnectionState();
            OpenYsmModelSyncClient.clearTestTransportForTest();
            CatalogSidecar.delete(INFO.getHash1(), INFO.getHash2());
            Files.deleteIfExists(file);
            Files.deleteIfExists(directory);
        }
    }

    /** ModelRenderTargetCache.java:220-247,416-443. Body, arm and direct callers share one transfer. */
    private static Page withdrawDemand(MxcContainer source, Row row, Semaphore slots, int permits) throws Exception {
        var main = ModelIdUtil.getMainId(row.id());
        var arm = ModelIdUtil.getArmId(row.id());
        try (var first = new ModelTargetRetention.Binding(); var second = new ModelTargetRetention.Binding()) {
            first.bind(row.id());
            second.bindMain(main);
            check(!ClientModelManager.ensureBoundGeometry(main) && !ClientModelManager.ensureBoundGeometry(arm),
                "two target bindings join the same runtime demand");
            var abandoned = nextPage(row.key(), row.identity());
            first.close();
            OpenYsmModelSyncClient.tickOnDemandDownloads(Long.MAX_VALUE);
            check(noAssetRequests() && slots.availablePermits() == permits - 1,
                "one remaining target retains the queued page");
            var chunk = source.storedForTransfer(abandoned.chunks().get(0));
            check(chunk.length > 1, "runtime chunk admits a partial range");
            ClientMxcTransfers.receive(null, new Part(abandoned.id(), 0, 0, false, Arrays.copyOf(chunk, 1)));
            second.close();
            OpenYsmModelSyncClient.tickOnDemandDownloads(Long.MAX_VALUE);
            check(Long.valueOf(abandoned.id()).equals(CANCELLED.poll()) && noAssetRequests()
                && slots.availablePermits() == permits, "last release precedes a simultaneous idle timeout");

            first.bind(row.id());
            check(!ClientModelManager.ensureBoundGeometry(main), "immediate retry after last-interest cancellation");
            var restored = nextPage(row.key(), row.identity());
            ClientMxcTransfers.receive(null, Part.failure(abandoned.id()));
            ClientModelAccess.update(List.of(row.name()), List.of(), false);
            OpenYsmModelSyncClient.tickOnDemandDownloads(Long.MAX_VALUE);
            check(restored.id() != abandoned.id() && noAssetRequests() && slots.availablePermits() == permits - 1,
                "late responses and selection locks cannot retire a new runtime transfer");
            ClientModelAccess.update(List.of(row.name()), List.of(), true);
            OpenYsmModelSyncClient.tickOnDemandDownloads(0L);
            check(Long.valueOf(restored.id()).equals(CANCELLED.poll()) && noAssetRequests()
                && slots.availablePermits() == permits && !OpenYsmModelSyncClient.requestModelCache(main),
                "strict revocation cancels the queued page even with a live binding");
            ClientModelAccess.clear();

            check(!ClientModelManager.ensureBoundGeometry(arm) && !ClientModelManager.ensureGeometry(row.id()),
                "a direct consumer joins bound demand immediately after reauthorization");
            var mixed = nextPage(row.key(), row.identity());
            first.close();
            OpenYsmModelSyncClient.tickOnDemandDownloads(0L);
            check(mixed.id() != restored.id() && noAssetRequests() && slots.availablePermits() == permits - 1,
                "closing the final binding preserves a direct caller's wait");
            return mixed;
        } finally {
            ClientModelAccess.clear();
        }
    }

    /** ModelRenderTargetCache.java:398-405,425-441. A queued publication still belongs to the old demand. */
    private static void withdrawQueued(MxcContainer source, Identity identity, Semaphore slots, int permits)
        throws Exception {
        for (boolean afterTick : new boolean[] { false, true }) {
            try (var binding = new ModelTargetRetention.Binding()) {
                binding.bind(MODEL);
                check(!ClientModelManager.ensureBoundGeometry(MODEL), "request a target before retiring its callback");
                sendBody(source, nextPage(identity), false);
                await(() -> !CLIENT.isEmpty() && slots.availablePermits() == permits, "queued bound publication");
            }
            var retired = CLIENT.remove();
            if (afterTick) OpenYsmModelSyncClient.tickOnDemandDownloads(0L);
            retired.run();
            check(!ClientModelManager.hasReloadableClientCache(MODEL) && !ClientModelManager.isModelPublished(MODEL)
                && noAssetRequests() && slots.availablePermits() == permits,
                "a retired callback cannot install runtime content or return a second permit, afterTick=" + afterTick);
        }
    }

    private static void withdrawWholeCache(Semaphore slots, int permits) throws Exception {
        var row = new Row("whole_cache_demand", FOLDER + 30, null);
        startCatalog(130, row);
        completeCatalog(1, 1, 0, false);
        try (var binding = new ModelTargetRetention.Binding()) {
            binding.bind(row.id());
            check(!ClientModelManager.ensureBoundGeometry(row.id()) && LEGACY.get() == 1
                && slots.availablePermits() == permits - 1, "a whole cache also owns a parse permit");
        }
        OpenYsmModelSyncClient.tickOnDemandDownloads(0L);
        check(slots.availablePermits() == permits && CANCELLED.isEmpty() && LEGACY.get() == 2,
            "release sends the cancellation on the whole-cache channel and returns its permit");
        check(!ClientModelManager.ensureGeometry(row.id()) && LEGACY.get() == 3,
            "a withdrawn whole-cache id permits an immediate direct retry");
        ClientModelAccess.update(List.of(row.name()), List.of(), true);
        OpenYsmModelSyncClient.tickOnDemandDownloads(0L);
        check(slots.availablePermits() == permits && LEGACY.get() == 4 && REQUESTS.isEmpty()
            && CANCELLED.isEmpty() && CLIENT.isEmpty(),
            "strict runtime revocation also retires a direct whole-cache wait");
        ClientModelAccess.clear();
    }

    /** ClientAssetTransfer.java:512-546,714-735,779-805,917-945. Exercise real pages of a single model. */
    private static void pagedFetch() throws Exception {
        var raw = SameHashHotReconnectCheck.buildRawFixture(1);
        raw.mainEntity.textures.clear();
        raw.properties.defaultTexture = "skin_0";
        for (int i = 0; i < 260; i++) {
            var skin = new RawTexture();
            skin.name = "skin_" + i;
            skin.width = skin.height = 1;
            skin.imageFormat = 2;
            skin.data = image(skin.name, 0xff100000 | i).data;
            raw.mainEntity.textures.put(skin.name, skin);
        }
        var source = new MxcContainer(export(raw));
        var plan = RenderTargetChunkPlan.runtimeChunks(source);
        int split = MxcAssetPacket.MAX_MEMBERS;
        check(plan.size() >= 260 && plan.size() > split + 1, "one container needs multiple runtime pages");
        var identity = new Identity(source.modelId(), source.containerId(), source.metadataPrefixLength());
        var pages = new ArrayDeque<Page>();
        var cancels = new ArrayDeque<Long>();
        var owner = new ClientMxcTransfers(null, ClientModelManager.currentGeneration(),
            new OpenYsmAssetChannel(bytes(29)), new ClientMxcTransfers.Transport(pages::add, cancels::add));
        Page retired = null;
        try {
            for (boolean prefixOnly : new boolean[] { true, false }) {
                var entry = new RemoteModelImages(KEY, identity, () -> true);
                var stalled = new CompletableFuture<MxcContainer>();
                var fetch = owner.new Fetch(KEY, identity, () -> true, Runnable::run);
                fetch.start(entry, (model, failure) -> {
                    if (failure == null) stalled.complete(model);
                    else stalled.completeExceptionally(failure);
                });
                var incoming = pages.remove();
                if (!prefixOnly) {
                    sendRanges(incoming, 0, source.metadataPrefix(), owner::accept);
                    incoming = pages.remove();
                }
                owner.expire(Long.MAX_VALUE, 120_000L);
                check(!stalled.isDone() && cancels.isEmpty(), "an unsent page cannot stall");
                var data = prefixOnly ? source.metadataPrefix() : source.storedForTransfer(incoming.chunks().get(0));
                owner.accept(new Part(incoming.id(), 0, 0, false, Arrays.copyOf(data, 1)));
                owner.expire(Long.MAX_VALUE, 120_000L);
                owner.expire(Long.MAX_VALUE, 120_000L);
                check(stalled.isCompletedExceptionally() && cancels.remove() == incoming.id() && cancels.isEmpty(),
                    "a stalled partial page fails once and returns the owner");
            }
            // Direct execution makes a premature next-page send observable before accept() returns.
            for (boolean cancel : new boolean[] { true, false }) {
                var result = new CompletableFuture<MxcContainer>();
                var fetch = owner.new Fetch(KEY, identity, () -> true, Runnable::run);
                fetch.start(new RemoteModelImages(KEY, identity, () -> true), (model, failure) -> {
                    if (failure == null) result.complete(model);
                    else result.completeExceptionally(failure);
                });
                var prefix = pages.remove();
                check(prefix.chunks().isEmpty() && pages.isEmpty() && (retired == null || prefix.id() > retired.id()),
                    "each cold fetch starts with a new prefix id");
                sendRanges(prefix, 0, source.metadataPrefix(), owner::accept);
                var first = pages.remove();
                check(first.id() > prefix.id() && first.chunks().equals(plan.subList(0, split)) && pages.isEmpty(),
                    "only the first 256 ordered runtime chunks are requested");
                for (int i = split - 1; i > 0; i--) {
                    sendRanges(first, i, source.storedForTransfer(first.chunks().get(i)), owner::accept);
                }
                check(pages.isEmpty() && !result.isDone(), "duplicated fragments cannot replace a missing member");
                sendRanges(first, 0, source.storedForTransfer(first.chunks().get(0)), owner::accept);
                var last = pages.remove();
                owner.expire(Long.MAX_VALUE, 120_000L);
                check(!result.isDone() && cancels.isEmpty(), "each new page starts without its predecessor's timer");
                check(last.id() > first.id() && last.chunks().equals(plan.subList(split, plan.size())) && pages.isEmpty(),
                    "the last page contains exactly the remaining ordered runtime chunks");
                owner.accept(Part.failure(first.id()));
                if (retired != null) {
                    sendRanges(retired, 0, source.storedForTransfer(retired.chunks().get(0)), owner::accept);
                }
                for (int i = last.chunks().size() - 1; i > 0; i--) {
                    sendRanges(last, i, source.storedForTransfer(last.chunks().get(i)), owner::accept);
                }
                check(!result.isDone(), "retired responses cannot fail or complete the current page");
                if (cancel) {
                    fetch.cancel();
                    fetch.cancel();
                    check(result.isCancelled() && cancels.remove() == last.id() && cancels.isEmpty(),
                        "cancelling twice retires only the outstanding second page once");
                    retired = last;
                } else {
                    sendRanges(last, 0, source.storedForTransfer(last.chunks().get(0)), owner::accept);
                    check(result.isDone(), "the last fragment completes the whole fetch");
                    var skins = MxcModelReader.readRuntime(result.join()).mainEntity.textures;
                    check(skins.keySet().equals(raw.mainEntity.textures.keySet()) && skins.entrySet().stream()
                        .allMatch(e -> Arrays.equals(e.getValue().data, raw.mainEntity.textures.get(e.getKey()).data)),
                        "all 260 distinct skin payloads survive out-of-order delivery across pages");
                }
            }
        } finally {
            owner.close();
        }
        check(pages.isEmpty() && cancels.isEmpty(), "finished and cancelled pages have no pending work");
    }

    private static byte[] sourceBytes() throws Exception {
        // A noisy skin exceeds one fragment. The container also has five presentation-only images.
        var raw = SameHashHotReconnectCheck.buildRawFixture(128);
        raw.properties.defaultTexture = raw.mainEntity.textures.keySet().iterator().next();
        raw.properties.backgroundImages.add(image("gui_foreground", 0xffbb1100));
        raw.properties.backgroundImages.add(image("gui_background", 0xff1100bb));
        raw.metadata.declared = true;
        raw.metadata.name = "Direct fixture";
        raw.metadata.tips = "Catalog hint";
        raw.metadata.licenseType = "CC0";
        raw.metadata.links.put("home", "https://example.invalid/fixture");
        var noAvatar = new Author();
        noAvatar.name = "Without avatar";
        raw.metadata.authors.add(noAvatar);
        var author = new Author();
        author.name = "Test";
        author.role = "Artist";
        author.contacts.put("contact", "Example");
        author.avatarImage = image(author.name, 0xff00bb11);
        raw.metadata.authors.add(author);
        raw.iconImage = image("thumb-icon", 0xff001111).data;
        return export(raw);
    }

    private static byte[] export(RawYsmModel raw) throws Exception {
        var output = Files.createTempFile(Path.of("."), "direct-", ".mxc");
        try {
            MxcModelExporter.export(raw, image("thumb-button", 0xff111100).data, output, null, action -> action.run());
            return Files.readAllBytes(output);
        } finally {
            Files.deleteIfExists(output);
        }
    }

    private static RawImage image(String name, int color) throws IOException {
        var pixel = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        pixel.setRGB(0, 0, color);
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(pixel, "png", bytes);
        var image = new RawImage();
        image.name = name;
        image.data = bytes.toByteArray();
        image.format = 2;
        image.width = image.height = 1;
        return image;
    }

    private static void startCatalog(int session, Row... rows) throws Exception {
        OpenYsmModelSyncClient.clearConnectionState();
        OpenYsmModelSyncClient.beginConnection(null);
        int before = REPLIES.get();
        var process = OpenYsmModelSyncClient.class.getDeclaredMethod("processRoundPacket", long.class, int.class,
            byte[].class);
        process.setAccessible(true);
        var token = field("syncToken");
        synchronized (OpenYsmModelSyncClient.class) {
            byte[] hello = YsmCrypt.encrypt(new byte[] { (byte) 0x80, 0, 1 }, YsmCrypt.publicKey, true).data();
            process.invoke(null, token.getLong(null), session, hello);
            check(REPLIES.get() == before + 1, "packet 01 receives one packet 02");
            try (var index = new YSMByteBuf(Unpooled.buffer())) {
                index.writeGarbageHeader(16, new byte[16]);
                index.writeVarInt(3);
                index.writeVarLong(FOLDER);
                index.getRawBuf().writeBytes(bytes(73)).writeBytes(CLIENT_KEY);
                index.writeVarInt(rows.length);
                for (var row : rows) {
                    index.writeVarLong(row.hash());
                    index.writeVarLong(INFO.getHash2());
                    index.writeString(row.name());
                    index.writeVarInt(0);
                    index.writeVarInt(INFO.getFormat());
                    CatalogAddressCodec.write(index.getRawBuf(), row.address());
                    index.writeVarInt((row.sourceRevision() == null ? Type.YSM : Type.FOLDER).ordinal());
                    index.writeVarInt(1);
                    index.writeString("skin.png");
                    if (row.identity() == null) index.writeVarInt(0);
                    else {
                        index.writeVarInt(row.sourceRevision() == null ? 1 : 2);
                        MxcAssetPacket.writeIdentity(index.getRawBuf(), row.identity());
                        if (row.sourceRevision() != null) index.writeString(row.sourceRevision());
                    }
                }
                index.writeVarInt(0); // no packs
                index.writeVarInt(0); // reserved
                var encrypted = YsmCrypt.encrypt(index.toArray(), (byte[]) field("lastKey").get(null), false);
                process.invoke(null, token.getLong(null), session, encrypted.data());
            }
        }
        check(REPLIES.get() == before + 1 && LEGACY.get() == 0, "packet 03 does not start whole-file requests");
    }

    private static Page coldCatalog(int session, Row row) throws Exception {
        startCatalog(session, row);
        awaitClient(() -> !REQUESTS.isEmpty(), "cold catalog prefix");
        var page = nextPage(row.key(), row.identity());
        check(page.chunks().isEmpty() && page.prefixes().size() == 1
            && OpenYsmModelSyncClient.isSyncInProgress() && !OpenYsmModelSyncClient.cacheProcessingCompleteForTest(),
            "packet 03 waits for exactly the declared manifest");
        return page;
    }

    private static void completeCatalog(int total, int loaded, int hits) throws Exception {
        completeCatalog(total, loaded, hits, true);
    }

    private static void completeCatalog(int total, int loaded, int hits, boolean mxc) throws Exception {
        int completions = ClientPerfTimeline.syncCompletionCount();
        awaitClient(() -> !OpenYsmModelSyncClient.isSyncInProgress(), "catalog feedback");
        var feedback = OpenYsmModelSyncClient.lastCompletionForTest();
        check(ClientPerfTimeline.syncCompletionCount() == completions + 1
            && feedback != null && feedback.status == C2SCompleteFeedback17.STATUS_SUCCESS && feedback.total == total
            && feedback.loaded == loaded && feedback.downloaded == 0 && feedback.cacheHits == hits,
            "catalog completes exactly once with expected model and cache counts");
        check((ClientMxcTransfers.channel(null) != null) == mxc
            && field("key1").get(null) == null, "only an MXC catalog retains an asset binding after the handshake");
        check(LEGACY.get() == 0 && REQUESTS.isEmpty() && PICTURES.isEmpty(),
            "catalog admission fetches neither runtime bytes nor images");
    }

    private static void verifyCatalog(Row row) {
        var id = row.id();
        var info = ClientModelMetadataRegistry.get(id);
        check(OpenYsmModelSyncClient.isRemoteModel(id) && ClientModelManager.hasModelContent(id)
            && !ClientModelManager.isModelPublished(id) && !ClientModelManager.hasReloadableClientCache(id)
            && row.address().equals(ModelIdentities.location(id)), "correct cold catalog address without runtime content");
        check(info != null && info.matchesSearch("en_us", "direct fixture") && info.matchesSearch("en_us", "catalog hint")
            && info.matchesSearch("en_us", "@test") && !info.matchesSearch("en_us", "@direct fixture")
            && info.license.equals("CC0") && info.authors.size() == 2 && info.authors.get(1).avatarIndex() == 1
            && info.authors.get(1).role.equals("Artist") && info.authors.get(1).contacts.get("contact").equals("Example"),
            "name, hints, license, author, role and contact are searchable before first draw");
        check("https://example.invalid/fixture".equals(ModelConfigRegistry.linksFor(id).get("home"))
            && ModelIdUtil.getSubModelId(id, "skin.png").equals(ClientModelManager.DECLARED_DEFAULT_TEXTURES.get(id)),
            "links and declared default texture are available from the catalog");
    }

    /**
     * RemoteCatalogActivation.java:195-255 and ManagedContainer.java:61-96. A published local candidate
     * supplies the exact container. The server still owns the public name, address and 1.7 cache identity.
     */
    private static void localActivation(byte[] original, Identity identity, Path directory, Semaphore slots,
        int permits) throws Exception {
        var catalog = ServerModelManager.class.getDeclaredField("publishedCatalog");
        catalog.setAccessible(true);
        var previous = catalog.get(null);
        var create = catalog.getType().getDeclaredConstructor();
        create.setAccessible(true);
        var local = new Row("server_renamed", FOLDER + 10, identity);
        var corrupt = new Row("server_corrupt", FOLDER + 11, identity);
        var missing = new Row("server_missing", FOLDER + 12, identity);
        var unavailable = new Row("server_unavailable", FOLDER + 13, identity);
        var cached = new Row("server_unavailable_hot", local.hash(), identity);
        var root = Files.createTempDirectory(Path.of("."), "local-catalog-");
        var path = root.resolve("library_copy.mxc");
        try {
            catalog.set(null, create.newInstance());
            Files.write(path, original);
            var source = new MxcContainer(Files.readAllBytes(path));
            publishLocalSource(root, path, source);
            OpenYsmModelSyncClient.clearProjectionsForTest();
            var cache = local.cache(directory);
            check(!GlobalCache.enabled() && !Files.exists(cache) && !ClientModelManager.hasModelContent(local.id())
                && !ServerModelManager.CACHE_NAME_INFO.containsKey(local.name()),
                "the server alias starts without a local name match, v32 cache or SQLite");
            int before = REPLIES.get();
            startCatalog(110, local);
            check(OpenYsmModelSyncClient.pendingLocalThumbnail(local.key()),
                "the preview waits until the client thread publishes its local source");
            completeCatalog(1, 1, 0);
            verifyCatalog(local);
            var wrongName = new PreviewKey("library_copy", local.key().signature());
            check(!OpenYsmModelSyncClient.pendingLocalThumbnail(local.key())
                && OpenYsmModelSyncClient.localThumbnail(new PreviewKey(local.name(), KEY.signature())) == null
                && OpenYsmModelSyncClient.localThumbnail(wrongName) == null,
                "neither a different bake nor the source filename can borrow this thumbnail");
            var coldThumbnail = verifyLocalThumbnail(local, source);
            imageColor(requestImage(local.id(), Kind.MODEL_ICON, 0), 0xff001111);
            imageColor(requestImage(local.id(), Kind.AUTHOR_AVATAR, 1), 0xff00bb11);
            imageColor(requestImage(local.id(), Kind.GUI_FOREGROUND, 0), 0xffbb1100);
            check(!Files.exists(cache) && slots.availablePermits() == permits && noAssetRequests(),
                "local catalog images leave the runtime file and model slots untouched");

            check(OpenYsmModelSyncClient.requestModelCache(local.id())
                && OpenYsmModelSyncClient.requestModelCache(ModelIdUtil.getMainId(local.id())),
                "the renamed model and its main target share the first local demand");
            awaitClient(() -> ClientModelManager.hasReloadableClientCache(local.id())
                && slots.availablePermits() == permits, "local runtime publication");
            // Prove the 1.7 sound/eviction reader reopens the encrypted cache independently of the MXC.
            Files.delete(path);
            verifyPublished(source, local, cache);
            check(noAssetRequests(), "first use and cache reopen need no server assets");
            Files.write(path, original);

            OpenYsmModelSyncClient.clearProjectionsForTest();
            startCatalog(111, local);
            completeCatalog(1, 1, 1);
            try {
                coldThumbnail.read();
                throw new AssertionError("A retired reader survived a reconnect with the same preview key");
            } catch (CancellationException expected) {
                check(noAssetRequests(), "a reconnect retires the previous thumbnail reader");
            }
            verifyPublished(source, local, cache);
            verifyLocalThumbnail(local, source);
            imageColor(requestImage(local.id(), Kind.GUI_BACKGROUND, 0), 0xff1100bb);
            check(noAssetRequests(), "a v32 hit still resolves presentation-only data from the local source");

            startCatalog(112, corrupt);
            completeCatalog(1, 1, 0);
            verifyCatalog(corrupt);
            check(OpenYsmModelSyncClient.localThumbnail(local.key()) == null,
                "a replacement catalog retires the old local preview key");
            var damaged = original.clone();
            damaged[source.chunkInfo("thumb-button").offset()] ^= 1;
            damaged[source.chunkInfo("thumb-icon").offset()] ^= 1;
            damaged[RenderTargetChunkPlan.runtimeChunks(source).get(0).offset()] ^= 1;
            Files.write(path, damaged);
            imageColor(requestImage(corrupt.id(), Kind.GUI_BACKGROUND, 0), 0xff1100bb);
            verifyBrokenSource(corrupt, directory, slots, permits);

            Files.write(path, original);
            startCatalog(113, missing);
            completeCatalog(1, 1, 0);
            verifyCatalog(missing);
            Files.delete(path);
            verifyBrokenSource(missing, directory, slots, permits);

            // RemoteCatalogActivation.java:232-246. Access failure while opening an indexed source
            // must also terminate that row, without asking the server to replace the inaccessible file.
            startCatalog(114, unavailable, cached);
            completeCatalog(2, 0, 0);
            var failures = OpenYsmModelSyncClient.activationFailures();
            for (var row : List.of(unavailable, cached)) {
                check(failures.size() == 2 && failures.stream().anyMatch(f -> f.modelId().equals(row.id())
                    && f.error().equals("Source is inaccessible")) && !OpenYsmModelSyncClient.isRemoteModel(row.id())
                    && !ClientModelManager.hasModelContent(row.id())
                    && !ClientModelManager.hasReloadableClientCache(row.id()),
                    "a missing indexed file prevents even a cached alias from publishing " + row.name());
            }
            check(noAssetRequests() && REPLIES.get() == before + 5,
                "all five exact-match sessions sent only their handshake replies");
            Files.write(path, original);
            verifyLocalMisses(identity);
        } finally {
            catalog.set(null, previous);
            OpenYsmModelSyncClient.clearConnectionState();
            OpenYsmModelSyncClient.clearProjectionsForTest();
            for (var row : List.of(local, corrupt, missing, unavailable)) {
                CatalogSidecar.delete(row.hash(), INFO.getHash2());
                Files.deleteIfExists(row.cache(directory));
            }
            Files.deleteIfExists(path);
            Files.deleteIfExists(root);
        }
    }

    private static void publishLocalSource(Path root, Path path, MxcContainer source) throws Exception {
        var constructor = MxcCatalogSource.class.getDeclaredConstructor(
            ModelIndexCache.Source.class, MxcContainer.class);
        constructor.setAccessible(true);
        var indexed = constructor.newInstance(ModelIndexCache.Source.of(ModelIndexCache.Scanner.OPEN_YSM, root, path),
            source);
        publishLocalSource(root, path, indexed, Type.YSM);
    }

    private static void publishLocalSource(Path root, Path path, MxcCatalogSource indexed, Type type) throws Exception {
        var info = new ServerModelInfo(Set.of("skin.png"), type, "skin.png");
        var attach = ServerModelInfo.class.getDeclaredMethod("setMxcSource", MxcCatalogSource.class);
        attach.setAccessible(true);
        attach.invoke(info, indexed);
        var sync = new OpenYsmSyncInfo("library_copy", "", FOLDER + 14, INFO.getHash2(), INFO.getFormat(), false);
        ServerModelManager.registerModel("library_copy", info, sync, path, root);
        check(ServerModelManager.CACHE_NAME_INFO.get("library_copy") == info && info.getMxcSource() == indexed,
            "a temporary published catalog owns the local MXC under a different name and bake");
    }

    /** RawModelAssembler.java:124-164,420-430. A modern folder can declare an author without a button image. */
    private static RawYsmModel managedFolder(Path folder) throws IOException {
        Files.createDirectory(folder);
        Files.writeString(folder.resolve("ysm.json"), """
            {"spec":2,"owner":"Fixture","name":"Managed","version":"1.2.3",
             "metadata":{"name":"Managed fixture","authors":[
               {"name":"Mira","role":"Artist","avatar":"avatar.png","contact":{"studio":"North"}}]},
             "files":{"player":{"model":{"main":"shape.json","arm":"shape.json"},"texture":["skin.png"]},
                      "projectiles":[
                        {"match":["other:arrow","minecraft:arrow","other:arrow"],
                         "model":"shape.json","texture":"skin.png"},
                        {"match":["minecraft:egg"],"model":"shape.json","texture":"skin.png"}],
                      "vehicles":[{"match":["#minecraft:boat","minecraft:minecart"],
                                   "model":"shape.json","texture":"skin.png"}]}}
            """);
        Files.writeString(folder.resolve("shape.json"), """
            {"format_version":"1.12.0","minecraft:geometry":[{
              "description":{"identifier":"geometry.managed","texture_width":16,"texture_height":16},
              "bones":[{"name":"body","pivot":[0,0,0],"cubes":[{"origin":[-4,0,-2],"size":[8,12,4],"uv":[0,0]}]}]
            }]}
            """);
        Files.write(folder.resolve("skin.png"), image("skin", 0xff116677).data);
        Files.write(folder.resolve("avatar.png"), image("avatar", 0xffaa3377).data);
        try (var parser = new YSMFolderDeserializer(folder)) {
            var raw = parser.deserialize();
            check(raw.formatVersion == 65535 && "Fixture/Managed@1.2.3".equals(raw.properties.stableModelId)
                && raw.properties.sha256.matches("[0-9a-f]{32}")
                && raw.properties.sha256.equals(parser.getFolderHash()),
                "managed input retains the declared ID and the original read-files MD5");
            return raw;
        }
    }

    /** RawModelImporter.java:86-98 and ConvertedContainerAdmission.java:36-50. The caller owns staging. */
    private static MxcContainer compileManaged(RawYsmModel raw, Path folder, Path file) throws IOException {
        try (var staging = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
            StandardOpenOption.WRITE)) {
            var compiled = new MxcManagedCompiler().compile(raw, folder.toString(), diagnostic -> {}, staging);
            var model = compiled.projection();
            check(model.formatVersion == 32 && !compiled.container().has("thumb-button")
                && compiled.container().containerId().equals(model.properties.sha256)
                && raw.properties.stableModelId.equals(model.properties.stableModelId),
                "the managed projection uses the MXC identity without requiring an export thumbnail");
            return compiled.container();
        }
    }

    /**
     * ModelFileIdentityReader.java:56-58 and RemoteCatalogActivation.java:195-222. The compiler keeps the
     * container ID. The 1.7 roaming and config protocols also need the exact folder revision from the server
     * across both catalog and runtime reconstruction.
     */
    private static void managedActivation(Path directory, Semaphore slots, int permits) throws Exception {
        var catalog = ServerModelManager.class.getDeclaredField("publishedCatalog");
        catalog.setAccessible(true);
        var previous = catalog.get(null);
        var create = catalog.getType().getDeclaredConstructor();
        create.setAccessible(true);
        var root = Files.createTempDirectory(Path.of("."), "managed-catalog-").toRealPath();
        var folder = root.resolve("library_copy");
        var converted = root.resolve("converted");
        var file = converted.resolve("0123456789abcdef0123456789abcdef");
        try {
            catalog.set(null, create.newInstance());
            var raw = managedFolder(folder);
            var revision = raw.properties.sha256;
            Files.createDirectory(converted);
            var source = compileManaged(raw, folder, file);
            var identity = new Identity(source.modelId(), source.containerId(), source.metadataPrefixLength());
            var wireRevision = revision.toUpperCase(Locale.ROOT);
            check(!revision.equals(wireRevision) && !revision.equals(identity.containerId())
                && "Fixture/Managed@1.2.3".equals(identity.modelId()),
                "source revision and MXC identities are distinct");
            var remote = new Row("managed_remote", FOLDER + 20, identity, wireRevision);
            var alias = new Row("managed_alias", remote.hash(), identity, wireRevision);
            var denied = new Row("managed_denied", remote.hash(), identity, wireRevision);
            var hot = new Row("managed_hot", remote.hash(), identity, wireRevision);
            var local = new Row("managed_local", FOLDER + 21, identity, wireRevision);
            try {
                OpenYsmModelSyncClient.clearProjectionsForTest();
                startCatalog(121, remote, alias, denied);
                awaitClient(() -> !REQUESTS.isEmpty(), "shared managed prefix");
                var prefix = nextPage(remote.key(), identity);
                check(prefix.chunks().isEmpty() && prefix.prefixes().size() == 1 && REQUESTS.isEmpty(),
                    "three aliases share one manifest and no runtime requests");
                sendRanges(prefix, 0, source.metadataPrefix());
                await(() -> OpenYsmModelSyncClient.pendingRegistrationsForTest() == 3, "pending managed aliases");
                ClientModelAccess.update(List.of(denied.name()), List.of(), true);
                completeCatalog(3, 2, 0);
                check(!ClientModelManager.PROJECTILE_MODEL_IDS.containsKey(denied.id())
                    && !ClientModelManager.VEHICLE_MODEL_IDS.containsKey(denied.id())
                    && !OpenYsmModelSyncClient.requestModelCache(denied.id()) && noAssetRequests(),
                    "revocation before the client callback suppresses both matches and runtime demand");
                ClientModelAccess.clear();
                verifyManagedCatalog(remote, directory);
                verifyManagedCatalog(alias, directory);
                try (var primary = new ModelTargetRetention.Binding(); var sibling = new ModelTargetRetention.Binding()) {
                    primary.bind(remote.id());
                    sibling.bind(alias.id());
                    check(!ClientModelManager.ensureBoundGeometry(alias.id()), "start an alias-specific demand");
                    var abandoned = nextPage(alias.key(), identity);
                    sibling.close();
                    OpenYsmModelSyncClient.tickOnDemandDownloads(0L);
                    check(Long.valueOf(abandoned.id()).equals(CANCELLED.poll()) && noAssetRequests()
                        && slots.availablePermits() == permits,
                        "another alias sharing a manifest does not retain this catalog id's runtime demand");
                }
                check(ClientModelManager.PROJECTILE_MODEL_IDS.get(alias.id()).remove("minecraft:arrow")
                    && ClientModelManager.PROJECTILE_MODEL_IDS.get(remote.id()).stream()
                        .anyMatch(match -> ProjectileQueries.matches(match, "minecraft:arrow"))
                    && !ClientModelManager.ensureGeometry(remote.id())
                    && !ClientModelManager.ensureGeometry(remote.id()),
                    "a matching projectile can request the owner's model before a body draw, independently of aliases");
                var body = nextPage(remote.key(), identity);
                check(body.prefixes().isEmpty() && body.chunks().equals(RenderTargetChunkPlan.runtimeChunks(source)),
                    "managed runtime reuses the admitted prefix without requesting the avatar");
                sendBody(source, body, false);
                awaitClient(() -> ClientModelManager.hasReloadableClientCache(remote.id())
                    && slots.availablePermits() == permits, "managed remote runtime publication");
                verifyPublished(source, remote, remote.cache(directory));
                check(noAssetRequests(), "managed publication uses only the requested runtime chunks");

                // A new name prevents the previous in-memory metadata and roaming key from satisfying this check.
                OpenYsmModelSyncClient.clearProjectionsForTest();
                startCatalog(122, hot);
                completeCatalog(1, 1, 1);
                check(OpenYsmModelSyncClient.sidecarHitsForTest() == 1 && noAssetRequests(),
                    "a renamed managed model reuses its encrypted catalog sidecar without a network request");
                verifyPublished(source, hot, hot.cache(directory));

                var factory = MxcCatalogSource.class.getDeclaredMethod("managed", Path.class, MxcContainer.class,
                    String.class);
                factory.setAccessible(true);
                var indexed = (MxcCatalogSource) factory.invoke(null, file, source, revision);
                check(!indexed.hasThumbnail() && indexed.production() != null
                    && revision.equals(indexed.production().sourceRevision()),
                    "the local conversion retains its own lowercase revision without a thumbnail");
                publishLocalSource(root, folder, indexed, Type.FOLDER);
                OpenYsmModelSyncClient.clearProjectionsForTest();
                startCatalog(123, local);
                completeCatalog(1, 1, 0);
                verifyManagedCatalog(local, directory);
                imageColor(requestImage(local.id(), Kind.AUTHOR_AVATAR, 0), 0xffaa3377);
                check(noAssetRequests()
                    && ClientModelManager.VEHICLE_MODEL_IDS.get(local.id()).contains("#minecraft:boat")
                    && !ClientModelManager.ensureGeometry(local.id()),
                    "a local managed match serves the author image and accepts a vehicle as first demand");
                awaitClient(() -> ClientModelManager.hasReloadableClientCache(local.id())
                    && slots.availablePermits() == permits, "managed local runtime publication");
                verifyPublished(source, local, local.cache(directory));
                check(noAssetRequests(), "a local managed match serves the runtime without the server");
            } finally {
                ClientModelAccess.clear();
                OpenYsmModelSyncClient.clearConnectionState();
                OpenYsmModelSyncClient.clearProjectionsForTest();
                for (var row : List.of(remote, local)) {
                    CatalogSidecar.delete(row.hash(), INFO.getHash2());
                    Files.deleteIfExists(row.cache(directory));
                }
            }
        } finally {
            catalog.set(null, previous);
            Files.deleteIfExists(file);
            Files.deleteIfExists(converted);
            for (var name : List.of("ysm.json", "shape.json", "skin.png", "avatar.png")) {
                Files.deleteIfExists(folder.resolve(name));
            }
            Files.deleteIfExists(folder);
            Files.deleteIfExists(root);
        }
    }

    private static void verifyManagedCatalog(Row row, Path directory) throws IOException {
        check(OpenYsmModelSyncClient.isRemoteModel(row.id()) && ClientModelManager.hasModelContent(row.id())
            && !ClientModelManager.isModelPublished(row.id()) && !ClientModelManager.hasReloadableClientCache(row.id())
            && !Files.exists(row.cache(directory)), "the managed prefix publishes declarations before first demand");
        check(!ClientModelManager.PROJECTILE_TEXTURE_IDS.containsKey(row.id())
            && !ClientModelManager.VEHICLE_TEXTURE_IDS.containsKey(row.id()) && noAssetRequests(),
            "replacement declarations do not install textures or trigger a payload request");
        verifyManagedRevision(row);
    }

    private static void verifyManagedRevision(Row row) throws IOException {
        var id = row.id();
        check(List.of("other:arrow", "minecraft:arrow", "minecraft:egg")
            .equals(ClientModelManager.PROJECTILE_MODEL_IDS.get(id))
            && List.of("#minecraft:boat", "minecraft:minecart").equals(ClientModelManager.VEHICLE_MODEL_IDS.get(id)),
            "ordered replacement matches survive the prefix, runtime and sidecar for " + row.name());
        check(row.address().equals(ModelIdentities.location(id))
            && row.identity().modelId().equals(ModelIdentities.identity(id))
            && ClientRoamingKeys.isKnown(id) && row.sourceRevision().equals(ClientRoamingKeys.contentHashFor(id))
            && ModelRoamingKey.of(row.sourceRevision(), id.toString()) == ClientRoamingKeys.keyFor(id),
            "catalog address, stable model ID, config revision and roaming namespace survive for " + row.name());
        var info = ClientModelMetadataRegistry.get(id);
        check(info != null && info.matchesSearch("en_us", "@mira") && info.authors.size() == 1
            && "Artist".equals(info.authors.get(0).role) && "North".equals(info.authors.get(0).contacts.get("studio")),
            "managed author metadata survives for " + row.name());
        check(!OpenYsmModelSyncClient.pendingLocalThumbnail(row.key())
            && OpenYsmModelSyncClient.localThumbnail(row.key()) == null,
            "a managed model without a button offers no embedded thumbnail for " + row.name());
    }

    private static boolean noAssetRequests() {
        return REQUESTS.isEmpty() && PICTURES.isEmpty() && CANCELLED.isEmpty() && LEGACY.get() == 0;
    }

    /** ClientPreviewGenerator.java:256-284. A local thumbnail comes from the bound representation. */
    private static PreviewStore.Embedded verifyLocalThumbnail(Row row, MxcContainer source) throws IOException {
        var thumbnail = OpenYsmModelSyncClient.localThumbnail(row.key());
        check(thumbnail != null && Arrays.equals(source.storedVerified("thumb-button"), thumbnail.read()),
            "the exact server preview key opens the local button thumbnail");
        return thumbnail;
    }

    /** RemoteCatalogActivation.java:195-222. Name and 1.7 cache hash alone cannot select a representation. */
    private static void verifyLocalMisses(Identity id) throws Exception {
        var other = (id.containerId().startsWith("0") ? "1" : "0") + id.containerId().substring(1);
        int session = 115;
        for (var mismatch : List.of(new Identity("Fixture/Other@1.2.3", id.containerId(), id.prefixLength()),
            new Identity(id.modelId(), other, id.prefixLength()),
            new Identity(id.modelId(), id.containerId(), id.prefixLength() + 1))) {
            var row = new Row("library_copy", FOLDER + 14, mismatch);
            startCatalog(session++, row);
            awaitClient(() -> !REQUESTS.isEmpty() || !OpenYsmModelSyncClient.isSyncInProgress(),
                "nonmatching local representation");
            var page = REQUESTS.poll();
            check(page != null && page.prefixes().equals(List.of(new MxcAssetPacket.Prefix(row.key(), mismatch)))
                && noAssetRequests(), "an inexact local candidate needs the advertised remote prefix");
            ClientMxcTransfers.receive(null, Part.failure(page.id()));
            completeCatalog(1, 0, 0);
            check(!ClientModelManager.hasModelContent(row.id()) && noAssetRequests(),
                "a refused remote prefix cannot make a same-name local mismatch usable");
        }
    }

    /** FileChunkDataSource.java:86-149. After activation each selected chunk is verified on its own read. */
    private static void verifyBrokenSource(Row row, Path directory, Semaphore slots, int permits) throws Exception {
        try {
            var thumbnail = OpenYsmModelSyncClient.localThumbnail(row.key());
            check(thumbnail != null, "an admitted local source remains the owner of its thumbnail");
            thumbnail.read();
            throw new AssertionError("Invalid local thumbnail was readable for " + row.name());
        } catch (IOException expected) {
            check(noAssetRequests(), "a bad local thumbnail cannot trigger a remote replacement");
        }
        var icon = requestImage(row.id(), Kind.MODEL_ICON, 0);
        awaitClient(icon::isDone, "failed local image read");
        check(icon.isCompletedExceptionally() && noAssetRequests(), "the local image fails without a network retry");
        check(OpenYsmModelSyncClient.requestModelCache(row.id()), "the live local entry accepts a runtime demand");
        await(() -> slots.availablePermits() == permits, "failed local runtime read releases its slot");
        check(CLIENT.isEmpty() && !ClientModelManager.hasReloadableClientCache(row.id())
            && !Files.exists(row.cache(directory)) && noAssetRequests(),
            "a changed or missing local model cannot publish, create a v32 file or fall back to a download");
    }

    /** RemoteCatalogActivation.java:104-169,195-222. Exercise a page refusal after partial publication. */
    private static void mixedActivation(MxcContainer source, Identity identity) throws Exception {
        var a = new Row("catalog_a", FOLDER + 1, identity);
        var b = new Row("catalog_b", FOLDER + 2, identity);
        var corrupt = new Row("catalog_bad", FOLDER + 3,
            new Identity(identity.modelId(), "01".repeat(32), identity.prefixLength()));
        var refused = new Row("catalog_refused", FOLDER + 4,
            new Identity(identity.modelId(), "ff".repeat(32), MxcAssetPacket.MAX_BYTES));
        var denied = new Row("catalog_denied", FOLDER + 5,
            new Identity(identity.modelId(), "02".repeat(32), identity.prefixLength()));
        if (NativeLoader.moduleUsable("cache_index")) {
            GlobalCache.initialize(DirectoryAccess.ensureDirectory(Path.of("shared").toAbsolutePath()));
            check(GlobalCache.enabled() || !NativeLoader.moduleUsable("cache_index"),
                "current cache index opens the fixture's isolated root");
        }

        ClientModelAccess.update(List.of(denied.name()), List.of(), true);
        startCatalog(105, refused, a, corrupt, b, denied);
        awaitClient(() -> !REQUESTS.isEmpty(), "first multi-prefix page");
        var first = REQUESTS.remove();
        check(first.chunks().isEmpty() && first.prefixes().size() == 2 && REQUESTS.isEmpty()
            && first.prefixes().stream().filter(p -> p.identity().equals(identity)).count() == 1
            && first.prefixes().stream().anyMatch(p -> p.identity().equals(corrupt.identity())),
            "two OpenYSM hashes share one prefix, a denied row never enters the request");
        int good = first.prefixes().get(0).identity().equals(identity) ? 0 : 1;
        var prefix = source.metadataPrefix();
        sendRanges(first, good, prefix);
        check(CLIENT.isEmpty() && REQUESTS.isEmpty() && !ClientModelManager.hasModelContent(a.id()),
            "one member cannot finish a page");
        var damaged = prefix.clone();
        damaged[0] ^= 1;
        sendRanges(first, 1 - good, damaged);
        await(() -> !REQUESTS.isEmpty(), "second metadata page");
        var last = REQUESTS.remove();
        check(last.prefixes().size() == 1 && last.identity().equals(refused.identity())
            && last.id() > first.id() && OpenYsmModelSyncClient.pendingRegistrationsForTest() == 2,
            "a corrupt member leaves both valid client publications queued");
        ClientMxcTransfers.receive(null, Part.failure(last.id()));
        await(OpenYsmModelSyncClient::cacheProcessingCompleteForTest, "refused page settled");
        check(OpenYsmModelSyncClient.isSyncInProgress() && !ClientModelManager.hasModelContent(a.id()),
            "a later refusal cannot send feedback before queued publications");
        completeCatalog(5, 2, 0);
        verifyCatalog(a);
        verifyCatalog(b);
        var failures = OpenYsmModelSyncClient.activationFailures();
        check(failures.size() == 2 && failures.stream().anyMatch(f -> f.modelId().equals(corrupt.id()))
            && failures.stream().anyMatch(f -> f.modelId().equals(refused.id()))
            && !OpenYsmModelSyncClient.isRemoteModel(corrupt.id())
            && !OpenYsmModelSyncClient.requestModelCache(refused.id())
            && OpenYsmModelSyncClient.presentationIdentity(denied.id()) == null
            && !ClientModelManager.hasModelContent(corrupt.id()) && REQUESTS.isEmpty(),
            "failed rows have isolated failure cards, and no new demand can bypass activation");
        ClientModelAccess.clear();

        var mismatch = new Row("catalog_mismatch", FOLDER + 6,
            new Identity(identity.modelId(), identity.containerId(), identity.prefixLength() + 1));
        var twin = new Row("catalog_twin", FOLDER + 7, identity);
        startCatalog(106, mismatch, twin);
        completeCatalog(2, 0, 0);
        check(OpenYsmModelSyncClient.activationFailures().size() == 2 && REQUESTS.isEmpty(),
            "conflicting length declarations for one container are refused before probing");

        var suspended = new Row("catalog_suspended", FOLDER + 8, corrupt.identity());
        startCatalog(107, suspended);
        awaitClient(() -> !REQUESTS.isEmpty(), "reset fixture metadata page");
        var pending = REQUESTS.remove();
        OpenYsmModelSyncClient.resetConnectionState();
        check(Long.valueOf(pending.id()).equals(CANCELLED.poll()) && CANCELLED.isEmpty()
            && !OpenYsmModelSyncClient.isRemoteModel(suspended.id()) && !OpenYsmModelSyncClient.isSyncInProgress(),
            "reset of an unfinished handshake retires its page even without disconnection");
        // ClientAssetTransfer.java:414-432. A 1.7 legacy offer can supersede an MXC catalog
        // without disconnecting. No range has arrived, so the idle timer cannot retire this page.
        startCatalog(120, suspended);
        awaitClient(() -> !REQUESTS.isEmpty(), "generation change while awaiting first range");
        var superseded = REQUESTS.remove();
        var advance = ClientModelManager.class.getDeclaredMethod("beginCatalogGeneration");
        advance.setAccessible(true);
        advance.invoke(null);
        OpenYsmModelSyncClient.tickOnDemandDownloads(0L);
        check(Long.valueOf(superseded.id()).equals(CANCELLED.poll()) && CANCELLED.isEmpty()
            && !OpenYsmModelSyncClient.isSyncInProgress() && ClientMxcTransfers.channel(null) == null,
            "an older generation is cancelled even before its first range");
        if (GlobalCache.enabled()) {
            check(RemoteModelStore.probeMetadata(identity.modelId(), identity.containerId()).isPresent()
                && RemoteModelStore.probeMetadata(identity.modelId(), corrupt.identity().containerId()).isEmpty(),
                "SQLite retains only the fully verified prefix");
            startCatalog(108, twin);
            completeCatalog(1, 1, 0);
            verifyCatalog(twin);
            check(!ClientModelManager.hasReloadableClientCache(twin.id()) && REQUESTS.isEmpty(),
                "a verified prefix activates a new path without fetching a prefix or creating a full cache");
            startCatalog(109, mismatch);
            completeCatalog(1, 0, 0);
            check(OpenYsmModelSyncClient.activationFailures().size() == 1 && REQUESTS.isEmpty(),
                "a locally verified prefix must match the new publication's exact length");
        }
    }

    /** ClientAssetRepository.java:523-555,842-882. Match selectors to exact presentation chunks. */
    private static void presentationRounds(MxcContainer source, Identity identity, Semaphore slots, int permits)
        throws Exception {
        var absent = requestImage(Kind.AUTHOR_AVATAR, 0);
        awaitClient(absent::isDone, "undeclared avatar");
        check(absent.join() == null && PICTURES.isEmpty() && REQUESTS.isEmpty(),
            "an author without an avatar consumes neither a metadata nor an image request");
        verifyImage(source, identity, Kind.AUTHOR_AVATAR, 1, 0xff00bb11);
        verifyImage(source, identity, Kind.MODEL_ICON, 0, 0xff001111);

        var corrupted = requestImage(Kind.GUI_BACKGROUND, 0);
        var original = nextPicture();
        respond(source, identity, original, true);
        awaitClient(corrupted::isDone, "corrupt presentation");
        check(corrupted.isCompletedExceptionally(), "a substituted GUI image cannot be published");

        var retired = requestImage(Kind.GUI_FOREGROUND, 0);
        var old = nextPicture();
        OpenYsmModelSyncClient.clearProjectionsForTest();
        startCatalog(104, new Row(NAME, INFO.getHash1(), identity));
        completeCatalog(1, 1, 1);
        respond(source, identity, old, false);
        awaitClient(retired::isDone, "retired image");
        check(retired.isCompletedExceptionally() || retired.join() == null,
            "late image data cannot survive catalog replacement even when the identity is unchanged");

        // The v32 cache hit has no MXC prefix. Two visible selectors share the same metadata read.
        var first = requestImage(Kind.MODEL_ICON, 0);
        var last = requestImage(Kind.GUI_BACKGROUND, 0);
        var shared = nextPage(identity);
        try (var binding = new ModelTargetRetention.Binding()) {
            binding.bind(MODEL);
            check(OpenYsmModelSyncClient.requestModelCache(MODEL, true) && noAssetRequests()
                && slots.availablePermits() == permits - 1, "a live target can join an image's pending prefix");
        }
        OpenYsmModelSyncClient.tickOnDemandDownloads(0L);
        check(slots.availablePermits() == permits && noAssetRequests() && !first.isDone() && !last.isDone(),
            "withdrawing the target returns its permit and keeps the image readers");
        check(shared.chunks().isEmpty() && first.cancel(false) && CANCELLED.isEmpty(),
            "retiring one image keeps the shared metadata request");
        check(last.cancel(false) && Long.valueOf(shared.id()).equals(CANCELLED.poll()) && REQUESTS.isEmpty(),
            "retiring the last image cancels exactly one shared request");
        ClientMxcTransfers.receive(null, Part.failure(shared.id()));

        var revoked = requestImage(Kind.MODEL_ICON, 0);
        var withheld = nextPage(identity);
        ClientModelAccess.update(List.of(NAME), List.of(), true);
        OpenYsmModelSyncClient.tickOnDemandDownloads(0L);
        check(Long.valueOf(withheld.id()).equals(CANCELLED.poll()) && noAssetRequests()
            && revoked.isCompletedExceptionally(), "strict revocation also retires a remaining prefix reader");
        ClientModelAccess.clear();

        // Request just the metadata for the next image. It must not re-download the runtime model.
        var foreground = requestImage(Kind.GUI_FOREGROUND, 0);
        awaitClient(() -> !REQUESTS.isEmpty(), "new catalog image metadata");
        var metadata = nextPage(identity);
        check(metadata.chunks().isEmpty() && PICTURES.isEmpty(), "hot image lookup requests only a fresh prefix");
        sendRanges(metadata, 0, source.metadataPrefix());
        respond(source, identity, nextPicture(), false);
        imageColor(foreground, 0xffbb1100);
        verifyImage(source, identity, Kind.GUI_BACKGROUND, 0, 0xff1100bb);
        check(REQUESTS.isEmpty() && PICTURES.isEmpty() && LEGACY.get() == 0, "metadata is reused across image roles");
    }

    private static CompletableFuture<RawImage> requestImage(Kind kind, int index) {
        return requestImage(MODEL, kind, index);
    }

    private static CompletableFuture<RawImage> requestImage(ResourceLocation model, Kind kind, int index) {
        var result = OpenYsmModelSyncClient.requestPresentation(model, kind, index);
        check(result != null, "direct MXC accepts the " + kind + " request");
        return result;
    }

    private static void verifyImage(MxcContainer source, Identity identity, Kind kind, int index, int color)
        throws Exception {
        var image = requestImage(kind, index);
        respond(source, identity, nextPicture(), false);
        imageColor(image, color);
    }

    private static void imageColor(CompletableFuture<RawImage> result, int color) throws Exception {
        awaitClient(result::isDone, "image verification");
        var raw = result.join();
        check(raw != null && raw.width == 1 && raw.height == 1
            && ImageIO.read(new ByteArrayInputStream(raw.data)).getRGB(0, 0) == color,
            "the selected role and original author index resolve to the right pixels");
    }

    private static Picture nextPicture() throws Exception {
        awaitClient(() -> !PICTURES.isEmpty() || !REQUESTS.isEmpty(), "presentation request");
        check(REQUESTS.isEmpty() && PICTURES.size() == 1, "resident metadata resolves one presentation directly");
        return PICTURES.remove();
    }

    /** Use the real page codecs. The server resolves offsets and lengths from its own container. */
    private static void respond(MxcContainer source, Identity identity, Picture picture, boolean corrupt)
        throws IOException {
        var page = new PresentationPacket.Page(++imagePage, List.of(new PresentationPacket.Member(0, picture.icon())));
        var buffer = Unpooled.buffer();
        try {
            new PresentationPacket.Serverbound(page).toBytes(buffer);
            var request = new PresentationPacket.Serverbound();
            request.fromBytes(buffer);
            var member = request.page().members().get(0);
            var icon = member.icon();
            check(icon.model().equals(KEY) && icon.identity().equals(identity)
                && MxcPresentation.declared(source, icon.chunk().name()), "wire icon is a declared catalog image");
            var data = source.storedForTransfer(icon.chunk());
            if (corrupt) {
                var other = image("different", 0xff2200bb).data;
                check(other.length == data.length && !Arrays.equals(other, data),
                    "corruption fixture is another well-formed PNG of the same size");
                data = other;
            }
            var reply = new PresentationPacket.Part(page.id(), member.key(), 0, true,
                PresentationPacket.Delivery.DATA, false, data);
            new PresentationPacket.Clientbound(reply).toBytes(buffer.clear());
            var response = new PresentationPacket.Clientbound();
            response.fromBytes(buffer);
            picture.content().complete(response.part().bytes());
        } finally {
            buffer.release();
        }
    }

    private static Page begin(Identity identity) throws Exception {
        check(OpenYsmModelSyncClient.requestModelCache(MODEL)
            && OpenYsmModelSyncClient.requestModelCache(ModelIdUtil.getMainId(MODEL)),
            "body and sub-model requests share a demand");
        var page = nextPage(identity);
        check(!page.chunks().isEmpty() && page.prefixes().isEmpty() && REQUESTS.isEmpty(),
            "first demand uses the activated prefix and asks only for runtime chunks");
        return page;
    }

    private static Page nextPage(Identity identity) throws Exception {
        return nextPage(KEY, identity);
    }

    private static Page nextPage(PreviewKey key, Identity identity) throws Exception {
        await(() -> !REQUESTS.isEmpty(), "asset page");
        var page = REQUESTS.remove();
        check(page.key().equals(key) && page.identity().equals(identity), "page carries both catalog and MXC identity");
        return page;
    }

    private static void sendRanges(Page page, int slot, byte[] bytes) {
        sendRanges(page, slot, bytes, piece -> ClientMxcTransfers.receive(null, piece));
    }

    private static void sendRanges(Page page, int slot, byte[] bytes, Consumer<Part> sink) {
        int end = bytes.length;
        while (end > 0) {
            int offset = Math.max(0, end - Math.min(MxcAssetPacket.FRAGMENT_BYTES, Math.max(1, bytes.length / 2)));
            var piece = new Part(page.id(), slot, offset, end == bytes.length, Arrays.copyOfRange(bytes, offset, end));
            sink.accept(piece);
            if (offset > 0) sink.accept(piece);
            end = offset;
        }
    }

    private static void sendBody(MxcContainer source, Page body, boolean corrupt) throws IOException {
        for (int i = body.chunks().size() - 1; i >= 0; i--) {
            var bytes = source.storedForTransfer(body.chunks().get(i));
            if (corrupt && i == 0) bytes[0] ^= 1;
            sendRanges(body, i, bytes);
            if (i > 0) check(CLIENT.isEmpty(), "incomplete chunk page holds publication for " + i);
        }
    }

    private static void verifyPublished(MxcContainer source, Row row, Path file) throws Exception {
        var model = row.id();
        check(ClientModelManager.hasModelContent(model) && ClientModelManager.hasReloadableClientCache(model)
            && row.address().equals(ModelIdentities.location(model)),
            "published model retains its catalog address and cache");
        byte[] encoded = YSMClientCache.readVerifiedFileContent(file.toFile(), row.hash(), INFO.getHash2());
        byte[] clear = OpenYsmModelSyncClient.readClientCacheToClearBytes(encoded);
        check(clear != null && !Arrays.equals(clear, encoded) && Arrays.equals(clear, YsmCrypt.read(encoded, CLIENT_KEY)),
            "the verified local v32 cache reopens with the advertised client key after feedback");
        var raw = ClientModelManager.loadRawModelFromCache(ModelIdUtil.getMainId(model));
        var expected = (row.sourceRevision() == null ? MxcModelReader.read(source) : MxcModelReader.readManaged(source))
            .mainEntity;
        check(raw != null && raw.mainEntity.mainModel != null && raw.mainEntity.armModel != null
            && raw.mainEntity.mainModel.bones.size() == expected.mainModel.bones.size()
            && raw.mainEntity.textures.keySet().equals(expected.textures.keySet())
            && Arrays.equals(raw.mainEntity.textures.values().iterator().next().data,
                expected.textures.values().iterator().next().data),
            "the eviction and audio reload path preserves body, arm and exact skin bytes");
        if (row.sourceRevision() != null) {
            check(raw.formatVersion == 32 && row.sourceRevision().equals(raw.properties.sha256)
                && row.identity().modelId().equals(raw.properties.stableModelId),
                "reopened v32 preserves the source revision and stable model ID for " + row.name());
            verifyManagedRevision(row);
        }
    }

    private static Field field(String name) throws ReflectiveOperationException {
        var field = OpenYsmModelSyncClient.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static byte[] bytes(int seed) {
        byte[] data = new byte[56];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static void await(BooleanSupplier done, String phase) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("Timed out waiting for " + phase);
            Thread.sleep(5L);
        }
    }

    private static void awaitClient(BooleanSupplier done, String phase) throws InterruptedException {
        await(() -> {
            Runnable task;
            while ((task = CLIENT.poll()) != null) task.run();
            return done.getAsBoolean();
        }, phase);
    }

    private static void check(boolean ok, String phase) {
        if (!ok) throw new AssertionError(phase);
        passed++;
    }
}
