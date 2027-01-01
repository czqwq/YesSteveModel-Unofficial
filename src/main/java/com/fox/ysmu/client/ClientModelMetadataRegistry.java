package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.Language;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.client.texture.CustomTextureManager;
import com.fox.ysmu.client.texture.OuterFileTexture;
import com.fox.ysmu.client.texture.TextureHolder;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.mxc.MxcPresentation;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawImage;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;
import com.google.common.collect.Maps;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import software.bernie.geckolib3.geo.raw.pojo.ExtraInfo;

/**
 * Model metadata the model information screen shows: the name, tips and license from a model's geometry, plus its
 * authors with - when the sync channel carried them - their avatars.
 * <p>
 * Two sources feed it, and the richer one wins. Every model that reaches the client carries an {@code extra_info}
 * block inside its geometry, which has names but no avatars and no roles (they are already folded into one string).
 * The OpenYSM binary sync payload additionally carries the structured author list, including the avatar images the
 * {@code ysm.json} manifest points at ({@code "avatar": "avatar/zljjxmm.png"}), which is what upstream renders in its
 * model information screen. {@link #acceptStructuredAuthors} therefore replaces the flat list.
 * <p>
 * Avatar uploads happen on the client thread and are deferred until an author page draws the tile (评审 07); the
 * registry is client-only state that lives as long as the models do (see
 * {@code ClientModelManager.clearRuntimeModelCaches}).
 */
@SideOnly(Side.CLIENT)
public final class ClientModelMetadataRegistry {

    /** One author as the information screen renders it. */
    public static final class Author {

        public final String name;
        public final String role;
        public final String comment;
        public final Map<String, String> contacts;
        /** Uploaded avatar texture, or {@code null} when the model carries no avatar image. */
        public ResourceLocation avatar;
        /** Only structured authors can supply an avatar. Both lists may omit blank names from the visible row. */
        private final ResourceLocation avatarOwner;
        private final int sourceIndex;
        private final RawImage avatarImage;
        private WeakReference<Object> remoteOwner;
        private CompletableFuture<RawImage> source;
        private CompletableFuture<BufferedImage> prepared;
        private WeakReference<OuterFileTexture> resident;
        private TextureHolder holder;
        private boolean avatarAttempted;
        private boolean avatarDisplayed;

        public Author(String name, String role, String comment, Map<String, String> contacts) {
            this(name, role, comment, contacts, null, -1, null);
        }

        private Author(String name, String role, String comment, Map<String, String> contacts, ResourceLocation owner,
            int index, RawImage avatarImage) {
            this.name = name == null ? "" : name;
            this.role = role == null ? "" : role;
            this.comment = comment == null ? "" : comment;
            this.contacts = contacts == null ? Collections.emptyMap() : contacts;
            this.avatarOwner = owner;
            this.sourceIndex = index;
            this.avatarImage = avatarImage;
        }

        /** ModelInfoScreen.java:100-118. The manifest index exists even before the avatar bytes arrive. */
        public int avatarIndex() {
            return avatarOwner == null ? -1 : sourceIndex;
        }

        /** LanguageManager.java:16-18. Use the unfiltered author's index for all fields and contacts. */
        public String key(int visibleIndex, String field) {
            return "metadata.authors." + (sourceIndex < 0 ? visibleIndex : sourceIndex) + "." + field;
        }

        /** PageImages.java:235-245. Rebuilding the widgets after a resize preserves the image's first delivery. */
        public void recordAvatarDelivery() {
            if (avatarDisplayed || avatar == null) return;
            avatarDisplayed = true;
            var container = ClientModelManager.remoteContainer(avatarOwner);
            if (container != null) GlobalCache.recordUsage(container);
        }
    }

    /** What the information screen needs for one model. */
    public static final class Metadata {

        public String name = "";
        public String tips = "";
        public String license = "";
        public final List<Author> authors = new ArrayList<>();
        private int revision;

        /**
         * The model's language tables, locale to key/value, exactly as its pack's {@code lang/*.json} declare them
         * ({@code ModelData#getLanguageFiles}). Empty when the model declares none, which is also what every payload
         * that arrived over a channel predating the field carries.
         */
        public final Map<String, Map<String, String>> languageFiles = new LinkedHashMap<>();

        /** ModelInfoScreen.java:154-163. This port publishes one model's metadata in several steps. */
        public int revision() {
            return revision;
        }

        /**
         * A key resolved for a display locale, using upstream's exact lookup: the requested locale, else
         * {@code en_us} ({@code format/schema/model/views/ModelInfoView.java:95-102} {@code translate} tries the
         * locale and then {@code en_us}; {@code :104-111} is the single-table lookup underneath it).
         *
         * @return the value, or {@code null} when neither table declares the key
         */
        @Nullable
        public String localized(String key, String locale) {
            String value = localizedIn(key, locale);
            return value != null ? value : localizedIn(key, "en_us");
        }

        // ModelInfoView.java:96-108. translateOr picks the English table only when the locale is absent,
        // whereas config controls using translateWithEnglishFallback may fall back on individual keys.
        public String localizedOr(String key, String locale, String fallback) {
            var table = languageFiles.get(locale);
            if (table == null) table = languageFiles.get("en_us");
            String translated = table == null ? null : table.get(key);
            return translated == null ? fallback : translated;
        }

        /** CatalogBrowserState.java:110-150. The caller has already normalized the query. */
        public boolean matchesSearch(String locale, String query) {
            boolean authorOnly = query.startsWith("@");
            if (!authorOnly && (localizedOr("metadata.name", locale, name).toLowerCase(Locale.ENGLISH)
                .contains(query)
                || localizedOr("metadata.tips", locale, tips).toLowerCase(Locale.ENGLISH)
                    .contains(query)))
                return true;
            String needle = authorOnly ? query.substring(1) : query;
            for (int index = 0; index < authors.size(); index++) {
                var entry = authors.get(index);
                String author = localizedOr(entry.key(index, "name"), locale, entry.name);
                if (author.toLowerCase(Locale.ENGLISH)
                    .contains(needle)) return true;
            }
            return false;
        }

        @Nullable
        private String localizedIn(String key, String locale) {
            if (key == null || locale == null) {
                return null;
            }
            Map<String, String> table = languageFiles.get(locale);
            return table == null ? null : table.get(key);
        }
    }

    private static final Map<ResourceLocation, Metadata> METADATA = Maps.newConcurrentMap();
    private static volatile int version;

    private ClientModelMetadataRegistry() {}

    /**
     * CatalogModelMetadata.java:21-24 and ModelInfoView.java:55-76 rebuild text, languages and authors from the
     * current member. On 1.7 the member is indexed first and geometry and structured authors arrive separately.
     * Retire the previous member's page images here (PageImages.java:329-342), even when the new one declares none.
     */
    static void replaceCatalogInfo(ResourceLocation modelId, @Nullable ExtraInfo extraInfo) {
        if (modelId == null) return;
        Metadata previous = METADATA.remove(modelId);
        if (previous != null) releaseAvatars(previous);
        if (extraInfo != null) {
            acceptExtraInfo(modelId, extraInfo);
        } else if (previous != null) {
            version++;
        }
    }

    /**
     * Records the text a model's geometry declares. Authors are taken from here only while nothing richer is known,
     * so a later {@link #acceptStructuredAuthors} replaces them instead of being merged with the flat names.
     */
    public static void acceptExtraInfo(ResourceLocation modelId, ExtraInfo extraInfo) {
        if (modelId == null || extraInfo == null) {
            return;
        }
        Metadata metadata = metadata(modelId);
        if (isNotBlank(extraInfo.getName())) {
            metadata.name = extraInfo.getName();
        }
        if (isNotBlank(extraInfo.getTips())) {
            metadata.tips = extraInfo.getTips();
        }
        if (isNotBlank(extraInfo.getLicense())) {
            metadata.license = extraInfo.getLicense();
        }
        if (metadata.authors.isEmpty() && extraInfo.getAuthors() != null) {
            String[] authors = extraInfo.getAuthors();
            for (int index = 0; index < authors.length; index++) {
                String author = authors[index];
                if (isNotBlank(author)) {
                    metadata.authors.add(new Author(author, "", "", Collections.emptyMap(), null, index, null));
                }
            }
        }
        metadata.revision = ++version;
    }

    /**
     * Records the structured authors of a model. Must run on the client thread.
     * <p>
     * 评审 07：这里不再立即解码/上传头像；只保存源图及其描述，等作者页真正绘制时才经
     * {@link #ensureAvatar(Author)} 上传。无 GUI 进服时头像零解码、零上传。
     * </p>
     */
    public static void acceptStructuredAuthors(ResourceLocation modelId, List<RawYsmModel.RawMetadata.Author> authors) {
        if (modelId == null || authors == null || authors.isEmpty()) {
            return;
        }
        Metadata metadata = metadata(modelId);
        List<Author> structured = new ArrayList<>(authors.size());
        for (int index = 0; index < authors.size(); index++) {
            RawYsmModel.RawMetadata.Author raw = authors.get(index);
            if (raw == null || !isNotBlank(raw.name)) {
                continue;
            }
            structured.add(new Author(raw.name, raw.role, raw.comment, raw.contacts, modelId, index, raw.avatarImage));
        }
        if (structured.isEmpty()) {
            return;
        }
        releaseAvatars(metadata);
        metadata.authors.clear();
        metadata.authors.addAll(structured);
        metadata.revision = ++version;
    }

    @FunctionalInterface
    interface PresentationSource {

        @Nullable
        CompletableFuture<RawImage> request(ResourceLocation model, MxcPresentation.Kind kind, int index);
    }

    /**
     * PageImages.java:176-225,271-305. Advance a visible slot without waiting. The client thread alone
     * registers the pixels after the worker finishes, so closing the page cannot publish stale results.
     */
    @Nullable
    public static ResourceLocation ensureAvatar(@Nullable Author author) {
        if (author == null || author.avatarOwner == null) return null;
        Object owner = author.avatarImage == null ? OpenYsmModelSyncClient.presentationIdentity(author.avatarOwner)
            : null;
        return ensureAvatar(author, owner, OpenYsmModelSyncClient::requestPresentation, ThreadTools.THREAD_POOL);
    }

    @Nullable
    static ResourceLocation ensureAvatar(@Nullable Author author, @Nullable Object owner, PresentationSource acquire,
        Executor worker) {
        if (author == null || author.avatarOwner == null) return null;
        // ClientAssetRepository.java:313-341 and PageImages.java:235-248. The same model id may have
        // a new catalog member before this page receives fresh author metadata. Never borrow the old
        // member's pending work or texture, or retain its connection through a closed page.
        if (author.avatarImage == null) {
            if (author.remoteOwner != null && (owner == null || author.remoteOwner.get() != owner)) {
                releaseAvatar(author);
                author.resident = null;
                author.remoteOwner = null;
            }
            if (owner == null) return null;
            if (author.remoteOwner == null) author.remoteOwner = new WeakReference<>(owner);
        }
        if (author.avatarAttempted && author.source == null && author.prepared == null) return author.avatar;
        try {
            if (!author.avatarAttempted) {
                Metadata current = get(author.avatarOwner);
                if (current == null || !current.authors.contains(author)) return null;
                author.avatarAttempted = true;
                var resident = author.resident == null ? null : author.resident.get();
                if (resident != null) return publish(author, resident);
                // ClientAssetRepository.java:218-226,313-337. Only a detached MXC image needs an
                // acquisition. Use the original manifest position, even when earlier names were blank.
                author.source = author.avatarImage != null ? CompletableFuture.completedFuture(author.avatarImage)
                    : acquire.request(author.avatarOwner, MxcPresentation.Kind.AUTHOR_AVATAR, author.avatarIndex());
                if (author.source == null) return null;
            }
            if (author.source != null) {
                if (!author.source.isDone()) return null;
                var image = author.source.getNow(null);
                author.source = null;
                if (image == null) return null;
                author.prepared = CompletableFuture.supplyAsync(() -> prepare(image), worker);
            }
            if (!author.prepared.isDone()) return null;
            var prepared = author.prepared;
            author.prepared = null;
            var pixels = prepared.getNow(null);
            if (pixels != null) return publish(author, new OuterFileTexture(pixels));
        } catch (RuntimeException failure) {
            author.source = null;
            author.prepared = null;
            ysmu.LOG.warn("Failed to load avatar {} of model {}", author.avatarIndex(), author.avatarOwner, failure);
        }
        return null;
    }

    // ResidentImages.java:230-257. Raw RGBA/ZTX also need their source format and dimensions.
    private static BufferedImage prepare(RawImage source) {
        try {
            return OuterFileTexture.decode(ModelImageConverter.presentationPng(source));
        } catch (IOException failure) {
            throw new CompletionException(failure);
        }
    }

    // ResidentImages.java:119-143,194-203. Borrow the manager's generated id and reuse a resident
    // during the 1.7.10 delayed release window, without retaining its decoded pixels in the catalog.
    private static ResourceLocation publish(Author author, OuterFileTexture texture) {
        author.holder = CustomTextureManager.register(texture);
        author.resident = new WeakReference<>(texture);
        author.avatar = author.holder.id();
        return author.avatar;
    }

    /** PageImages.java:123-151,329-342. Retire both the batch's source and its dependent decode. */
    public static void releaseAvatar(Author author) {
        if (author.source != null) author.source.cancel(false);
        author.source = null;
        if (author.prepared != null) author.prepared.cancel(false);
        author.prepared = null;
        if (author.holder != null) {
            var texture = author.resident.get();
            if (texture != null) CustomTextureManager.release(texture);
            author.holder = null;
        }
        author.avatar = null;
        author.avatarAttempted = false;
        author.avatarDisplayed = false;
    }

    /** Metadata for a model, or {@code null} when the client never received any. */
    public static Metadata get(ResourceLocation modelId) {
        return modelId == null ? null : METADATA.get(modelId);
    }

    /**
     * Records the language tables a model's pack declares ({@code lang/*.json}). Must run on the client thread, like
     * the rest of this registry.
     * <p>
     * The tables are kept exactly as the pack wrote them - the locale keys are its own file names ({@code zh_cn},
     * {@code en_us}) - because which locale to resolve is a display-time question: the callers pass the running locale
     * in, normalized by {@link #currentLocale()}. Upstream does the same, collecting the tables when it builds a
     * model's info view and translating a key where the card is actually drawn
     * ({@code format/schema/model/views/ModelInfoView.java:45-58,95-111}).
     */
    public static void acceptLanguageFiles(ResourceLocation modelId, Map<String, Map<String, String>> files) {
        if (modelId == null || files == null || files.isEmpty()) {
            return;
        }
        Metadata metadata = metadata(modelId);
        metadata.languageFiles.clear();
        for (Map.Entry<String, Map<String, String>> entry : files.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null
                || entry.getValue()
                    .isEmpty()) {
                continue;
            }
            metadata.languageFiles
                .put(entry.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(entry.getValue())));
        }
        metadata.revision = ++version;
    }

    /**
     * The running game locale in the form the packs name their language files: 1.7.10 reports {@code zh_CN} /
     * {@code en_US} while the files are {@code zh_cn.json} / {@code en_us.json}, so the code is lower-cased and
     * {@code '-'} folded to {@code '_'} ({@code Language.getLanguageCode():23}).
     */
    public static String currentLocale() {
        Language language = Minecraft.getMinecraft()
            .getLanguageManager()
            .getCurrentLanguage();
        return language == null ? "" : normalizeLocale(language.getLanguageCode());
    }

    /** Lower-cases a locale code and folds {@code '-'} to {@code '_'} (see {@link #currentLocale()}). */
    static String normalizeLocale(@Nullable String locale) {
        return locale == null ? ""
            : locale.toLowerCase(Locale.ROOT)
                .replace('-', '_');
    }

    /**
     * The name to draw for a model: the pack's own localized {@code metadata.name} for the running locale, else the
     * name the model's geometry declares, else the caller's leaf name.
     * <p>
     * ModelInfoView.java:96-108 resolves the model's declared name when the selected table lacks the key.
     * PlayerModelScreen.java:448-455 substitutes the path leaf if that result is blank.
     *
     * @param locale   the running locale, as produced by {@link #currentLocale()}. It is passed in rather than read
     *                 here so the resolution rule is testable without a Minecraft instance.
     * @param leafName the last resort, normally the model's file name
     */
    public static String displayName(ResourceLocation modelId, String locale, String leafName) {
        Metadata metadata = get(modelId);
        if (metadata != null) {
            String name = metadata.localizedOr("metadata.name", locale, metadata.name);
            if (isNotBlank(name)) return name;
        }
        return leafName == null ? "" : leafName;
    }

    /** RawModelAssembler.java:287-298,719-735 uses the basename without the port's image extension. */
    public static String textureName(ResourceLocation texture) {
        String name = ModelIdUtil.getSubNameFromId(texture);
        if (name == null || name.isEmpty()) name = texture.getResourcePath();
        int extension = name.lastIndexOf('.');
        return extension >= 0 ? name.substring(0, extension) : name;
    }

    /** Bumped on every change, so an open GUI can refresh instead of polling. */
    public static int version() {
        return version;
    }

    private static void releaseAvatars(Metadata metadata) {
        for (Author author : metadata.authors) releaseAvatar(author);
    }

    public static void clear() {
        for (Metadata metadata : METADATA.values()) releaseAvatars(metadata);
        METADATA.clear();
        version++;
    }

    private static Metadata metadata(ResourceLocation modelId) {
        return METADATA.computeIfAbsent(modelId, key -> new Metadata());
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.trim()
            .isEmpty();
    }
}
