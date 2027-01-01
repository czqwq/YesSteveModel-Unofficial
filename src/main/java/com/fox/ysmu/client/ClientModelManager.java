package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.network.NetworkManager;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.ResourceLocation;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.animation.AnimationDomain;
import com.fox.ysmu.client.animation.condition.ConditionManager;
import com.fox.ysmu.client.animation.controller.OpenYsmAnimationControllerRegistry;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerExpressionEvaluator;
import com.fox.ysmu.client.animation.molang.MolangInstructionExecutor;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.animation.store.AnimationBinder;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.animation.store.DefaultAnimationStores;
import com.fox.ysmu.client.animation.store.JsonAnimationBinder;
import com.fox.ysmu.client.animation.store.StructuredAnimationBinder;
import com.fox.ysmu.client.asset.AssetManager;
import com.fox.ysmu.client.asset.provider.AnimationProvider;
import com.fox.ysmu.client.audio.YSMSoundManager;
import com.fox.ysmu.client.compat.AngelicaPbrCompat;
import com.fox.ysmu.client.gui.ModelConfigRegistry;
import com.fox.ysmu.client.gui.ModelPreviewRegistry;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.client.model.AnimationInputCache;
import com.fox.ysmu.client.model.AnimationPayload;
import com.fox.ysmu.client.model.BakedGeometryCache;
import com.fox.ysmu.client.model.CustomPlayerModel;
import com.fox.ysmu.client.model.PreparedAnimations;
import com.fox.ysmu.client.model.locator.FirstPersonLocator;
import com.fox.ysmu.client.model.locator.PlayerLocator;
import com.fox.ysmu.client.model.locator.ProjectileLocator;
import com.fox.ysmu.client.model.locator.VehicleLocator;
import com.fox.ysmu.client.preview.DetachedPreviewTarget;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.client.render.ModelFailureNotifier;
import com.fox.ysmu.client.renderer.CustomPlayerRenderer;
import com.fox.ysmu.client.roaming.ClientRoamingKeys;
import com.fox.ysmu.client.sync.LocalModelLoader;
import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.client.texture.CustomTextureManager;
import com.fox.ysmu.client.texture.ModelTextureRegistry;
import com.fox.ysmu.client.texture.ModelTextureRegistry.UploadBatch;
import com.fox.ysmu.client.texture.OuterFileTexture;
import com.fox.ysmu.client.texture.TextureHolder;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.CatalogRoot;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.format.BuiltinModelIndex;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.ModelOriginVersion;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.RoamingFieldsClosure;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.YsmControllerResources;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.model.resource.mxc.MxcPresentation.Kind;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawImage;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.nativebridge.NativeFaces;
import com.fox.ysmu.nativebridge.NativeGeometry;
import com.fox.ysmu.nativebridge.NativeGeometryReader;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.RequestLoadModel;
import com.fox.ysmu.network.message.SyncModelFiles;
import com.fox.ysmu.util.GsonHelper;
import com.fox.ysmu.util.Md5Utils;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.util.UuidUtils;
import com.fox.ysmu.ysmu;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;

import it.unimi.dsi.fastutil.Pair;
import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.controller.AnimationController;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;
import software.bernie.geckolib3.file.AnimationFile;
import software.bernie.geckolib3.geo.raw.pojo.Converter;
import software.bernie.geckolib3.geo.raw.pojo.ExtraInfo;
import software.bernie.geckolib3.geo.raw.pojo.FormatVersion;
import software.bernie.geckolib3.geo.raw.pojo.RawGeoModel;
import software.bernie.geckolib3.geo.raw.tree.RawGeometryTree;
import software.bernie.geckolib3.geo.render.GeoBuilder;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoCube;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.geo.render.built.GeoQuad;
import software.bernie.geckolib3.geo.render.built.GeoVertex;
import software.bernie.geckolib3.resource.GeckoLibCache;
import software.bernie.geckolib3.util.json.JsonAnimationUtils;

public class ClientModelManager {

    public static Map<ResourceLocation, List<ResourceLocation>> MODELS = Maps.newHashMap();
    public static Map<ResourceLocation, Pair<Double, Double>> SCALE_INFO = Maps.newHashMap();
    /**
     * Whether a model declares {@code render_layers_first}: its held item and armor are drawn before the model rather
     * than after it, because the model geometry covers them otherwise. Upstream reads the same flag from the model's
     * player settings and orders its layer pass by it ({@code geckolib3/geo/GeoReplacedEntityRenderer.java:92,98,118}).
     * The port parsed the flag into {@code RawProperties#renderLayersFirst} but never consumed it anywhere under
     * {@code client/}, so the setting silently did nothing.
     */
    public static Map<ResourceLocation, Boolean> RENDER_LAYERS_FIRST = Maps.newHashMap();
    /**
     * The texture each model declares as its own default, as the full sub-model id, carried in the packed payload
     * under {@code ysm_default_texture} and read back through the geometry's properties.
     * <p>
     * Upstream's ladder for the texture that gets drawn is the requested name, then the model's own
     * {@code settings.defaultTexture} - which {@code RawModelAssembler:189-196} fills with the first declared
     * texture when the pack declares none - and only then the first entry
     * ({@code format/schema/model/ModelManifestLookup.java:10-29}). The port parsed and synced that field but the
     * client ladder put the global {@code Config.DEFAULT_MODEL_TEXTURE} in that rung, so a pack that declares a
     * default was ignored. A value that is not one of the model's own textures is skipped when it is used, which is
     * what upstream's {@code containsTexture} does.
     */
    public static Map<ResourceLocation, ResourceLocation> DECLARED_DEFAULT_TEXTURES = Maps.newHashMap();
    /**
     * Texture ids whose model art is drawn translucently, which is the port's storage for the question upstream asks
     * before it picks a render type: whether the model has a translucent vertex
     * ({@code GeoModelState#hasTranslucentVertices}, {@code com/elfmcys/ysm/geckolib3/geo/animated/GeoModelState.java
     * :73-74}). A translucent model is drawn with upstream's {@code CustomTranslucentRenderType} - blending and
     * culling - and a cutout one with {@code entityCutoutNoCull}
     * ({@code geckolib3/geo/IGeoRenderer.java:33-39}). Filled at publish from the decoded image and the built
     * geometry, and read by {@code CustomPlayerEntity#hasTranslucentVertices}.
     */
    public static Set<ResourceLocation> TRANSLUCENT_TEXTURES = Sets.newHashSet();
    public static Map<ResourceLocation, List<IChatComponent>> EXTRA_INFO = Maps.newHashMap();
    public static Map<ResourceLocation, String[]> EXTRA_ANIMATION_NAME = Maps.newHashMap();

    /**
     * The image id the parser files a pack's {@code gui_background} under ({@code YSMFolderDeserializer.loadGuiImage}).
     */
    public static final String GUI_IMAGE_BACKGROUND = "gui_background";
    /** The image id the parser files a pack's {@code gui_foreground} under. */
    public static final String GUI_IMAGE_FOREGROUND = "gui_foreground";
    /**
     * The GUI presentation images a model declares, keyed by the model id the selection screen uses and then by the
     * image's own id ({@link #GUI_IMAGE_BACKGROUND} / {@link #GUI_IMAGE_FOREGROUND}).
     * <p>
     * They are the pack's {@code gui_background} / {@code gui_foreground} (an OpenYSM-format model's
     * {@code ysm.json}), which upstream reads into the model's settings as presentation image blobs and its catalog
     * card draws behind and over the model preview
     * ({@code format/parser/ModelInfoBuilder.java:57-64}, {@code client/gui/button/CatalogCardImages.java:26-35},
     * {@code client/gui/button/CatalogModelButton.java:124-133}). They are neither model textures nor geometry, so
     * they are neither in {@link #MODELS} nor in the geometry map - see {@code ModelData#getGuiImages}.
     */
    private static final Map<ResourceLocation, Map<String, GuiImage>> GUI_IMAGES = Maps.newHashMap();
    private static final GuiImageSource GUI_IMAGE_SOURCE = new GuiImageSource(
        OpenYsmModelSyncClient::presentationIdentity,
        (model, kind) -> OpenYsmModelSyncClient.requestPresentation(model, kind, 0));

    record GuiImageSource(Function<ResourceLocation, Object> identity,
        BiFunction<ResourceLocation, Kind, CompletableFuture<RawImage>> request) {}

    /**
     * ClientAssetRepository.java:327-341,360-365. In 1.7 the local payload contains PNGs, while direct MXC
     * catalog entries can keep presentation chunks separate. Preserve an unchanged selector across model
     * replacement only for matching bytes or the same remote member incarnation.
     */
    private static void indexGuiImages(ResourceLocation modelId, Map<String, byte[]> images) {
        var previous = GUI_IMAGES.remove(modelId);
        if (previous == null && (images == null || images.isEmpty())) return;
        Map<String, GuiImage> current = new LinkedHashMap<>();
        if (images != null) {
            images.forEach((name, bytes) -> {
                if (bytes == null || bytes.length == 0) return;
                var existing = previous == null ? null : previous.get(name);
                if (existing != null && Arrays.equals(existing.bytes, bytes)) {
                    current.put(name, previous.remove(name));
                } else {
                    current.put(name, new GuiImage(bytes, null));
                }
            });
        }
        if (previous != null) {
            previous.forEach((name, image) -> {
                if (image.owner != null && !current.containsKey(name)
                    && image.ownedBy(OpenYsmModelSyncClient.presentationIdentity(modelId))) {
                    current.put(name, image);
                } else {
                    image.release();
                }
            });
        }
        if (!current.isEmpty()) GUI_IMAGES.put(modelId, current);
    }

    @Nullable
    private static GuiImage guiImage(@Nullable ResourceLocation modelId, @Nullable String imageId) {
        var images = modelId == null || imageId == null ? null : GUI_IMAGES.get(modelId);
        return images == null ? null : images.get(imageId);
    }

    // ClientAssetRepository.java:511-542,723-732,857-880. Resolve only a displayed selector. Check the
    // descriptor again before polling or borrowing a registration, including same-generation replacements.
    @Nullable
    private static GuiImage visibleGuiImage(@Nullable ResourceLocation modelId, @Nullable String imageId,
        GuiImageSource source) {
        if (modelId == null || imageId == null) return null;
        var image = guiImage(modelId, imageId);
        if (image != null && image.bytes != null) return image;
        if (!GUI_IMAGE_BACKGROUND.equals(imageId) && !GUI_IMAGE_FOREGROUND.equals(imageId)) return null;
        var owner = source.identity.apply(modelId);
        if (image != null) {
            if (image.ownedBy(owner)) return image;
            var images = GUI_IMAGES.get(modelId);
            images.remove(imageId);
            if (images.isEmpty()) GUI_IMAGES.remove(modelId);
            image.release();
        }
        if (owner == null) return null;
        image = new GuiImage(null, owner);
        GUI_IMAGES.computeIfAbsent(modelId, ignored -> new LinkedHashMap<>())
            .put(imageId, image);
        return image;
    }

    /** The declared bytes of one GUI image, or {@code null} when the model declares no such image. */
    @Nullable
    public static byte[] guiImageBytesFor(@Nullable ResourceLocation modelId, @Nullable String imageId) {
        var image = guiImage(modelId, imageId);
        return image == null ? null : image.bytes;
    }

    /**
     * Advances one visible image without blocking. Returns null when absent, still preparing or failed.
     * Catalog buttons use {@link GuiImageUse} so leaving a page also releases their registration.
     */
    @Nullable
    public static ResourceLocation guiImageTextureFor(@Nullable ResourceLocation modelId, @Nullable String imageId) {
        if (!isClientThread()) return null;
        var image = visibleGuiImage(modelId, imageId, GUI_IMAGE_SOURCE);
        return image == null ? null : image.texture(modelId, imageId, GUI_IMAGE_SOURCE);
    }

    /** PageImages.java:234-245,314-342 and ResidentImages.java:178-205. A tile owns one use per selector. */
    public static final class GuiImageUse implements AutoCloseable {

        private final ResourceLocation modelId;
        private final String imageId;
        private final GuiImageSource source;
        private GuiImage image;
        private String displayed;

        public GuiImageUse(ResourceLocation modelId, String imageId) {
            this(modelId, imageId, GUI_IMAGE_SOURCE);
        }

        GuiImageUse(ResourceLocation modelId, String imageId, GuiImageSource source) {
            this.modelId = modelId;
            this.imageId = imageId;
            this.source = source;
        }

        @Nullable
        public ResourceLocation texture() {
            if (!isClientThread()) return null;
            var current = visibleGuiImage(modelId, imageId, source);
            if (current != image) {
                close();
                image = current;
                if (image != null) ++image.uses;
            }
            return image == null ? null : image.texture(modelId, imageId, source);
        }

        public void displayed() {
            if (image == null || image.holder == null) return;
            // ClientAssetRepository.java:316-321. Equivalent PNGs can belong to distinct remote deliveries.
            var content = REGISTERED_MODEL_CONTENT.get(modelId);
            if (content == null || content.equals(displayed)) return;
            displayed = content;
            var container = remoteContainer(modelId);
            if (container != null) GlobalCache.recordUsage(container);
        }

        @Override
        public void close() {
            if (image == null) return;
            if (--image.uses == 0) image.release();
            image = null;
            displayed = null;
        }
    }

    private static void clearGuiImages() {
        GUI_IMAGES.values()
            .forEach(
                images -> images.values()
                    .forEach(GuiImage::release));
        GUI_IMAGES.clear();
    }

    /**
     * ClientAssetRepository.java:360-365,762-779. A 1.7 disconnect may run on Netty, while the page and
     * CustomTextureManager belong to the client thread. Recheck the surviving catalog on that thread so a
     * delayed callback leaves local models and a new connection's registrations intact.
     */
    private static void releaseWithdrawnGuiImages() {
        GUI_IMAGES.entrySet()
            .removeIf(entry -> {
                if (REGISTERED_MODEL_CONTENT.containsKey(entry.getKey())) return false;
                entry.getValue()
                    .values()
                    .forEach(GuiImage::release);
                return true;
            });
    }

    /**
     * ResidentImages.java:72-112,119-166,223-261 and PageImages.java:176-178,285-312. Only CPU preparation
     * crosses to the loader. The current slot alone consumes its result on the render thread, once per identity.
     * The 1.7 texture manager owns the registration through its delayed release, as for pack covers and avatars.
     */
    private static final class GuiImage {

        private final byte[] bytes;
        private final WeakReference<Object> owner;
        private int uses;
        private boolean absent;
        private boolean failed;
        private CompletableFuture<RawImage> request;
        private CompletableFuture<BufferedImage> prepared;
        private WeakReference<OuterFileTexture> resident;
        private TextureHolder holder;

        private GuiImage(@Nullable byte[] bytes, @Nullable Object owner) {
            this.bytes = bytes;
            // A card can outlive a disconnected catalog. The catalog alone owns its network descriptor.
            this.owner = owner == null ? null : new WeakReference<>(owner);
        }

        private boolean ownedBy(@Nullable Object descriptor) {
            return descriptor != null && owner != null && descriptor == owner.get();
        }

        @Nullable
        private ResourceLocation texture(ResourceLocation modelId, String imageId, GuiImageSource source) {
            if (holder != null) return holder.id();
            if (failed || absent) return null;
            try {
                if (prepared == null) {
                    var existing = resident == null ? null : resident.get();
                    if (existing != null) return publish(existing);
                    if (bytes != null) {
                        prepared = CompletableFuture.supplyAsync(() -> prepare(null), modelLoader());
                    } else {
                        // PageImages.java:197-224. Poll on the page owner so a late reply cannot start an
                        // off-page decode. A missing declaration needs neither a worker nor another request.
                        if (request == null) {
                            Kind kind = GUI_IMAGE_BACKGROUND.equals(imageId) ? Kind.GUI_BACKGROUND
                                : Kind.GUI_FOREGROUND;
                            request = source.request.apply(modelId, kind);
                        }
                        if (request != null && !request.isDone()) return null;
                        var raw = request == null ? null : request.getNow(null);
                        request = null;
                        if (raw == null) {
                            absent = true;
                            return null;
                        }
                        prepared = CompletableFuture.supplyAsync(() -> prepare(raw), modelLoader());
                    }
                }
                if (!prepared.isDone()) return null;
                var result = prepared;
                prepared = null;
                return publish(new OuterFileTexture(result.getNow(null)));
            } catch (RuntimeException failure) {
                request = null;
                failed = true;
                ysmu.LOG.warn("Failed to load YSM GUI image {} of model {}", imageId, modelId, failure);
                return null;
            }
        }

        private BufferedImage prepare(@Nullable RawImage raw) {
            try {
                return OuterFileTexture.decode(raw == null ? bytes : ModelImageConverter.presentationPng(raw));
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }

        private ResourceLocation publish(OuterFileTexture texture) {
            try {
                holder = CustomTextureManager.register(texture);
                resident = new WeakReference<>(texture);
                return holder.id();
            } catch (RuntimeException | Error failure) {
                texture.deleteGlTexture();
                throw failure;
            }
        }

        private void release() {
            // ClientAssetRepository.java:762-779. Cancel transport and CPU work independently. Remote
            // request failures belong to the page, while an undeclared selector belongs to its descriptor.
            if (request != null) request.cancel(false);
            request = null;
            if (prepared != null) prepared.cancel(false);
            prepared = null;
            if (owner != null) failed = false;
            if (holder != null) {
                var texture = resident.get();
                if (texture != null) CustomTextureManager.release(texture);
                holder = null;
            }
        }
    }

    /**
     * The projectile sub-entity ids a model declares - the {@code match} entries of its
     * {@code files.projectiles} - keyed by the model id.
     * <p>
     * A pack's arrow model is not drawn as part of the player: it replaces a vanilla entity's renderer, and the
     * renderer has to find which of the model's sub-entities answers to the entity type it is drawing (a pack's
     * {@code #arrow} covers {@code minecraft:arrow} and {@code minecraft:spectral_arrow} at once). This is that
     * lookup.
     */
    public static Map<ResourceLocation, List<String>> PROJECTILE_MODEL_IDS = Maps.newHashMap();
    /**
     * The textures belonging to a model's projectile sub-entities, as full sub-model ids.
     * <p>
     * Their ids carry both the match id and the file name ({@code <model>/projectile_<matchId>_<name>.png}), which
     * is how the renderer picks the projectile's own texture rather than one of the player's.
     */
    public static Map<ResourceLocation, List<ResourceLocation>> PROJECTILE_TEXTURE_IDS = Maps.newHashMap();
    /**
     * The key prefix a bridged projectile sub-entity uses inside a {@link ModelData} payload.
     * <p>
     * Defined by {@link ModelData} rather than here, because that class is also the one that decides which payload
     * textures are the player's own ({@link ModelData#isSubEntityTextureKey}): the prefix is the classifier as well as
     * the carrier, so the two must be one definition.
     */
    public static final String PROJECTILE_KEY_PREFIX = ModelData.PROJECTILE_KEY_PREFIX;
    /** The key prefix a bridged projectile animation-controller file uses. */
    private static final String PROJECTILE_CONTROLLER_KEY_PREFIX = "projectile_ctrl_";

    /**
     * The vehicle sub-entities a model declares ({@code files.vehicles} - keyed by the model id), same shape and same
     * reason as {@link #PROJECTILE_MODEL_IDS}: a vehicle model replaces a vanilla entity's renderer, and the renderer
     * has to find which of the model's sub-entities answers to the entity type it is drawing (the built-in default
     * declares {@code minecraft:boat}, {@code minecraft:chest_boat} and {@code minecraft:minecart}).
     */
    public static Map<ResourceLocation, List<String>> VEHICLE_MODEL_IDS = Maps.newHashMap();
    /**
     * The textures belonging to a model's vehicle sub-entities, as full sub-model ids, carrying both the match id and
     * the file name ({@code <model>/vehicle_<matchId>_<name>.png}) - the same rule as
     * {@link #PROJECTILE_TEXTURE_IDS}.
     */
    public static Map<ResourceLocation, List<ResourceLocation>> VEHICLE_TEXTURE_IDS = Maps.newHashMap();
    /**
     * The key prefix a bridged vehicle sub-entity uses inside a {@link ModelData} payload; see
     * {@link #PROJECTILE_KEY_PREFIX}.
     */
    public static final String VEHICLE_KEY_PREFIX = ModelData.VEHICLE_KEY_PREFIX;
    /** The key prefix a bridged vehicle animation-controller file uses. */
    private static final String VEHICLE_CONTROLLER_KEY_PREFIX = "vehicle_ctrl_";
    public static List<String> CACHE_MD5 = Collections.synchronizedList(Lists.newArrayList());
    public static volatile byte[] PASSWORD;
    public static volatile UUID PASSWORD_UUID;
    // ── Lazy reloading from encrypted client cache ────────────────────────
    /**
     * Maps main model ID → cache file path (relative to CACHE_CLIENT) for re-reading from the encrypted client cache.
     * <p>
     * 并发：写发生在同步/解析路径（含后台解析线程），读发生在
     * {@link #loadRawModelFromCache}（{@code YSMSoundManager} 首次播放时调用），
     * 所以必须是并发 map —— 普通 HashMap 会在扩容时被并发读撕出错误结果甚至死循环。
     */
    private static final Map<ResourceLocation, String> CACHED_MODEL_MD5 = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * Main model IDs whose encrypted client cache uses the OpenYSM (YsmCrypt) format.
     * Those files are decrypted with the session client key, not the legacy password.
     */
    private static final java.util.Set<ResourceLocation> OPENYSM_CACHE_FORMAT = java.util.concurrent.ConcurrentHashMap
        .newKeySet();
    /**
     * Main model IDs whose {@link #CACHED_MODEL_MD5} entry was written by {@code LocalModelLoader} rather than by
     * the connected server. A remote payload for the same id replaces the file association (and this mark), so a
     * disconnect must not keep the remote file as if it were the local model's own cache.
     */
    private static final Set<ResourceLocation> CLIENT_LOCAL_CACHE_MODELS = ConcurrentHashMap.newKeySet();

    /**
     * Whether the model preview GUI (PlayerModelScreen) is currently open.
     * While true, all idle resource eviction (geo/anim/texture GPU + heap bytes)
     * is suppressed to prevent re-load thrash when the user briefly closes and
     * reopens the preview.
     * <p>
     * Reference {@code ClientModelManager.java:187-214}. It is only read by the
     * {@code client/asset} eviction subsystem, which is off unless
     * {@code com.fox.ysmu.Config.ENABLE_IDLE_ASSET_EVICTION} is turned on.
     */
    private static volatile boolean GUI_OPEN = false;
    /**
     * Timestamp (System.currentTimeMillis) of the last GUI close.
     * Used with {@code com.fox.ysmu.Config.GUI_POST_CLOSE_GRACE_SECONDS} to suppress eviction
     * for a grace period after the GUI closes.
     */
    private static volatile long GUI_CLOSE_TIME = 0L;

    /**
     * Called by {@link com.fox.ysmu.client.gui.PlayerModelScreen} on open/close.
     * <p>
     * Ported from the reference branch ({@code ClientModelManager.java:198-203}). It is
     * recorded unconditionally, and no behaviour follows from the flag while the eviction
     * subsystem is off.
     */
    public static void setGuiOpen(boolean open) {
        GUI_OPEN = open;
        if (!open) {
            GUI_CLOSE_TIME = System.currentTimeMillis();
        }
    }

    /**
     * Returns true if idle eviction should be suppressed right now: either the
     * GUI is currently open, or it was closed within the configured grace period.
     */
    public static boolean isIdleEvictionSuppressed() {
        if (GUI_OPEN) return true;
        long graceMs = (long) Config.GUI_POST_CLOSE_GRACE_SECONDS * 1000L;
        if (graceMs <= 0L) return false;
        return System.currentTimeMillis() - GUI_CLOSE_TIME < graceMs;
    }

    /** The built-in fallback model's path inside this mod's domain; see {@link #isDefaultModelId}. */
    private static final String BUILT_IN_DEFAULT_MODEL = "default";
    /** BuiltinModelCatalog.java:15-25,53-70. The process owns the verified, resident default across sessions. */
    private static volatile ModelData cachedBuiltinDefault;
    /** 评审 14：资源重载的后台解析任务状态；tick 只负责安装已经解析/桥接好的 ModelData。 */
    private static final AtomicBoolean DEFAULT_PREPARE_IN_FLIGHT = new AtomicBoolean();
    private static volatile ModelData pendingDefaultData;
    private static final AtomicInteger DEFAULT_PARSE_COUNT = new AtomicInteger();
    private static final AtomicInteger DEFAULT_CACHE_REUSE_COUNT = new AtomicInteger();
    private static final AtomicInteger DEFAULT_INSTALL_REQUEST_COUNT = new AtomicInteger();

    /**
     * True when {@code id} — a base id, a mainId, or any sub-model id such as
     * {@code ysmu:default/arm} — belongs to the <b>built-in fallback model</b>, the one this client materialises for
     * itself ({@code loadDefaultModel}, read from the shipped {@code builtin/default} resources) and
     * draws whenever an entity's own model is not ready.
     * <p>
     * The pinned id is a fixed one, not the configurable default: upstream's own rule is the literal built-in
     * default ({@code PublishedModelId.java:19-24}, {@code ClientModelRenderTargetManager.java:212-214})
     * and it pins exactly those leases for the process
     * ({@code RenderTargetLeaseOwnership.addRequired}). {@code Config.DEFAULT_MODEL_ID} is a different thing in
     * upstream too - the <b>selection</b> default a fresh player starts with
     * ({@code ModelSelectionService.selectDefault}) - and that model is an ordinary catalog entry which may be
     * absent. Following the config here used to protect the wrong model whenever a player set
     * {@code DefaultModelId} to something else, while the fallback the renderer actually draws
     * ({@code CustomPlayerModel#DEFAULT_MAIN_MODEL}) stayed releasable.
     * <p>
     * Used to pin the fallback's geo entries against idle eviction (it has no {@code CACHED_MODEL_MD5} entry, so a
     * released entry can never be reloaded through the lazy asset path) and its textures against the connection-level
     * release ({@code ModelTextureRegistry#clear}).
     * <p>
     * Compare the 1.7 resource path as {@link ModelIdUtil#getParentModelId} would, dropping at most
     * one final segment without allocating a temporary parent on every animation lookup.
     */
    public static boolean isDefaultModelId(ResourceLocation id) {
        if (id == null || !ysmu.MODID.equals(id.getResourceDomain())) return false;
        String path = id.getResourcePath();
        return BUILT_IN_DEFAULT_MODEL.equals(path) || path.startsWith(BUILT_IN_DEFAULT_MODEL + "/")
            && path.lastIndexOf('/') == BUILT_IN_DEFAULT_MODEL.length();
    }

    /**
     * Whether the render paths may fall back on the built-in default model; see the field's own note. {@code false}
     * means this client has no substitute to draw for a model that is not published yet, and the callers that would
     * otherwise cancel the vanilla renderer must not do so ({@code CustomPlayerRenderer#canDrawFor}).
     */
    public static boolean isFallbackAvailable() {
        return fallbackAvailable;
    }

    // ClientModelRenderTargetManager.java:550-566 completes defaultInitialization only at a terminal result.
    // Here preparation, client-tick installation and geometry publication are separate steps.
    public static boolean isFallbackInitializing() {
        if (fallbackAvailable) {
            return false;
        }
        if (DEFAULT_PREPARE_IN_FLIGHT.get() || pendingDefaultData != null) {
            return true;
        }
        ResourceLocation id = new ResourceLocation(ysmu.MODID, BUILT_IN_DEFAULT_MODEL);
        return GEOMETRY_REQUESTED.containsKey(id) && PENDING_GEOMETRY.containsKey(id)
            && !GEOMETRY_FAILED.containsKey(id);
    }

    /**
     * Whether this model's payload can be re-read from the encrypted client cache — the
     * precondition for the lazy asset eviction's reload half.
     * <p>
     * Both client-cache dialects now record their own file association: the OpenYSM path through
     * {@link #rememberOpenYsmModelCache} and the legacy encrypted path through
     * {@link #rememberLegacyModelCache}, and {@link #loadLegacyModelData} re-reads either one.
     * Registering a geometry or an animation the reload cannot restore would mean evicting it into
     * a permanent fallback to the built-in default, so this gate must stay false for any model
     * whose file association is missing.
     * <p>
     * The association is stored under the model's {@code main} id. A base model id may itself contain slashes (a
     * model inside a pack folder, {@code ysmu:local_pack/rebuild}), so the lookup asks the map for the exact key
     * first, then for the id with {@code /main} appended, and only then falls back to the parent model a true
     * sub-model id (such as {@code ysmu:model/main}) belongs to.
     */
    public static boolean hasReloadableClientCache(@Nullable ResourceLocation modelOrSubId) {
        return clientCacheKey(modelOrSubId) != null;
    }

    /**
     * Resolves the actual {@link #CACHED_MODEL_MD5} key for a base or sub-model id, or {@code null} when this client
     * has no file association. Never guesses from slashes: every candidate is checked against the map's real keys.
     */
    @Nullable
    private static ResourceLocation clientCacheKey(@Nullable ResourceLocation modelOrSubId) {
        if (modelOrSubId == null) {
            return null;
        }
        if (CACHED_MODEL_MD5.containsKey(modelOrSubId)) {
            return modelOrSubId;
        }
        ResourceLocation mainId = ModelIdUtil.getMainId(modelOrSubId);
        if (CACHED_MODEL_MD5.containsKey(mainId)) {
            return mainId;
        }
        ResourceLocation parentMainId = ModelIdUtil.getMainIdFromSubId(modelOrSubId);
        if (CACHED_MODEL_MD5.containsKey(parentMainId)) {
            return parentMainId;
        }
        return null;
    }

    /** Layout versions already reported, so an unsupported geometry format is logged once instead of 150 times. */
    private static final Map<String, Boolean> WARNED_UNSUPPORTED_LAYOUTS = Maps.newConcurrentMap();
    /**
     * Content signature of every model currently installed by {@link #registerAll}, so the same model arriving on
     * both sync channels is registered once instead of twice. Cleared together with the runtime caches it
     * describes.
     */
    private static final Map<ResourceLocation, String> REGISTERED_MODEL_CONTENT = Maps.newConcurrentMap();
    /**
     * Base model ids last registered by a connection-delivered payload. Catalogue membership alone cannot answer
     * this: a client-scanned model and a server model may share an id, and the server's payload must be withdrawn at
     * the disconnect even though the id belongs to the local catalogue. Written by {@link #registerAll} from the
     * delivery source, cleared with the payload tables.
     */
    private static final Set<ResourceLocation> CONNECTION_REGISTERED_MODELS = ConcurrentHashMap.newKeySet();

    /**
     * Animation bytes of models whose animations have been received but not yet installed, keyed by the model's
     * {@code main} id.
     * <p>
     * Animations are the largest part of a payload by a wide margin - across the reference catalog they are about
     * 28.7 MB of JSON against about 13.7 MB of geometry - and they are also the only part nothing needs in order to
     * *list* the models: the selection screen builds its tiles from {@link #MODELS}, its scales from
     * {@link #SCALE_INFO}
     * and its extra-animation wheel from {@link #EXTRA_ANIMATION_NAME}, all of which come from the geometry. So the
     * animation bytes are parked here at registration and installed by {@link #ensureAnimations} the first time
     * anything asks the engine for one of that model's animations, which is the moment the model is first drawn or
     * first played.
     * <p>
     * Upstream does the same thing per animation rather than per model: its animation set is one baked file whose
     * individual animations are read and bound on first request ({@code resource/client/AnimationStore.java}).
     * <p>
     * <b>Only the animation half is parked, not the whole {@link ModelData}.</b> The entry used to hold the payload
     * object, which also carries the geometry JSON and the texture PNGs - bytes the publish path has already consumed
     * and that nothing can re-read from here. A model that is never drawn then kept its entire payload alive (0.9-2.4
     * MB for a large pack) for a reason that belongs to the animation half alone. The animation half is what
     * {@link #registerAnimations} and {@link com.fox.ysmu.client.asset.AssetManager#registerAnim} take, so the split
     * happens at the parking site; {@link AnimationPayload} carries it because the binary channel's half is structures
     * rather than JSON bytes. See .agent/perf-audit-memory.md R7.
     * <p>
     * Concurrent, unlike the geometry parking lot: {@link #ensureAnimations} is reachable from
     * {@code EntityAnimationApi}, which a host mod may call from the server thread while the client thread is
     * rendering - on an integrated server those are two different threads in one JVM.
     */
    private static final Map<ResourceLocation, AnimationPayload> PENDING_ANIMATIONS = Maps.newConcurrentMap();
    /**
     * Animation sets already built on the loader thread, waiting for the client thread to install them.
     * <p>
     * Same shape as {@code COMPLETED_BUILDS} for geometry: the build is scheduled the first time the model is
     * actually wanted for drawing ({@link #requestAnimationPreparation}, from {@link #requestBuild}), and
     * {@link #ensureAnimations} - which runs on the client thread when the model is first drawn - installs the
     * finished files instead of paying for the parse itself. A bundle whose payload is no longer the parked one is
     * discarded (see {@link PreparedAnimations}).
     * <p>
     * The trigger is demand, not registration, and that is the same rule the geometry half follows. Parsing every
     * synced model's animation graph at registration keeps all of them resident here - a catalog can be much larger
     * than the set of models a session ever draws - and puts that work in front of the geometry builds the player is
     * waiting for. Upstream has the same shape: a render target's animations are built as part of loading that target
     * ({@code model/resource/client/render/ModelRenderTargetLoader.java:232-253}), i.e. on demand, not for the whole
     * catalog.
     */
    private static final Map<ResourceLocation, PreparedAnimations> PREPARED_ANIMATIONS = Maps.newConcurrentMap();

    /**
     * The per-model animation stores, keyed by the animation-file id an animatable answers with
     * ({@code CustomPlayerEntity#getAnimation}: the model's {@code main} id for the body and its {@code arm} id for the
     * first-person domain), or {@code null} for a model that has not been installed yet.
     *
     * <p>
     * This is upstream's ownership rule: a model's clips belong to that model's store, and a name the model does not
     * define is answered by the store's <b>fallback pointer</b> to the built-in default model's pinned store
     * ({@code tmp/YesSteveModel-dev-1.20/.../model/resource/client/PlayerModelResources.java:17-28},
     * {@code AnimationStore.java:26-33}; the fallback is the one eager, shared-by-reference set,
     * {@code DefaultAnimationRuntime.java:11,25-47}). The port used to merge the default model's {@code Animation}
     * instances into every model's file instead, which is what let one model's playback change another model's clip
     * (see {@code .agent/phase75-loop-type-carried-across-animation-files.md}); with the store, a name the model does
     * not define never enters its own map at all.
     *
     * <p>
     * Client thread only, like the engine cache it replaces: every writer ({@link #registerAnimations},
     * {@link #releaseEngineCaches}) and every reader (the engine's animation lookup, which runs on the render thread of
     * the client thread's frame) is on that thread. The default model's pinned stores in {@link DefaultAnimationStores}
     * are deliberately <b>not</b> in this map: they outlive the connection, exactly as the default's animation files
     * are
     * kept by {@link #releaseEngineCaches}.
     */
    private static final Map<ResourceLocation, AnimationStore> ANIMATION_STORES = Maps.newHashMap();

    /**
     * A thread-safe mirror of {@link #allAnimationNames()}, refreshed by the client thread whenever the store map
     * changes.
     *
     * <p>
     * Port-specific, for a 1.7.10 limitation: command tab completion runs on the integrated server's thread, while the
     * stores belong to the client thread (they are plain maps written by the render/install path). Reading them from
     * that other thread would be a data race, so the client thread publishes an immutable name set instead and the
     * completion reads that. Upstream's 1.20 command completes from server-side model metadata and has no such
     * cross-thread store read; there is no upstream shape to copy for the 1.7.10 single-JVM split.
     */
    private static volatile Set<String> INSTALLED_ANIMATION_NAMES = Collections.emptySet();

    /**
     * A thread-safe mirror of the animation-file ids that currently have a store, for the same 1.7.10 cross-thread
     * reason as {@link #INSTALLED_ANIMATION_NAMES}: {@code CustomPlayerEntity#getAnimation} asks "is my own animation
     * file installed?" from paths that are not guaranteed to be the client thread, and the answer picks the id the
     * animatable reports (its own, or the built-in default's while the model is still pending).
     */
    private static volatile Set<ResourceLocation> INSTALLED_ANIMATION_STORE_IDS = Collections.emptySet();

    /**
     * Models whose animation bundle is currently being built on the loader thread; see
     * {@link #scheduleAnimationPreparation}.
     */
    private static final Set<ResourceLocation> ANIMATION_PREPARATION_IN_FLIGHT = Collections
        .newSetFromMap(new ConcurrentHashMap<>());

    /**
     * Models whose loader-thread animation preparation threw; their install falls back to the client thread, which is
     * what this method did before preparation existed. Cleared with the parked payload (a new payload gets a new
     * attempt) and on a connection change.
     */
    private static final Set<ResourceLocation> ANIMATION_PREPARATION_FAILED = Collections
        .newSetFromMap(new ConcurrentHashMap<>());

    /**
     * Payloads whose geometry and textures have been received but not yet built, keyed by both the model id and the
     * model's {@code main} id.
     * <p>
     * Geometry is the second half of the join cost and, unlike animations, it is needed the moment a model is drawn:
     * the renderer asks the cache for the model, and the cache either has it or the model is substituted with the
     * built-in default. Building it is what {@link #ensureGeometry} arranges, on the loader thread, so that the
     * caller never waits: it queues the work and answers "not ready", and the model appears on the frame the result
     * is published by {@link #tick()}.
     */
    private static final Map<ResourceLocation, ModelData> PENDING_GEOMETRY = Maps.newConcurrentMap();
    /**
     * 评审 16：目录/模型 ID 已登记、但尚未被展示的内容。注册只建立目录投影；第一次 {@link #ensureGeometry}
     * 才把载荷放进 PENDING_GEOMETRY/PENDING_ANIMATIONS 并请求构建。未展示的模型不创建运行时几何/贴图。
     */
    private static final Map<ResourceLocation, ModelData> CATALOG_CONTENT = Maps.newConcurrentMap();
    /** 已经为目录内容 park 过动画的模型；避免未声明动画的模型每帧重复 release/defer。 */
    private static final Set<ResourceLocation> CATALOG_ANIMATIONS_ACTIVATED = ConcurrentHashMap.newKeySet();
    /** 评审 16：目录内容可从磁盘客户端缓存重建的 ID；这些 ID 的 CATALOG_CONTENT 在同步后丢弃。 */
    private static final Set<ResourceLocation> CATALOG_RELOADABLE = ConcurrentHashMap.newKeySet();
    /**
     * Catalog reloads currently owned by one task, token-stamped with the connection generation they were started
     * on. A plain set was not enough: a task from a finished round removed the marker of a newer task for the same
     * id and could add its own failure after the replacement round had already cleared it.
     */
    private static final Map<ResourceLocation, CatalogReloadTask> CATALOG_RELOADING = Maps.newConcurrentMap();
    /**
     * Per-main-model registration epoch. It is bumped whenever a registration binds a cache file (the same content
     * re-registered, a different payload, or a path change), so a reload task can prove that the model it started for
     * is still the one the manager has now. A generation alone cannot see an in-round replacement.
     */
    private static final Map<ResourceLocation, Long> REGISTRATION_EPOCH = Maps.newConcurrentMap();
    private static final Map<ResourceLocation, Throwable> CATALOG_RELOAD_FAILED = new ConcurrentHashMap<>();

    /**
     * Per-cache-path lock shared with {@code OpenYsmModelSyncClient.writeCacheAtomically}. It makes the version
     * change (atomic move) and the failure invalidation (identity check + delete) one serial operation for a path,
     * without holding the global geometry lock across file IO.
     */
    private static final ConcurrentHashMap<String, Object> CACHE_FILE_LOCKS = new ConcurrentHashMap<>();
    private static final AtomicInteger CACHE_FILE_IDENTITY_READS = new AtomicInteger();

    /** One cache file version: byte length plus a streaming content digest (SHA-256 prefix). */
    private static final class CacheFileIdentity {

        private static final CacheFileIdentity UNKNOWN = new CacheFileIdentity(-1L, 0L);

        private final long length;
        private final long contentHash;

        private CacheFileIdentity(long length, long contentHash) {
            this.length = length;
            this.contentHash = contentHash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof CacheFileIdentity)) {
                return false;
            }
            CacheFileIdentity identity = (CacheFileIdentity) other;
            return length == identity.length && contentHash == identity.contentHash;
        }

        @Override
        public int hashCode() {
            return 31 * Long.hashCode(length) + Long.hashCode(contentHash);
        }
    }

    /**
     * The per-path lock shared with {@code OpenYsmModelSyncClient.writeCacheAtomically}. Public because the sync
     * client lives in another package; the key is the normalized absolute path.
     */
    public static Object cacheFileLockFor(Path file) {
        Path normalized = file.toAbsolutePath()
            .normalize();
        return CACHE_FILE_LOCKS.computeIfAbsent(normalized.toString(), ignored -> new Object());
    }

    /**
     * Reads one cache file's version identity. Runs once per reload task or invalidation on a loader/worker thread,
     * never on every rendered frame. The digest is a SHA-256 prefix; length alone is not enough for an equal-length
     * rewrite with a restored mtime.
     */
    private static CacheFileIdentity readCacheFileIdentity(String cachePath) {
        CACHE_FILE_IDENTITY_READS.incrementAndGet();
        Path root = ServerModelManager.CACHE_CLIENT.toAbsolutePath()
            .normalize();
        Path file = root.resolve(cachePath)
            .normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            return CacheFileIdentity.UNKNOWN;
        }
        try (InputStream input = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            long length = 0L;
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                    length += read;
                }
            }
            long contentHash = ByteBuffer.wrap(digest.digest(), 0, 8)
                .getLong();
            return new CacheFileIdentity(length, contentHash);
        } catch (Exception unreadable) {
            return CacheFileIdentity.UNKNOWN;
        }
    }

    static int cacheFileIdentityReadsForTest() {
        return CACHE_FILE_IDENTITY_READS.get();
    }

    /**
     * Stage attribution for one lazily re-read catalog payload. {@code totalNanos} is the sum of the measured stages,
     * not a wall-clock span: gaps that are not instrumented (for example failure cleanup) are deliberately excluded
     * instead of being folded into a stage. An unmeasured stage stays {@code -1}.
     */
    private static final class CatalogReloadProfile {

        private final String model;
        private final long submittedAt;
        private long startedAt = -1L;
        private long identityNanos = -1L;
        private long readNanos = -1L;
        private long decryptNanos = -1L;
        private long deserializeNanos = -1L;
        private long bridgeNanos = -1L;
        private long publishNanos = -1L;
        private long bytes = -1L;
        private String source = "unknown";
        private boolean published;

        private CatalogReloadProfile(ResourceLocation modelId) {
            this.model = String.valueOf(modelId);
            this.submittedAt = System.nanoTime();
        }

        private long queueNanos() {
            return startedAt < 0L ? -1L : Math.max(0L, startedAt - submittedAt);
        }

        private long totalNanos() {
            long total = 0L;
            long[] stages = { queueNanos(), identityNanos, readNanos, decryptNanos, deserializeNanos, bridgeNanos,
                publishNanos };
            for (long stage : stages) {
                if (stage >= 0L) {
                    total += stage;
                }
            }
            return total;
        }
    }

    /** Read-only view of the last finished catalog reload, for the offline fixture. */
    record CatalogReloadProfileSnapshot(String model, String source, long queueNanos, long identityNanos,
        long readNanos, long decryptNanos, long deserializeNanos, long bridgeNanos, long publishNanos, long totalNanos,
        long bytes, String result) {}

    private static final ThreadLocal<CatalogReloadProfile> CATALOG_RELOAD_PROFILE = new ThreadLocal<>();
    @Nullable
    private static volatile CatalogReloadProfileSnapshot lastCatalogReloadProfile;

    @Nullable
    static CatalogReloadProfileSnapshot lastCatalogReloadProfileForTest() {
        return lastCatalogReloadProfile;
    }

    private static final class CatalogReloadTask {

        private final long generation;
        private final long epoch;
        private final ResourceLocation cacheKey;
        private final String cachePath;
        private final CatalogReloadProfile profile;
        /** Captured once on the loader thread, before the model is read. */
        @Nullable
        private volatile CacheFileIdentity identity;

        private CatalogReloadTask(ResourceLocation modelId, long generation, long epoch, ResourceLocation cacheKey,
            String cachePath) {
            this.generation = generation;
            this.epoch = epoch;
            this.cacheKey = cacheKey;
            this.cachePath = cachePath;
            this.profile = new CatalogReloadProfile(modelId);
        }

        private void captureIdentity() {
            if (identity != null) {
                return;
            }
            if (isLocalLegacyBinding(cacheKey)) {
                // Only cache/client files can be invalidated here. Local bakes are verified by the catalog reader.
                identity = CacheFileIdentity.UNKNOWN;
                return;
            }
            long startedAt = System.nanoTime();
            Path root = ServerModelManager.CACHE_CLIENT.toAbsolutePath()
                .normalize();
            Path file = root.resolve(cachePath)
                .normalize();
            Object lock = cacheFileLockFor(file);
            synchronized (lock) {
                if (identity == null) {
                    identity = readCacheFileIdentity(cachePath);
                }
            }
            profile.identityNanos = System.nanoTime() - startedAt;
        }
    }

    /**
     * Test seams for the catalog reload lane: a headless fixture can drive the reload task through a fence and
     * observe its ownership without touching Minecraft, GL or the real model loader.
     */
    @Nullable
    private static volatile Function<ResourceLocation, ModelData> catalogReloadLoaderForTest;
    @Nullable
    private static volatile ExecutorService catalogReloadExecutorForTest;
    @Nullable
    private static volatile ExecutorService modelLoaderForTest;
    private static final AtomicInteger CATALOG_RELOAD_COMPLETED = new AtomicInteger();

    static void installCatalogReloadHooksForTest(@Nullable Function<ResourceLocation, ModelData> loader,
        @Nullable ExecutorService executor) {
        catalogReloadLoaderForTest = loader;
        catalogReloadExecutorForTest = executor;
    }

    static void installModelLoaderForTest(@Nullable ExecutorService loader) {
        synchronized (ClientModelManager.class) {
            modelLoaderForTest = loader;
        }
    }

    static boolean catalogReloadInFlightForTest(ResourceLocation modelId) {
        return modelId != null && CATALOG_RELOADING.containsKey(modelId);
    }

    static boolean catalogReloadFailedForTest(ResourceLocation modelId) {
        return modelId != null && CATALOG_RELOAD_FAILED.containsKey(modelId);
    }

    static int catalogReloadCompletedForTest() {
        return CATALOG_RELOAD_COMPLETED.get();
    }

    @Nullable
    static ModelData catalogContentForTest(ResourceLocation modelId) {
        return modelId == null ? null : CATALOG_CONTENT.get(modelId);
    }

    @Nullable
    static Long geometryRequestGenerationForTest(ResourceLocation modelId) {
        return modelId == null ? null : GEOMETRY_REQUESTED.get(modelId);
    }

    /** Test seam: replaces the real GL upload of one texture for headless budget checks. */
    interface TextureUploadProbe {

        boolean upload(ResourceLocation modelId, String textureKey);
    }

    @Nullable
    private static volatile TextureUploadProbe textureUploadProbeForTest;
    /** Test seam: answers whether the publish may treat a built model as having main geometry. */
    @Nullable
    private static volatile Predicate<ResourceLocation> mainGeometryPresentForTest;

    static void installTextureUploadProbeForTest(@Nullable TextureUploadProbe probe) {
        textureUploadProbeForTest = probe;
    }

    static void installMainGeometryPresentForTest(@Nullable Predicate<ResourceLocation> present) {
        mainGeometryPresentForTest = present;
    }

    /** Test seam: lets a fixture make the corrupt-cache deletion throw without filesystem tricks. */
    interface CacheFileDeleter {

        boolean delete(Path file) throws IOException;
    }

    @Nullable
    private static volatile CacheFileDeleter cacheFileDeleterForTest;

    static void installCacheFileDeleterForTest(@Nullable CacheFileDeleter deleter) {
        cacheFileDeleterForTest = deleter;
    }

    private static boolean deleteCacheFile(Path file) throws IOException {
        CacheFileDeleter deleter = cacheFileDeleterForTest;
        return deleter != null ? deleter.delete(file) : Files.deleteIfExists(file);
    }

    static long inFlightCompressedBytesForTest() {
        return IN_FLIGHT_COMPRESSED_BYTES.get();
    }

    static long inFlightPixelsForTest() {
        return IN_FLIGHT_PIXELS.get();
    }

    static int outstandingBuildsForTest() {
        return OUTSTANDING_BUILDS.get();
    }

    static int completedBuildsForTest() {
        return COMPLETED_BUILDS.size();
    }

    static int pendingTextureUploadsForTest() {
        return PENDING_TEXTURE_UPLOADS.size();
    }

    /** Creates a finished build with a reserved lease, as if the loader had just handed it to the client thread. */
    static Object reserveBuiltModelForTest(ResourceLocation modelId, Map<String, byte[]> textures,
        Map<String, BufferedImage> images, ModelData data, long generation, long compressedBytes, long pixels) {
        BuildBudgetLease lease = new BuildBudgetLease(compressedBytes, pixels);
        return new BuiltModel(
            modelId,
            new ArrayList<>(),
            textures,
            images,
            new LinkedHashMap<>(),
            data,
            generation,
            lease);
    }

    static void enqueueCompletedBuildForTest(Object built) {
        if (built instanceof BuiltModel) {
            COMPLETED_BUILDS.add((BuiltModel) built);
        }
    }

    /** Test seam: parks a payload without scheduling a loader task (publish needs the identity match). */
    static void parkGeometryForTest(ModelData data) {
        if (data != null) {
            PENDING_GEOMETRY.put(getModelId(data), data);
        }
    }

    static void requestBuildForTest(ModelData data, boolean urgent) {
        // Budget-only fixtures omit geometry. Match ensureGeometry's ownership precondition.
        PENDING_GEOMETRY.putIfAbsent(getModelId(data), data);
        requestBuild(data, urgent);
    }

    /** Test seam for the two queue-clearing paths; also used by clearRuntimeModelCaches. */
    static void clearBuildQueuesForTest() {
        releaseCompletedBuilds();
        releasePendingTextureUploads();
    }

    @Nullable
    private static volatile Runnable rawCacheReadFenceForTest;

    static void installRawCacheReadFenceForTest(@Nullable Runnable fence) {
        rawCacheReadFenceForTest = fence;
    }

    private static void passRawCacheReadFenceForTest() {
        Runnable fence = rawCacheReadFenceForTest;
        if (fence != null) {
            fence.run();
        }
    }

    /**
     * Models whose geometry and textures are installed and drawable. Read from the render path, written by the tick.
     */
    private static final Set<ResourceLocation> GEOMETRY_READY = ConcurrentHashMap.newKeySet();

    /**
     * Models already handed to the loader, so one model is not built twice while its first build is in flight. The
     * value is the connection generation that requested it: a build from an ended connection must not remove the
     * request marker a replacement round has already set for the same id.
     */
    private static final Map<ResourceLocation, Long> GEOMETRY_REQUESTED = Maps.newConcurrentMap();

    /**
     * Builds finished on the loader thread and waiting to be installed.
     * <p>
     * Writing the result into the engine's caches and uploading its textures both have to happen on the client
     * thread, so the loader only produces objects and this queue carries them across. It is unbounded in principle
     * and bounded in practice by the number of models a server can send, which the sync layer already limits.
     */
    private static final Queue<BuiltModel> COMPLETED_BUILDS = new ConcurrentLinkedQueue<>();

    /**
     * How many finished models may be installed per client tick.
     * <p>
     * Installing a model uploads its textures and hands its geometry to the engine, which is fast but not free, and
     * doing all of a large catalog in one tick is the freeze this plan exists to remove. Four per tick is upstream's
     * budget on desktop ({@code render/ModelRenderTargetCache.java:71}); at twenty ticks a second it fills a
     * thirty-three model catalog in under half a second while leaving the frame time alone.
     */
    private static final int MAX_PUBLISH_PER_TICK = 4;

    /**
     * 评审 11b：多纹理模型的 GL 上传按 tick 预算排队。单纹理模型仍同步上传（见
     * {@link #publishBuiltModelChecked}），所以“模型只有一张皮肤”的常见路径不增加一帧延迟；多纹理模型把
     * 上传拆到后续 tick，避免一个模型的所有大图在同一次发布里占满一帧。像素预算按解码后的尺寸计，避免
     * 两张 2048² 在同一个 tick 上传；计数预算保证小图不会拖太多 tick。
     */
    private static final int MAX_TEXTURE_UPLOADS_PER_TICK = 2;
    private static final long MAX_TEXTURE_UPLOAD_PIXELS_PER_TICK = 4L * 1024 * 1024;
    /**
     * Only multi-texture models above this decoded-pixel total are batched. The built-in corpus' 6×512² models
     * upload in one tick with no measurable p99 cost, so queueing them would only add a first-draw delay; the
     * budget is for the large multi-skin packs where the same tick can otherwise carry several 2048²/4096² uploads.
     */
    private static final long MIN_BATCHED_TEXTURE_PIXELS = 8L * 1024 * 1024;
    /** 队列里最多挂多少个模型；满了就先暂停发布，避免已发布几何的模型把解码图无限期留在堆里。 */
    private static final int MAX_PENDING_TEXTURE_MODELS = 8;
    /**
     * Build sub-stage timing, opt-in and diagnostics-only. Enable with {@code -Dysmu.perf.buildStages=true},
     * {@code YSMU_PERF_BUILD_STAGES=1} or {@code Config.DEBUG_MODEL_LOAD}; off by default so a normal client emits
     * nothing. The env var is read once because it cannot change at runtime, while the property/Config are consulted
     * per build so a config toggle takes effect without a restart.
     */
    private static final String BUILD_STAGES_PROPERTY = "ysmu.perf.buildStages";
    private static final boolean BUILD_STAGES_ENV_ENABLED = "1".equals(System.getenv("YSMU_PERF_BUILD_STAGES"));
    /** Client thread only: publishBuiltModelChecked enqueues, tick drains. */
    private static final Deque<PendingTextureUpload> PENDING_TEXTURE_UPLOADS = new ArrayDeque<>();

    /**
     * How far the loader may run ahead of the publisher, derived from the publish budget rather than chosen: four
     * ticks of slack, so the loader never idles waiting for the publisher, while a finished build's decoded textures
     * cannot accumulate without bound. See {@link #requestBuild}, which rejects transiently at this limit.
     */
    private static final int MAX_COMPLETED_BUILDS = MAX_PUBLISH_PER_TICK * 4;

    /**
     * 评审 10：排队 + 正在构建的模型上限。旧路径只数已经完成的队列，排队中和正在解图的任务不在内，
     * 一次大目录请求可以把所有载荷同时推进 loader 队列。取与完成队列相同的 16，总在途上限约 32 个模型；
     * 被拒绝的请求不写 {@code GEOMETRY_REQUESTED}，渲染路径/界面下一帧会重新请求。
     */
    private static final int MAX_OUTSTANDING_BUILDS = MAX_COMPLETED_BUILDS;
    private static final AtomicInteger OUTSTANDING_BUILDS = new AtomicInteger();
    /**
     * 评审 10：在途压缩字节与解码像素预算。大小为 0 表示不启用（测试/诊断可关）。压缩字节按载荷 map 求和；
     * 像素按 PNG IHDR 的 w·h·4 估算，未知格式按压缩字节的保守倍数。单个超过预算的模型在队列为空时允许
     * 独占前进，避免一个合法大模型永远被自己的大小挡住。
     */
    private static final long MAX_IN_FLIGHT_COMPRESSED_BYTES = 64L * 1024 * 1024;
    private static final long MAX_IN_FLIGHT_PIXELS = 512L * 1024 * 1024;
    private static final AtomicLong IN_FLIGHT_COMPRESSED_BYTES = new AtomicLong();
    private static final AtomicLong IN_FLIGHT_PIXELS = new AtomicLong();

    /**
     * One build's reservation of the in-flight byte/pixel budgets. The loader no longer returns the reservation when
     * its task ends: the finished {@link BuiltModel} carries this lease through the publish and texture-upload stages,
     * and the first terminal outcome (published after the last upload, refused, stale, or cleared with its queue)
     * releases it. {@link AtomicBoolean} makes release idempotent, so a failure path that races a publish cannot
     * subtract the reservation twice.
     */
    private static final class BuildBudgetLease {

        private final long compressedBytes;
        private final long pixels;
        private final AtomicBoolean released = new AtomicBoolean();

        private BuildBudgetLease(long compressedBytes, long pixels) {
            this.compressedBytes = compressedBytes;
            this.pixels = pixels;
            IN_FLIGHT_COMPRESSED_BYTES.addAndGet(compressedBytes);
            IN_FLIGHT_PIXELS.addAndGet(pixels);
        }

        private boolean release() {
            if (!released.compareAndSet(false, true)) {
                return false;
            }
            long compressedAfter = IN_FLIGHT_COMPRESSED_BYTES.addAndGet(-compressedBytes);
            long pixelsAfter = IN_FLIGHT_PIXELS.addAndGet(-pixels);
            if (compressedAfter < 0L || pixelsAfter < 0L) {
                // The lease is idempotent, so this means an accounting bug elsewhere. Clamp so the published counters
                // stay non-negative, but keep the evidence in the log.
                ysmu.LOG.error(
                    "YSM build budget went negative (compressed={}, pixels={}); the counters were clamped to zero",
                    compressedAfter,
                    pixelsAfter);
                IN_FLIGHT_COMPRESSED_BYTES.updateAndGet(value -> Math.max(0L, value));
                IN_FLIGHT_PIXELS.updateAndGet(value -> Math.max(0L, value));
            }
            return true;
        }
    }

    /** Animation-install budget per tick, for the same reason as {@link #MAX_PUBLISH_PER_TICK}. */
    private static final int MAX_ANIMATION_INSTALL_PER_TICK = 4;

    /**
     * Models whose build threw, so they are never asked for again.
     * <p>
     * A build that throws is a deterministic failure - the same bytes will throw again - so retrying it on every
     * frame that draws the model would re-parse broken input forever. Upstream makes the same distinction between a
     * deterministic and a transient failure and quarantines the first. A failed model behaves from then on exactly
     * like one this client never received: it is drawn as the built-in default, with the default's texture.
     */
    private static final Map<ResourceLocation, Throwable> GEOMETRY_FAILED = new ConcurrentHashMap<>();

    /**
     * Whether the built-in fallback's resources are usable on this client: its geometry was installed and its own
     * textures uploaded at least once, and no later refusal has taken them away again.
     *
     * <p>
     * This is the port's form of upstream's {@code defaultInitialization} future: upstream materialises the whole
     * intrinsic default at startup and every path that would need it goes through
     * {@code ClientModelRenderTargetManager#requireAvailable} ({@code :626-632}), which throws until that
     * initialization
     * succeeded - "a blocking error is a default-initialization failure; an incomplete fallback must not be published"
     * ({@code docs/product-decisions/decisions/model-fallback.md:29-39}). The port cannot fail the client's startup, so
     * it answers the same question with this predicate and the render paths degrade explicitly instead; see
     * {@code CustomPlayerRenderer#canDrawFor}.
     *
     * <p>
     * Deliberately <b>not</b> cleared by {@link #clearRuntimeModelCaches}: the fallback's assets are independent of
     * the model list being dropped ("ordinary model hot-loading, catalog switches, network interruption and cache
     * eviction must not replace, modify or withdraw the default model assets",
     * {@code model-fallback.md:41-43}), and the geometry and textures themselves survive a sync - the same reason the
     * texture registry pins them and the asset eviction pins that geometry.
     */
    private static volatile boolean fallbackAvailable;

    /** The one thread that parses geometry. Created on first use so a dedicated server never starts it. */
    private static volatile ExecutorService modelLoader;

    /**
     * The client's tick/render thread, recorded by the client-side entry points rather than looked up.
     * <p>
     * Deliberately not {@code Minecraft.isCallingFromMinecraftThread()}: that would load the client's
     * {@code Minecraft} class, which references LWJGL and does not exist on a dedicated server, so asking the
     * question would be more dangerous than the race it guards against. {@code null} means "not recorded yet", and
     * every check fails open in that case - which is safe, because nothing is ever parked on a server and so the
     * install this guards has nothing to do there.
     */
    private static volatile Thread clientThread;
    private static final int CACHE_HASH_BUFFER_BYTES = 8192;

    /** How long a model sync waits for the client world before it gives up instead of blocking a thread. */
    private static final long SYNC_WORLD_WAIT_MILLIS = 30000L;
    /** Bumped on every sync request and on disconnect, so a superseded verification never sends its reply. */
    private static volatile long SYNC_GENERATION;
    /**
     * The reply waiting for {@code theWorld} to exist. Only the client thread writes it; a disconnect or a newer
     * sync request clears it, which cancels the waiting reply.
     */
    private static volatile PendingModelSync pendingModelSync;
    /** At most one retry hop off the client thread, so a stalled client tick cannot pile up submissions. */
    private static final AtomicBoolean SYNC_RETRY_QUEUED = new AtomicBoolean();

    public static void registerAll(ModelData data) {
        registerAll(data, null, false, true);
    }

    /**
     * Takes a synced payload together with the content identity the delivering channel knows for it.
     * <p>
     * The identity replaces the whole-payload MD5 this method used to compute on the client thread for duplicate
     * detection, and it is also the key the client's baked-geometry cache uses. Both channels already know it: the
     * OpenYSM binary channel gets {@code hash1/hash2} from the server (a content hash of the model plus the bake
     * version), the legacy encrypted-cache channel has the cache file's MD5 name. A channel that has none passes
     * {@code null} and this method falls back to hashing the payload, exactly as before.
     * <p>
     * This overload is the legacy encrypted-cache funnel, whose only producer is the connection, so it records the
     * payload as connection-delivered. Local callers use the overloads below.
     */
    public static void registerAll(ModelData data, @Nullable String identity) {
        registerAll(data, identity, false, true);
    }

    public static void registerAll(ModelData data, boolean eager) {
        registerAll(data, null, eager, false);
    }

    public static void registerAll(ModelData data, @Nullable String identity, boolean eager) {
        registerAll(data, identity, eager, false);
    }

    /**
     * @param connectionDelivered whether the connected server delivered this payload. A local id may also be
     *                            delivered by a server; the disconnect must withdraw that payload even though the id
     *                            belongs to the client's own catalogue.
     */
    public static void registerAll(ModelData data, @Nullable String identity, boolean eager,
        boolean connectionDelivered) {
        registerAll(data, identity, eager, connectionDelivered, null);
    }

    /** RemoteCatalogActivation.java:246-255. The address belongs to the advertised member, not the cache. */
    public static void registerAll(ModelData data, @Nullable String identity, boolean eager,
        boolean connectionDelivered, @Nullable CatalogLocation location) {
        registerCatalogRow(data, identity, eager, connectionDelivered, location);
    }

    /**
     * ModelRenderTargetCache.java:164-175,210-219 reuses the installed target for identical content.
     * Only a new row may seed its replacement indices from a prefix or sidecar. A reused row can
     * already have the actual v32 texture names or have withdrawn an unsupported animation domain.
     */
    public static boolean registerCatalogRow(ModelData data, @Nullable String identity, boolean eager,
        boolean connectionDelivered, @Nullable CatalogLocation location) {
        ResourceLocation modelId = getModelId(data);
        // ClientModelSession.java:71,532-539. The 1.7 render tables share one id for the resident default and
        // a catalog member named default. Neither local scan results nor remote payloads can replace its source.
        if (isDefaultModelId(modelId)) return false;
        return registerPayload(data, modelId, identity, eager, connectionDelivered, location);
    }

    private static boolean registerPayload(ModelData data, ResourceLocation modelId, @Nullable String identity,
        boolean eager, boolean connectionDelivered, @Nullable CatalogLocation location) {
        if (connectionDelivered && !ClientModelAccess.permitsRuntimeContent(modelId)) return false;
        if (connectionDelivered) {
            CONNECTION_REGISTERED_MODELS.add(modelId);
        } else {
            CONNECTION_REGISTERED_MODELS.remove(modelId);
        }
        if (identity != null) {
            data.setBakeIdentity(identity);
        }
        // N-02: the legacy channel and the OpenYSM channel both end here, and a second registration of identical
        // content rebuilds every GeoModel and re-uploads every texture for no gain.
        String signature = data.getBakeIdentity();
        if (signature == null) {
            signature = contentSignature(data);
        }
        if (signature != null && signature.equals(REGISTERED_MODEL_CONTENT.get(modelId))) {
            ModelIdentities.relocate(modelId, location);
            ysmu.LOG.info("YSM client skipping model {}: identical content is already registered", modelId);
            return false;
        }
        // A non-duplicate registration is a replacement even when the sync layer has not reached remember* yet.
        // Bump the registration epoch before the new payload becomes visible, so an old reload task that is already in
        // its publish section either finishes before this point or observes the new epoch and discards its result.
        synchronized (GEOMETRY_STATE_LOCK) {
            bumpRegistrationEpochLocked(modelId);
            if (REGISTERED_MODEL_CONTENT.containsKey(modelId)) {
                // TargetSoundResources.java:95-135 ties sounds to a single representation. Even a silent
                // replacement must drop the old bytes. A queued prefetch may start before remember* installs
                // the new path. Detach both legacy and OpenYSM bindings, keeping the files on disk.
                ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
                YSMSoundManager.retireModelSounds(mainId);
                OPENYSM_CACHE_FORMAT.remove(mainId);
                CACHED_MODEL_MD5.remove(mainId);
                CLIENT_LOCAL_CACHE_MODELS.remove(mainId);
            }
            // A non-duplicate registration is a real payload replacement. Retire the old payload's runtime lifecycle
            // here, before the new catalog entry becomes visible. A finished BuiltModel for the old bytes is left in
            // COMPLETED_BUILDS/PENDING_TEXTURE_UPLOADS; its ownership check will fail and it will only release its
            // lease. The new payload is not parked here - it builds on its first ensureGeometry.
            retireReplacedGeometryLocked(modelId, signature);
        }
        // ModelRenderTargetCache.java:165-175,203-218 keys reuse by content identity. Our 1.7 stores and
        // optional asset reloads use the model id alone. Retire both on the client thread before a new
        // catalog entry can mistake the old store for its own, even if the new payload stays on disk.
        if (!isDefaultModelId(modelId)) releaseCatalogAnimations(modelId);
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_PARSE) {
            ysmu.LOG.info(
                "YSM client registering model {}: geometry={}, textures={}, animations={}",
                modelId,
                geometryKeys(data),
                data.getTexture()
                    .keySet(),
                AnimationPayload.of(data)
                    .keys());
        }
        indexCatalogMember(modelId, data, location);
        if (eager) {
            installNow(data);
        } else {
            // 评审 16：目录投影只保存不可变内容；几何/动画在第一次实际展示时才 park+构建。
            CATALOG_CONTENT.put(modelId, data);
            CATALOG_ANIMATIONS_ACTIVATED.remove(modelId);
            CATALOG_RELOAD_FAILED.remove(modelId);
        }
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_PARSE) {
            ysmu.LOG.info(
                "YSM client registered model {}: totalModelEntries={}, textureCount={}",
                modelId,
                MODELS.size(),
                MODELS.get(modelId) == null ? 0
                    : MODELS.get(modelId)
                        .size());
        }
        if (signature != null) {
            REGISTERED_MODEL_CONTENT.put(modelId, signature);
        }
        return true;
    }

    private static void indexCatalogMember(ResourceLocation modelId, ModelData data,
        @Nullable CatalogLocation location) {
        // The texture *list* is the model index the selection screen builds its tiles from, so it stays here; only
        // the uploads are deferred.
        indexTextures(modelId, data.getTexture());
        // The model's GUI presentation images are indexed here for the same reason the texture list is: the selection
        // screen needs them to draw a tile, and nothing about them needs the geometry build.
        indexGuiImages(modelId, data.getGuiImages());
        var declarations = data.getWheelDeclarations()
            .values();
        var newBorrowedMain = ModelIdentities.publish(modelId, declarations, data, location);
        // CatalogModelMetadata.java:21-32. The browser needs text and the declared skin before any tile is baked.
        ClientModelMetadataRegistry.replaceCatalogInfo(modelId, declarations.catalogInfo);
        String catalogDefault = data.getInfo()
            .getDeclaredDefaultTexture();
        if (catalogDefault != null && !catalogDefault.isEmpty()) {
            var texture = ModelIdUtil.getSubModelId(modelId, catalogDefault);
            if (MODELS.getOrDefault(modelId, Collections.emptyList())
                .contains(texture)) {
                DECLARED_DEFAULT_TEXTURES.put(modelId, texture);
            }
        }
        ModelConfigRegistry.accept(modelId, declarations.buttons, declarations.classifies, declarations.animations);
        ClientRoamingKeys.accept(modelId, declarations.sha256, newBorrowedMain);
        // D2: the model's metadata links, indexed beside the wheel declarations and for the same reason - this is the
        // one funnel both sync channels register a model through (the legacy container's LINKS_MODEL_VERSION section
        // and the OpenYSM payload's metadata.links both end up in ModelData#getLinks), and the information screen is
        // the only reader. Before this line the field was parsed and synced but nothing on the client consumed it.
        ModelConfigRegistry.acceptLinks(modelId, data.getLinks());
        // The model's GUI preview declaration: which clip its selection tile plays and whether the tile keeps
        // upstream's default framing. It used to be registered by the OpenYSM sync channel alone, so a payload that
        // arrived any other way - the built-in default is read from builtin/ locally - reached the GUI with nothing
        // declared and fell back to `idle`. Registering it here is the same funnel argument as the links above: this
        // is the one place both sync channels (and the local built-in read) hand a payload to the client, and the
        // selection screen is the only reader. Upstream resolves both off the loaded model where the card needs them
        // (client/gui/button/CatalogModelPreviewAnimationState.java:21-24 takes the declared name, defaulting to
        // `idle` exactly as ModelPreviewRegistry.previewFor does; CatalogModelCardState.java:228,
        // CatalogModelButton.java:160 read them off the model's settings).
        ModelPreviewRegistry.accept(modelId, data.getPreviewAnimation(), data.isDisablePreviewRotation());
        // The model's own language tables reach the client through this same funnel and for the same reason as the
        // links and the preview declaration above: both sync channels - and the local read of the built-in default -
        // end here, and the model information screen plus the two selection screens' name lines are the only readers.
        // The lookup itself happens where the name is drawn (ClientModelMetadataRegistry.displayName), mirroring
        // upstream, which translates against the tables it collected from the pack at the point the card is rendered
        // (format/schema/model/views/ModelInfoView.java:91-111).
        ClientModelMetadataRegistry.acceptLanguageFiles(modelId, data.getLanguageFiles());
        // A model's projectile sub-entities are indexed here rather than at publish time, because an arrow can be
        // drawn by a client whose player model has not been built yet (someone else's arrow), and the renderer needs
        // the index to decide whether this model has one at all.
        indexProjectiles(modelId, data);
        // Vehicles are indexed for the same reason and at the same moment: a boat can be drawn by a client whose
        // passenger's model was never the local player's, and the renderer needs the index to decide whether this
        // model has a vehicle sub-entity at all.
        indexVehicles(modelId, data);
    }

    /**
     * Serialises the four pieces of geometry state so no transition can be interleaved with another.
     * <p>
     * They are written from two threads - the loader refuses a model whose build threw, the client thread parks a
     * payload, publishes one and refuses one whose main geometry could not be built - and every one of those
     * transitions is a read followed by a write over several structures. Without the lock, a refusal that decided it
     * still owned the id can evict a payload parked in between and mark a live model dead, and the eager path can
     * leave an id published and refused at once. Held only for map and set operations, never across a call that can
     * block, and reentrant so the composite transitions can call each other.
     */
    private static final Object GEOMETRY_STATE_LOCK = new Object();

    /**
     * Every id a caller can hold for one model: the bare model id (the GUI and {@code eep.getModelId()}), the
     * {@code main} sub-model id (the engine's lookup and the texture guard), and the {@code arm} sub-model id (the
     * first-person hand).
     * <p>
     * The readiness markers are written for all three, because otherwise the same question gets three answers
     * depending on which handle the caller happens to hold - and the arm id in particular would bypass every guard,
     * since it appears in no other structure.
     */
    private static ResourceLocation[] allIdsOf(ResourceLocation modelId) {
        return new ResourceLocation[] { modelId, ModelIdUtil.getMainId(modelId), ModelIdUtil.getArmId(modelId) };
    }

    /** Parks geometry and textures under every id a caller can hold. */
    private static void parkGeometry(ResourceLocation modelId, ModelData data) {
        synchronized (GEOMETRY_STATE_LOCK) {
            // A fresh payload for this id is a fresh attempt, so every decision about the previous bytes is dropped
            // with them. Without this, a model re-registered with different bytes stays "ready": ensureGeometry
            // short-circuits, the payload is never built, the engine's cache keeps serving the old geometry - and if
            // the two payloads name their textures differently, the texture the entity asks for was never uploaded.
            // Dropping the request marker additionally lets the new payload be requested at all, which is what a
            // payload arriving while an earlier one for the same id is still building needs; the earlier build's
            // result is discarded by the identity check in publishBuiltModel.
            GEOMETRY_REQUESTED.remove(modelId);
            for (ResourceLocation id : allIdsOf(modelId)) {
                GEOMETRY_READY.remove(id);
                GEOMETRY_FAILED.remove(id);
                // These describe the previous bytes too, and two of them are read without a publish gate.
                EXTRA_ANIMATION_NAME.remove(id);
                EXTRA_INFO.remove(id);
                SCALE_INFO.remove(id);
                RENDER_LAYERS_FIRST.remove(id);
                DECLARED_DEFAULT_TEXTURES.remove(id);
            }
            if (geometryKeys(data).isEmpty()) {
                // Nothing to build, but the markers above are still dropped: this payload is the newest statement
                // about these ids, and a stale refusal or publish must not outlive it. Any payload parked here
                // belongs to those older bytes, so it goes too - leaving it would let a later frame build and
                // publish the previous payload under this one's texture list.
                for (ResourceLocation id : allIdsOf(modelId)) {
                    PENDING_GEOMETRY.remove(id);
                }
                return;
            }
            for (ResourceLocation id : allIdsOf(modelId)) {
                PENDING_GEOMETRY.put(id, data);
            }
        }
    }

    /** The built geometry for a model's {@code main} file, or {@code null} when it could not be produced. */
    @Nullable
    private static BuiltGeo findMainGeometry(List<BuiltGeo> built, ResourceLocation modelId) {
        ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
        for (BuiltGeo geo : built) {
            if (geo != null && geo.id.equals(mainId)) {
                return geo;
            }
        }
        return null;
    }

    /** Builds and installs a payload without going through the loader; used for the built-in default model. */
    private static void installNow(ModelData data) {
        List<BuiltGeo> built = new ArrayList<>();
        try (UploadBatch textures = new UploadBatch(
            data.getTexture()
                .size())) {
            installNowChecked(data, built, textures);
        } catch (Throwable failure) {
            // Same guard as the on-demand publish, for the same reason: this runs on the client thread, and an Error
            // escaping here would take the tick down rather than leaving the model refused.
            ResourceLocation modelId = getModelId(data);
            ysmu.LOG.warn("Failed to install model {} eagerly; it is quarantined", modelId, failure);
            rollbackPublishedGeometry(built);
            discardBuiltGeometry(built);
            refuseGeometry(modelId, failure);
        }
    }

    private static void installNowChecked(ModelData data, List<BuiltGeo> built, UploadBatch textures) {
        ResourceLocation modelId = getModelId(data);
        for (String key : geometryKeys(data)) {
            built.add(buildGeometry(modelId, data, key));
        }
        // Same rule as the on-demand path: a model counts as ready only when its main geometry exists, because that
        // is the file the player renderer looks up. Marking an arm-only build ready would advertise a model that
        // renders nothing.
        if (findMainGeometry(built, modelId) == null) {
            ysmu.LOG.warn("YSM client cannot draw the built-in default model: its main geometry could not be built");
            discardBuiltGeometry(built);
            refuseGeometry(modelId, new IllegalStateException("Missing main geometry for " + modelId));
            return;
        }
        for (BuiltGeo geo : built) {
            if (geo != null) {
                publishGeo(geo);
            }
        }
        if (!uploadTextures(
            textures,
            modelId,
            data.getTexture(),
            Collections.emptyMap(),
            data.getPbrComponents(),
            Collections.emptyMap())) {
            ysmu.LOG
                .warn("YSM client cannot draw the built-in default model: one of its textures could not be uploaded");
            rollbackPublishedGeometry(built);
            refuseGeometry(modelId, new IllegalStateException("Texture upload failed for " + modelId));
            return;
        }
        // The eager path is only used for a model that must be drawable immediately, so it is ready as soon as the
        // synchronous build returns.
        markGeometryReady(modelId);
        publishTargets(built);
        deferAnimations(modelId, data);
        // Eager path: this model must be drawable immediately, so its animations are installed here rather than
        // waiting for the loader thread (see ensureAnimationsImmediately).
        ensureAnimationsImmediately(ModelIdUtil.getMainId(modelId));
        textures.commit();
    }

    /**
     * Whether a model can be drawn or is on its way to being drawable: this is the question "should this entity stay
     * with the YSM renderer", and a model that is merely parked answers yes so the entity does not flap to the
     * vanilla renderer between its registration and its publish.
     * <p>
     * There is deliberately no separate "is the geometry installed" predicate. Since a publish installs the geometry
     * and uploads the textures in one step, and a refusal clears the published marker, the two questions have the
     * same answer in every reachable state - so a second name for it would only invite the two to drift apart.
     */
    public static boolean isModelAvailable(@Nullable ResourceLocation id) {
        if (id == null || !ClientModelAccess.permitsRuntimeContent(id)) {
            return false;
        }
        if (isModelPublished(id) || PENDING_GEOMETRY.containsKey(id)) {
            return true;
        }
        ResourceLocation baseId = MODELS.containsKey(id) ? id : ModelIdUtil.getParentModelId(id);
        if (GEOMETRY_FAILED.containsKey(baseId)) {
            return false;
        }
        if (isConnectionDeliveredModel(baseId)) {
            // A model the connection delivered is re-delivered by the next sync round, so the renderer keeps waiting
            // while the list entry exists even if this round's payload was dropped after being made reloadable.
            return CATALOG_CONTENT.containsKey(baseId) || MODELS.containsKey(baseId);
        }
        // Client-local models have no next sync to rebuild them. Answer "available" only while this client really
        // holds something buildable or points at a readable cache file; otherwise LocalModelLoader may register the
        // same id again, which is the only way a never-displayed local model survives a disconnect to a peer without
        // this mod.
        if (CATALOG_CONTENT.containsKey(baseId) || GEOMETRY_READY.contains(baseId)) {
            return true;
        }
        return CATALOG_RELOADABLE.contains(baseId) && !CATALOG_RELOAD_FAILED.containsKey(baseId)
            && hasReloadableClientCache(baseId);
    }

    /**
     * Whether a model has been published on this connection, which is also when its geometry was installed and its
     * textures uploaded. This is the single "can this be drawn" predicate; {@link #isModelAvailable} is the wider
     * "or is it on its way" question and {@link #isGeometryFailed} the refused one.
     * <p>
     * Marker-only on purpose: the engine's geometry cache outlives a connection, so consulting it would report a
     * model as drawable because the *previous* server had one by that name - and the renderer would then draw that
     * foreign geometry as this connection's model, while {@code EntityModelRenderApi.isModelLoaded} answered yes
     * about a model this client was never sent. It is also the predicate a texture bind needs, because binding an id
     * that was never uploaded makes the texture manager fall back to a resource-pack lookup that cannot succeed: it
     * logs {@code Failed to load texture} with a {@code FileNotFoundException} and draws the shared missing texture,
     * so every model in that state looks the same.
     */
    public static boolean isModelPublished(@Nullable ResourceLocation id) {
        return id != null && GEOMETRY_READY.contains(id) && ClientModelAccess.permitsRuntimeContent(id);
    }

    /**
     * Whether a model is a ready render target: published (geometry + textures) and its animations installed.
     * <p>
     * Upstream installs a ready target with its geometry and animation stores
     * ({@code ModelRenderTargetLoader.java:575-591}, {@code EntityModelBinding.java:364-390}).
     * This port publishes geometry and installs animations in two
     * steps, so drawing on {@link #isModelPublished} alone showed a model with the built-in default animations - whose
     * clips do not hide the pack's optional parts - until the animation install landed. Draw paths use this predicate
     * and keep the applied target or the built-in default while a model is pending; the install is drained by
     * {@link #tick()}.
     */
    public static boolean isModelReady(@Nullable ResourceLocation id) {
        if (!isModelPublished(id)) {
            return false;
        }
        // A registered 1.7 model named "pack/main" owns "pack/main/main". Resolve exact
        // model names before reusing a "/main" handle as the pending animation key.
        ResourceLocation mainId = MODELS.containsKey(id) ? ModelIdUtil.getMainId(id)
            : ModelIdUtil.getMainIdFromSubId(id);
        return !animationsPending(mainId);
    }

    /**
     * Whether this connection has a payload for this model at all: the server sent it and it was registered, whether
     * or not its geometry was built - or could be built. Accepts either the model's own id or a sub-model id
     * ({@code .../main}, {@code .../arm}).
     * <p>
     * This is the port's form of upstream's catalog lookup ({@code ClientCatalogSnapshot#find}, empty for a model the
     * client never received) and it is the question that tells "wait, and keep what is on screen" apart from "there is
     * nothing to wait for": a <em>Pending</em> or <em>Failed</em> model the client has keeps the model the entity is
     * already shown with, while an id with no content at all goes to the built-in default
     * ({@code EntityModelBinding:106-112} releases the primary and installs the fallback for that case,
     * {@code :297-302} does the same when the catalog loses the applied model's content).
     */
    public static boolean hasModelContent(@Nullable ResourceLocation modelOrSubId) {
        if (modelOrSubId == null || !ClientModelAccess.permitsRuntimeContent(modelOrSubId)) {
            return false;
        }
        // The texture list is keyed by the model's own id, so a sub-model id is answered by its parent - while an id
        // that already is the model's own is answered directly (its path may itself contain segments).
        return MODELS.containsKey(modelOrSubId) || MODELS.containsKey(ModelIdUtil.getParentModelId(modelOrSubId));
    }

    /**
     * Whether the connected server delivered the payload currently registered for this id. Local registration uses
     * this at publication time so a server catalog that arrived while the local cache was being read keeps ownership
     * of a shared id.
     */
    public static boolean isModelRegisteredByConnection(@Nullable ResourceLocation modelOrSubId) {
        return isConnectionRegistered(modelOrSubId) && ClientModelAccess.permitsRuntimeContent(modelOrSubId);
    }

    /**
     * ClientAssetRepository.java:343-354,580-587. A preview uses the advertised container even before
     * the model is downloaded. Keep the 1.7 catalog-only marker in the registration table so the actual
     * payload still replaces its row. Presentation and pending target bindings use the advertised identity.
     */
    @Nullable
    public static String previewContentKey(ResourceLocation model) {
        if (!ClientModelAccess.permitsRuntimeContent(model)) return null;
        String identity = REGISTERED_MODEL_CONTENT.get(model);
        if (identity != null && identity.startsWith("op:") && CONNECTION_REGISTERED_MODELS.contains(model)) {
            return "o:" + identity.substring(3);
        }
        return identity;
    }

    /**
     * RemoteModelContent.java:87-88, RemoteModelStore.java:647-653. Use the verified container identity shared
     * by presentation and bake. A local registration or an unverified catalog row has no remote delivery.
     */
    @Nullable
    public static String remoteContainer(@Nullable ResourceLocation modelId) {
        if (modelId == null || !GlobalCache.enabled()
            || !CONNECTION_REGISTERED_MODELS.contains(modelId)
            || !ClientModelAccess.permitsRuntimeContent(modelId)) return null;
        // A preview can use the advertised key while the model itself is still an unverified "op:" row.
        var identity = REGISTERED_MODEL_CONTENT.get(modelId);
        return PreviewKey.validSignature(identity) ? identity : null;
    }

    /**
     * The registration epoch for a model's {@code main} id. Runtime callbacks carry this value so an old target
     * cannot reject replacement content that reuses the same author-declared model identity.
     */
    public static long modelRegistrationEpoch(ResourceLocation mainId) {
        return registrationEpoch(mainId);
    }

    public static boolean previewFailed(ResourceLocation model) {
        return GEOMETRY_FAILED.containsKey(model) || CATALOG_RELOAD_FAILED.containsKey(model);
    }

    /** Whether this model's build failed, so it is treated as one this client never received. */
    public static boolean isGeometryFailed(@Nullable ResourceLocation id) {
        return id != null && GEOMETRY_FAILED.containsKey(id);
    }

    /** EntityModelBinding.java:741-742. The refusal itself owns the cause until recovery or retirement. */
    @Nullable
    public static Throwable modelLoadFailure(@Nullable ResourceLocation id) {
        if (id == null) return null;
        Throwable failure = GEOMETRY_FAILED.get(id);
        return failure != null ? failure : CATALOG_RELOAD_FAILED.get(id);
    }

    /**
     * Asks for a model's geometry, returning whether the caller should stop waiting for it.
     * <p>
     * Read the answer as "nothing more will happen for this id", not as "it is drawable": {@code true} covers a
     * published model, a refused one, and an id this class has never heard of, and only {@code false} means a build
     * has just been submitted. A caller that goes on to look the geometry up must therefore cope with finding
     * nothing (see {@code CustomPlayerRenderer.doRenderModel} and {@code CustomPlayerModel.getModel}), and a caller
     * that wants to know whether to draw should ask {@link #isModelPublished} or {@link #isModelPublished}.
     * <p>
     * This is called from the render path on every frame for whatever is being drawn, so the settled case is one set
     * lookup. The first call submits the build to the loader thread and answers false; the caller draws the built-in
     * default model until {@link #tick()} publishes the result, which is how a model that has been synced but never
     * drawn costs nothing at join and appears without a hitch the first time it is needed.
     */
    public static boolean ensureGeometry(@Nullable ResourceLocation id) {
        return ensureGeometry(id, false);
    }

    /**
     * The caller already owns a target binding. ModelRenderTargetCache.java:416-443 withdraws an
     * in-flight request after its last interest is released. Explicit requests through ensureGeometry
     * still run to completion, including those from hosts with an entity outside the world index.
     */
    public static boolean ensureBoundGeometry(@Nullable ResourceLocation id) {
        return ensureGeometry(id, true);
    }

    public static boolean hasModelTargetInterest(ResourceLocation baseId) {
        return ModelTargetRetention.INSTANCE.inUse(baseId);
    }

    private static boolean ensureGeometry(@Nullable ResourceLocation id, boolean bound) {
        if (id == null) {
            return true;
        }
        if (!ClientModelAccess.permitsRuntimeContent(id)) return false;
        if (GEOMETRY_READY.contains(id)) {
            // Reference wiring, adapted to this port's single geometry choke point. The reference's
            // render paths each ask the framework for the geometry they are about to draw
            // (CustomPlayerRenderer.java:144 `.get()`, :166 `.touch()`, FirstPersonHandRenderer
            // :430/:437, RenderUtil:492, ModelButton:122) and that is what keeps a live model out of
            // the idle eviction. This port has one shared entry point for every geometry reader
            // (world, HUD overlay and GUI tiles all come through here), so the same two answers are
            // asked here instead of at each draw site.
            //
            // Both calls are gated on the switch: with it off this branch is exactly what it was.
            // The seam only applies to an engine geometry key, i.e. a sub-model id of a model whose
            // bare id is registered in MODELS - the readiness markers also carry the bare model id,
            // which no publish ever puts in the engine cache, and for a model inside a pack folder
            // that bare id still has a path segment (so the sub-name test alone would not exclude
            // it). `touch()` is a no-op for a key the manager does not know
            // (AssetCache.java:112-117), so an unmanaged id costs nothing; `get()` is only asked for
            // an engine geometry key whose geometry is really missing from the cache, which is what
            // an eviction leaves behind.
            if (AssetManager.isEnabled() && !MODELS.containsKey(id)
                && !ModelIdUtil.getSubNameFromId(id)
                    .isEmpty()) {
                if (GeckoLibCache.getInstance()
                    .getGeoModels()
                    .get(id) == null) {
                    AssetManager.geo(id)
                        .get();
                } else {
                    AssetManager.geo(id)
                        .touch();
                }
            }
            return true;
        }
        if (GEOMETRY_FAILED.containsKey(id)) {
            // Quarantined: answer "nothing to wait for" so the caller stops asking, and let its own cache lookup
            // decide what to draw. Answering false would make every frame request this model again, forever.
            return true;
        }
        ModelData data = PENDING_GEOMETRY.get(id);
        if (data == null) {
            ResourceLocation baseId = MODELS.containsKey(id) ? id : ModelIdUtil.getParentModelId(id);
            data = CATALOG_CONTENT.get(baseId);
            if (data == null) {
                if (OpenYsmModelSyncClient.isRemoteModel(baseId)) {
                    boolean hasCache = hasReloadableClientCache(baseId);
                    if (CATALOG_RELOADABLE.contains(baseId) && !CATALOG_RELOAD_FAILED.containsKey(baseId) && hasCache) {
                        scheduleCatalogReload(baseId);
                        return false;
                    }
                    // The connection catalog contains only the model's selectable skin names. Fetch the cache only
                    // when this geometry is first requested, then reuse the normal verify/decrypt/parse path.
                    return !OpenYsmModelSyncClient.requestModelCache(baseId, bound);
                }
                // The reload marker alone is not enough: a disconnect can drop the file association that made the
                // model reloadable (a remote payload had replaced the local one). Scheduling a task that cannot read
                // its file would quarantine the id for the rest of the connection.
                if (CATALOG_RELOADABLE.contains(baseId) && !CATALOG_RELOAD_FAILED.containsKey(baseId)
                    && hasReloadableClientCache(baseId)) {
                    scheduleCatalogReload(baseId);
                    return false;
                }
                // Not a model this manager knows about; nothing to wait for, so do not hold the caller back.
                return true;
            }
            if (geometryKeys(data).isEmpty()) {
                // Nothing to build for this payload; drop the catalog entry so the render path stops asking.
                CATALOG_CONTENT.remove(baseId);
                if (OpenYsmModelSyncClient.isRemoteModel(baseId)) {
                    if (CATALOG_RELOADABLE.contains(baseId) && !CATALOG_RELOAD_FAILED.containsKey(baseId)
                        && hasReloadableClientCache(baseId)) {
                        scheduleCatalogReload(baseId);
                        return false;
                    }
                    return !OpenYsmModelSyncClient.requestModelCache(baseId, bound);
                }
                return true;
            }
            parkGeometry(baseId, data);
            if (!isAnimationStoreInstalled(ModelIdUtil.getMainId(baseId))) {
                deferAnimations(baseId, data);
            }
            CATALOG_ANIMATIONS_ACTIVATED.add(baseId);
        }
        requestBuild(data);
        return false;
    }

    /**
     * GeoProjectilesRenderer.java:35-36, GeoEntityRenderer.java:33-34 and AnimatableEntity.java:1090-1095
     * consume only a prepared target. The port publishes its geometry before the last texture upload and can
     * separately evict a replacement while retaining its owner. Leave the host renderer in charge while pending.
     * As in {@link #ensureGeometry}, true lets the caller look up the geometry and handle a terminal miss.
     */
    public static boolean prepareReplacement(ResourceLocation modelId, ResourceLocation geoId, List<String> declared,
        String match) {
        if (!ClientModelAccess.permitsRuntimeContent(modelId)) return false;
        ensureBoundGeometry(modelId);
        ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
        ensureAnimations(mainId);
        if (animationsPending(mainId) || !declared.contains(match)) return false;
        if (!isModelPublished(mainId)) {
            if (isGeometryFailed(mainId)) ModelFailureNotifier.report(modelId, ModelFailureNotifier.Outcome.STOPPED);
            return false;
        }
        // EntityModelBinding.java:434,462-465 reports a failure only for the requested entity target.
        // A player preview also installs the 1.7 shared payload, but has not requested an arrow or vehicle.
        String domain = ModelIdentities.replacementDomain(modelId, ModelIdUtil.getSubNameFromId(geoId));
        if (domain != null && !isDefaultModelId(modelId)
            && DefaultAnimationStores.instance()
                .replacementSource(domain) == null) {
            ModelFailureNotifier.report(modelId, ModelFailureNotifier.Outcome.STOPPED);
            return false;
        }
        if (!AssetManager.isEnabled()) return true;
        if (AssetManager.managesAnimations(mainId) && !isAnimationStoreInstalled(mainId)) return false;
        if (GeckoLibCache.getInstance()
            .getGeoModels()
            .containsKey(geoId)) {
            AssetManager.geo(geoId)
                .touch();
            return true;
        }
        // ClientModelRenderTargetManager.java:257-269. Request only the missing key of this exact source.
        // A missing declaration is a terminal miss, handled by the renderer's existing failure path.
        if (!modelId.equals(ModelIdUtil.getParentModelId(geoId))
            || replacementSource(modelId, mainId, ModelIdUtil.getSubNameFromId(geoId)) == null) return true;
        AssetManager.geo(geoId)
            .get();
        return false;
    }

    @Nullable
    private static ModelData replacementSource(ResourceLocation baseId, ResourceLocation mainId, String part) {
        if (!isModelPublished(mainId) || !CACHED_MODEL_MD5.containsKey(mainId)) return null;
        ModelData source = CATALOG_CONTENT.get(baseId);
        if (source == null) return null;
        return source.getModel()
            .containsKey(part)
            || source.getPreParsedGeometry()
                .containsKey(part) ? source : null;
    }

    /**
     * 评审 10：一个待构建模型在 loader 队列里会占用的压缩字节（纹理、几何、动画、GUI 图与 PBR）。
     * 这些字节本来就随 ModelData 驻留，预算只限制“同时在途”的数量，不改变单个模型的内容。
     */
    private static long estimateCompressedBytes(ModelData data) {
        long total = sumBytes(data.getModel());
        total += sumBytes(data.getTexture());
        total += sumBytes(data.getAnimation());
        total += sumBytes(data.getGuiImages());
        for (Map<Integer, byte[]> roles : data.getPbrComponents()
            .values()) {
            total += sumBytes(roles);
        }
        return total;
    }

    private static long sumBytes(Map<?, byte[]> files) {
        long total = 0L;
        for (byte[] bytes : files.values()) {
            if (bytes != null) total += bytes.length;
        }
        return total;
    }

    /**
     * 评审 10：解码后的 ARGB 估算。PNG 只读 IHDR（不解像素）；其他格式无法廉价得到尺寸时用压缩字节的保守
     * 倍数。预算只用于限流，纹理真正上传前的尺寸检查仍由 {@code OuterFileTexture} 负责。
     */
    private static long estimatePixelBytes(ModelData data) {
        long total = 0L;
        for (byte[] bytes : data.getTexture()
            .values()) {
            total += estimatePixelBytes(bytes);
        }
        for (Map<Integer, byte[]> roles : data.getPbrComponents()
            .values()) {
            for (byte[] bytes : roles.values()) {
                total += estimatePixelBytes(bytes);
            }
        }
        for (byte[] bytes : data.getGuiImages()
            .values()) {
            total += estimatePixelBytes(bytes);
        }
        return total;
    }

    private static long estimatePixelBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return 0L;
        }
        if (YSMFolderDeserializer.detectFormat(bytes) == ModelImageConverter.FORMAT_PNG) {
            int[] size = ModelImageConverter.pngSize(bytes);
            if (size[0] > 0 && size[1] > 0) {
                return 4L * size[0] * size[1];
            }
        }
        // Non-PNG is normalised to PNG before it reaches this path; this branch is only a safe fallback.
        return Math.max(4L, 4L * bytes.length);
    }

    private static void requestBuild(ModelData data) {
        requestBuild(data, false);
    }

    /**
     * @param urgent 评审 14：内置 default 必须抢在普通目录之前发布。urgent 请求绕过在途任务/字节/像素上限，
     *               但仍登记实际预留量并在构建结束后归还；普通请求维持原来的瞬态拒绝语义。
     */
    private static void requestBuild(ModelData data, boolean urgent) {
        ResourceLocation modelId = getModelId(data);
        // ModelRenderTargetCache.java:210-236 reuses the pending flight before admitting new work. The
        // world, hand and preview can ask for one model every frame. Avoid walking every PNG header and
        // PBR component again while the first build owns its reservation. The locked admission below
        // remains authoritative for concurrent callers.
        if (GEOMETRY_REQUESTED.containsKey(modelId)) return;
        // Transient rejection, which is upstream's shape for the same problem: it caps how much work may be
        // outstanding and refuses to add more until the publisher catches up. It matters here because a finished build
        // carries its decoded textures until it is published, and the publisher drains MAX_PUBLISH_PER_TICK per tick
        // while the loader can finish models faster than that - so without a bound a large catalog requested at once
        // would hold decoded images for every model the loader ran ahead on. Four ticks of slack is enough that the
        // loader never idles waiting for the publisher, and a rejected request is not lost: the render path and the
        // GUI ask every frame, and the request marker is deliberately not set here so that they can.
        if (!urgent && (OUTSTANDING_BUILDS.get() >= MAX_OUTSTANDING_BUILDS
            || COMPLETED_BUILDS.size() >= MAX_COMPLETED_BUILDS)) {
            return;
        }
        long estimatedCompressed = estimateCompressedBytes(data);
        long estimatedPixels = estimatePixelBytes(data);
        long reserveCompressed;
        long reservePixels;
        // The marker is written under the same lock as every other transition, so the generation drop below cannot
        // clear a marker another request has just set and cost a duplicate build. The marker carries the generation
        // that requested it, so an ended connection's build cannot clear a replacement round's marker.
        final long generation;
        final BuildBudgetLease lease;
        synchronized (GEOMETRY_STATE_LOCK) {
            generation = SYNC_GENERATION;
            if (PENDING_GEOMETRY.get(modelId) != data) return;
            if (!urgent && OUTSTANDING_BUILDS.get() >= MAX_OUTSTANDING_BUILDS) {
                return;
            }
            boolean oversized = estimatedCompressed > MAX_IN_FLIGHT_COMPRESSED_BYTES
                || estimatedPixels > MAX_IN_FLIGHT_PIXELS;
            // Outstanding tasks are not the whole story: a finished build waiting in COMPLETED_BUILDS or in the
            // texture-upload queue still holds its lease. An oversized task may bypass the ordinary caps only when no
            // reservation survives anywhere, otherwise it would stack on top of a completed 128 MiB payload.
            boolean anyLiveLease = IN_FLIGHT_COMPRESSED_BYTES.get() > 0L || IN_FLIGHT_PIXELS.get() > 0L;
            if (!urgent && oversized && anyLiveLease) {
                return;
            }
            reserveCompressed = Math.min(estimatedCompressed, MAX_IN_FLIGHT_COMPRESSED_BYTES);
            reservePixels = Math.min(estimatedPixels, MAX_IN_FLIGHT_PIXELS);
            if (!urgent && !oversized
                && (IN_FLIGHT_COMPRESSED_BYTES.get() + reserveCompressed > MAX_IN_FLIGHT_COMPRESSED_BYTES
                    || IN_FLIGHT_PIXELS.get() + reservePixels > MAX_IN_FLIGHT_PIXELS)) {
                return;
            }
            if (GEOMETRY_REQUESTED.putIfAbsent(modelId, generation) != null) {
                return;
            }
            OUTSTANDING_BUILDS.incrementAndGet();
            // The reservation now belongs to the build, not to the loader task: the task keeps it only until the
            // finished BuiltModel is on COMPLETED_BUILDS, and the publish/upload/clear paths release it from there.
            lease = new BuildBudgetLease(reserveCompressed, reservePixels);
        }
        try {
            ClientPerfTimeline.markBuildQueued(
                modelId,
                geometryKeys(data).size(),
                data.getTexture()
                    .size());
            modelLoader().submit(() -> {
                try {
                    buildModel(modelId, data, generation, lease);
                } finally {
                    OUTSTANDING_BUILDS.decrementAndGet();
                }
            });
        } catch (RuntimeException rejected) {
            synchronized (GEOMETRY_STATE_LOCK) {
                if (PENDING_GEOMETRY.get(modelId) == data) GEOMETRY_REQUESTED.remove(modelId, generation);
                OUTSTANDING_BUILDS.decrementAndGet();
                lease.release();
            }
            ysmu.LOG.warn("YSM client could not schedule geometry build for {}", modelId, rejected);
            return;
        }
        // The model is now actually wanted for drawing, so this is the moment its animations become worth preparing;
        // see requestAnimationPreparation. Submitted after the geometry build so the loader's other threads take the
        // parse that is on the critical path (the geometry the player is waiting for) before the animation graph,
        // which the first draw can still install inline if preparation has not finished by then.
        requestAnimationPreparation(modelId);
    }

    /**
     * Prepares a model's animation sets on the loader thread, once, when the model is first wanted for drawing.
     * <p>
     * The trigger is {@link #requestBuild} - the first frame that actually draws this model - rather than
     * registration, for the reason on {@link #PREPARED_ANIMATIONS}: a synced catalog can be far larger than the set of
     * models a session ever draws, and parsing every model's animation graph up front keeps all of them resident and
     * competes with the geometry builds that are on the critical path. Upstream has the same shape, building a render
     * target's animations as part of loading that target
     * ({@code model/resource/client/render/ModelRenderTargetLoader.java:232-253}).
     * <p>
     * This only decides <em>when</em> the optional off-thread build runs; it changes no outcome. The payload stays
     * parked in {@link #PENDING_ANIMATIONS}, and {@link #ensureAnimations} still installs inline on the client thread
     * when no bundle is ready, which is exactly what it did before preparation existed. A repeated request is
     * harmless: the bundle for an older payload is discarded by {@link #prepareAnimations}'s identity check, and
     * {@link #deferAnimations} drops the marker for a replaced payload.
     */
    private static void requestAnimationPreparation(ResourceLocation modelId) {
        ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
        AnimationPayload payload = PENDING_ANIMATIONS.get(mainId);
        if (payload == null || PREPARED_ANIMATIONS.containsKey(mainId)
            || ANIMATION_PREPARATION_FAILED.contains(mainId)) {
            return;
        }
        scheduleAnimationPreparation(mainId, payload);
    }

    /**
     * Schedules the loader-thread build of one parked animation payload, once.
     * <p>
     * The worker result lands in {@link #PREPARED_ANIMATIONS}; success and failure are tracked by
     * {@link #ANIMATION_PREPARATION_IN_FLIGHT} / {@link #ANIMATION_PREPARATION_FAILED}. Nothing here waits: the caller
     * keeps drawing the built-in default animation until {@link #ensureAnimations} finds the bundle (which is the same
     * fallback rule the geometry build follows). A preparation that throws is recorded as failed so the install falls
     * back to the client thread instead of rescheduling every frame.
     */
    private static void scheduleAnimationPreparation(ResourceLocation mainId, AnimationPayload payload) {
        // ModelRenderTargetCache.java:220-241,272-279,517-530. An in-flight job belongs to its
        // exact payload. A late completion must not consume a same-id replacement's marker.
        synchronized (GEOMETRY_STATE_LOCK) {
            if (PENDING_ANIMATIONS.get(mainId) != payload || PREPARED_ANIMATIONS.containsKey(mainId)
                || ANIMATION_PREPARATION_FAILED.contains(mainId)
                || !ANIMATION_PREPARATION_IN_FLIGHT.add(mainId)) return;
        }
        try {
            modelLoader().submit(() -> {
                try {
                    prepareAnimations(mainId, payload);
                } finally {
                    synchronized (GEOMETRY_STATE_LOCK) {
                        if (PENDING_ANIMATIONS.get(mainId) == payload) ANIMATION_PREPARATION_IN_FLIGHT.remove(mainId);
                    }
                }
            });
        } catch (RuntimeException failure) {
            // No loader (shut down / rejected): fall back to the client-thread build.
            synchronized (GEOMETRY_STATE_LOCK) {
                if (PENDING_ANIMATIONS.get(mainId) != payload) return;
                ANIMATION_PREPARATION_IN_FLIGHT.remove(mainId);
                ANIMATION_PREPARATION_FAILED.add(mainId);
            }
            ysmu.LOG.warn("YSM client could not schedule animation preparation for {}", mainId, failure);
        }
    }

    /**
     * Parses and bakes one model's geometry on the loader thread.
     * <p>
     * Nothing here touches the engine's caches or the GPU: {@code buildGeo} produces a plain object graph, and the
     * result is handed to the client thread through {@link #COMPLETED_BUILDS}. That is also why the engine's caches
     * are still plain maps - the client thread remains their only writer.
     */
    private static void buildModel(ResourceLocation modelId, ModelData data, long generation, BuildBudgetLease lease) {
        List<BuiltGeo> built = null;
        boolean handedOff = false;
        try {
            // ModelRenderTargetLoader.java:173-206,211-226 withdraws retired work before building.
            // The 1.7 executor cannot withdraw queued tasks, so check the same owner at each expensive step.
            if (!isBuildCurrent(modelId, data, generation)) return;
            ClientPerfTimeline.markBuildStarted(modelId);
            boolean stageTiming = buildStageTimingEnabled();
            long buildStartedAt = stageTiming ? System.nanoTime() : 0L;
            long geometryNanos = 0L;
            long decodeNanos = 0L;
            long pbrNanos = 0L;
            // Reserve every owner slot before creating the first handle. A list resize must not fail
            // after a successful bake but before that geometry can participate in the finally below.
            Set<String> keys = geometryKeys(data);
            built = new ArrayList<>(keys.size());
            for (String key : keys) {
                if (!isBuildCurrent(modelId, data, generation)) return;
                long stageStartedAt = stageTiming ? System.nanoTime() : 0L;
                built.add(buildGeometry(modelId, data, key));
                if (stageTiming) {
                    geometryNanos += System.nanoTime() - stageStartedAt;
                }
            }
            // Decode the textures here too, on the loader thread. Reading a PNG header, checking the limits against a
            // decompression bomb and decoding the image are all CPU work; only the upload that follows is a GL call,
            // and that is the part the client thread has to do. It is upstream's split - a worker prepares the images
            // and the render thread publishes them - and it matters because the per-tick publish budget counts models,
            // not textures: a model with several large skins would otherwise decode all of them inside one tick.
            Map<String, BufferedImage> images = new LinkedHashMap<>();
            for (Map.Entry<String, byte[]> entry : data.getTexture()
                .entrySet()) {
                if (!isBuildCurrent(modelId, data, generation)) return;
                try {
                    long stageStartedAt = stageTiming ? System.nanoTime() : 0L;
                    images.put(
                        entry.getKey(),
                        OuterFileTexture.decodePrepared(modelId, entry.getKey(), 0, entry.getValue()));
                    if (stageTiming) {
                        decodeNanos += System.nanoTime() - stageStartedAt;
                    }
                } catch (Exception failure) {
                    if (!isBuildCurrent(modelId, data, generation)) return;
                    // Leave it to the client thread, which registers the id and lets the texture manager substitute
                    // its shared missing texture - the behaviour this had before the decode moved here.
                    ysmu.LOG.warn(
                        "YSM client could not decode texture {} of model {}; it will be uploaded as a missing texture",
                        entry.getKey(),
                        modelId,
                        failure);
                    // Upstream's PARTIAL outcome: the model still renders, one of its resources does not. Reported
                    // from here (the loader thread) is fine - the notifier batches and flushes on the client tick.
                    ModelFailureNotifier.report(modelId, ModelFailureNotifier.Outcome.PARTIAL);
                }
            }
            // PBR components (normal/specular images) are decoded only when a shader pack will consume them: the only
            // caller of OuterFileTexture.preparePbr is the loader AngelicaPbrCompat registers with the host's PBR
            // texture manager, and Angelica routes textures through that loader only while a shader pack is in use.
            // With shaders off the host renders fixed-function and never asks for normal/specular maps, so decoding
            // them in the build is pure work and pure residency - the largest thing a PBR texture adds to the heap
            // (2 × w·h·4 per texture; a 4096² specular map alone is 64 MiB), kept by the published texture for the
            // whole session. A host that cannot answer (old Angelica without IrisApi) stays on the eager path:
            // isConsumingPbr returns true for "unknown" rather than moving the decode to the render thread.
            // The compressed bytes still travel with the texture (they are passed to uploadTextures as
            // data.getPbrComponents() below), so preparePbr can decode them on demand when a shader pack is enabled
            // later, and the non-empty component map keeps uploadImage from treating a PBR texture as an ordinary one
            // (it does not downscale when components are present). See AngelicaPbrCompat#isConsumingPbr for why the
            // host answer is fixed before the first decode.
            Map<String, Map<Integer, BufferedImage>> components = new LinkedHashMap<>();
            if (AngelicaPbrCompat.isConsumingPbr()) {
                for (Map.Entry<String, Map<Integer, byte[]>> base : data.getPbrComponents()
                    .entrySet()) {
                    Map<Integer, BufferedImage> roles = new LinkedHashMap<>();
                    for (Map.Entry<Integer, byte[]> role : base.getValue()
                        .entrySet()) {
                        if (!isBuildCurrent(modelId, data, generation)) return;
                        try {
                            long stageStartedAt = stageTiming ? System.nanoTime() : 0L;
                            roles.put(
                                role.getKey(),
                                OuterFileTexture
                                    .decodePrepared(modelId, base.getKey(), role.getKey(), role.getValue()));
                            if (stageTiming) {
                                pbrNanos += System.nanoTime() - stageStartedAt;
                            }
                        } catch (Exception failure) {
                            ysmu.LOG
                                .warn("Could not decode PBR component {} of {}", role.getKey(), base.getKey(), failure);
                        }
                    }
                    components.put(base.getKey(), roles);
                }
            }
            if (!isBuildCurrent(modelId, data, generation)) return;
            BuiltModel candidate = new BuiltModel(
                modelId,
                built,
                data.getTexture(),
                images,
                components,
                data,
                generation,
                lease);
            // ModelRenderTargetCache.java:517-530. Order the handoff against the disconnect queue drain.
            synchronized (GEOMETRY_STATE_LOCK) {
                if (!isPublishStillOwned(candidate)) return;
                COMPLETED_BUILDS.add(candidate);
                handedOff = true;
            }
            if (stageTiming) {
                long totalNanos = System.nanoTime() - buildStartedAt;
                long otherNanos = totalNanos - geometryNanos - decodeNanos - pbrNanos;
                ysmu.LOG.info(
                    "[YSMU-PERF] build stages model={} geoMs={} decodeMs={} pbrMs={} otherMs={} totalMs={}",
                    modelId,
                    geometryNanos / 1_000_000.0,
                    decodeNanos / 1_000_000.0,
                    pbrNanos / 1_000_000.0,
                    otherNanos / 1_000_000.0,
                    totalNanos / 1_000_000.0);
            }
            ClientPerfTimeline.markBuildFinished(modelId);
        } catch (Throwable failure) {
            if (handedOff || !isBuildCurrent(modelId, data, generation)) return;
            if (isTransientBuildFailure(failure)) {
                // Environmental, not content: an OOM or a linkage error says nothing about the bytes, and the same
                // payload may well build on the next attempt. Upstream keeps this kind out of its deterministic
                // negative cache ({@code ResourceFailure.Kind.TRANSIENT}, ModelRenderTargetLoader:118-131) and gives
                // the expensive attempt no new eligibility until the content or the connection changes
                // (failure-and-recovery.md:28). Leaving the payload parked with its request marker set is exactly
                // that here: nothing re-submits the build per frame, the model is not reported as missing
                // (isModelAvailable still answers true, so an entity keeps the renderer and its applied model), and a
                // new payload or a reconnect - parkGeometry's GEOMETRY_REQUESTED.remove - makes it retryable.
                ysmu.LOG.warn(
                    "YSM client could not build model {} ({}); this is an environment failure, so the model stays "
                        + "parked instead of being quarantined - a new payload or a reconnect may build it",
                    modelId,
                    failure.getClass()
                        .getName(),
                    failure);
                ModelFailureNotifier.report(modelId, ModelFailureNotifier.Outcome.FALLBACK);
                return;
            }
            ysmu.LOG.warn("Failed to build geometry for model {}", modelId, failure);
            // A build that threw is a deterministic failure - the same bytes will throw again - so the model is
            // quarantined rather than retried. Upstream makes the same distinction and quarantines deterministic
            // failures; retrying here would re-parse the same input on every frame that draws the model. The payload
            // is passed along because this task may already have been superseded.
            markGeometryFailed(modelId, data, generation, failure);
        } finally {
            // ModelRenderTargetLoader.java:559-584. Until handoff, the worker owns every successful
            // sub-model, including one baked before a later part failed or the payload was replaced.
            if (!handedOff) {
                try {
                    discardBuiltGeometry(built);
                } finally {
                    if (generation != SYNC_GENERATION) {
                        GEOMETRY_REQUESTED.remove(modelId, generation);
                    }
                    lease.release();
                }
            }
        }
    }

    /**
     * E1: whether the loader should emit the per-build sub-stage line. Diagnostics only - it changes no build or
     * publish decision, and the timestamps are skipped entirely while it is off.
     */
    private static boolean buildStageTimingEnabled() {
        return BUILD_STAGES_ENV_ENABLED || Boolean.getBoolean(BUILD_STAGES_PROPERTY) || Config.DEBUG_MODEL_LOAD;
    }

    /**
     * Whether a failed build is an <b>environment</b> failure rather than a content failure.
     *
     * <p>
     * Upstream makes exactly this split and carries it into the failure kind it records: a resource whose reason is
     * {@code AssetLoadException.Reason.CONTENT} becomes {@code ResourceFailure.Kind.DETERMINISTIC} and everything else
     * {@code TRANSIENT} ({@code model/resource/client/render/ModelRenderTargetLoader.java:107-131}); deterministic
     * failures are frozen per content version in the negative cache, while a transient one only costs the current
     * attempt. The port's payload is already in memory (no disk access to fail), so the environmental half is the JVM
     * itself: {@link Error} - an {@code OutOfMemoryError} while baking a large model, a {@code LinkageError} from a
     * half-loaded engine, a {@code StackOverflowError} from a pathological bone tree. Everything an
     * {@code Exception} - a malformed payload, an unsupported geometry version, a build that cannot be represented -
     * is content, and the same bytes will fail again.
     *
     * <p>
     * Neither kind is retried per frame; the difference is that a transient one does not mark the model dead for
     * the rest of the connection. Package private so the rule itself can be pinned without running a loader thread.
     */
    static boolean isTransientBuildFailure(Throwable failure) {
        return failure instanceof Error;
    }

    /**
     * Installs at most {@link #MAX_PUBLISH_PER_TICK} finished models, then the finished animation bundles for models
     * that are already published - together these make a <em>ready render target</em> (see {@link #isModelReady}).
     * <p>
     * Called from the client tick, so the work that must happen on this thread (geometry into the engine cache,
     * texture upload, animation merge) is spread over frames.
     */
    public static void tick() {
        // 评审 14：默认模型的后台解析结果先转成客户端线程上的登记+urgent 构建请求，再由本 tick 的发布循环安装。
        installPreparedDefaultModel();
        // Reference wiring: the reference drives AssetManager.tick() from its periodic cache sweep,
        // which runs every 60 s (reference ClientModelManager.java:1750, called from
        // unloadUnusedCaches). This port's client tick is the equivalent hook; AssetManager
        // rate-limits its own scan to the same order of magnitude and no-ops entirely while
        // Config.ENABLE_IDLE_ASSET_EVICTION is off.
        AssetManager.tick();
        // The render-thread step of the texture release mechanism: drain the cleanup events that texture holders
        // becoming unreachable produced, then perform the releases whose grace delay has run out. Upstream drives
        // the same call from its client tick (upstream client/event/ClientTickEvent.java:28 ->
        // CustomTextureManager.tick, upstream :38-41). No-op when nothing is registered.
        ModelTextureRegistry.tick();
        // Drain last tick's queued uploads before publishing new models, so a multi-texture publish cannot spend
        // this tick's whole texture budget on the model it just installed.
        long uploadStarted = System.nanoTime();
        int uploaded = 0;
        try {
            uploaded = uploadPendingTextures();
        } finally {
            ClientPerfTimeline
                .markTextureUploads(System.nanoTime() - uploadStarted, uploaded, PENDING_TEXTURE_UPLOADS.size());
        }
        long publishStarted = System.nanoTime();
        int published = 0;
        try {
            for (; published < MAX_PUBLISH_PER_TICK; published++) {
                if (PENDING_TEXTURE_UPLOADS.size() >= MAX_PENDING_TEXTURE_MODELS) {
                    break;
                }
                BuiltModel built = COMPLETED_BUILDS.poll();
                if (built == null) {
                    break;
                }
                publishBuiltModel(built);
            }
        } finally {
            ClientPerfTimeline.markPublish(System.nanoTime() - publishStarted, published);
        }
        installPreparedAnimations();
        Minecraft client = Minecraft.getMinecraft();
        ModelTargetRetention.INSTANCE.releaseRemovedEntities(client == null ? null : client.theWorld);
        synchronized (GEOMETRY_STATE_LOCK) {
            ModelTargetRetention.INSTANCE.evictUnused(
                Config.MODEL_RETENTION_COUNT,
                ClientModelManager::finishedInstalling,
                ClientModelManager::releaseUnusedTarget);
        }
    }

    private static boolean finishedInstalling(ResourceLocation modelId) {
        ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
        return !animationsPending(mainId) && !ANIMATION_PREPARATION_IN_FLIGHT.contains(mainId);
    }

    /** Called under GEOMETRY_STATE_LOCK on the host tick, never from a consumer or a worker. */
    private static void releaseUnusedTarget(ResourceLocation modelId) {
        ModelData source = CATALOG_CONTENT.get(modelId);
        if (source == null || !GEOMETRY_READY.contains(modelId) || isDefaultModelId(modelId)) return;
        // A 1.7 target is the complete group published in finishPublishedModel. Keep the directory, texture
        // names and source intact. The next ensureGeometry can park that same source and rebuild the group.
        for (ResourceLocation id : allIdsOf(modelId)) GEOMETRY_READY.remove(id);
        CATALOG_ANIMATIONS_ACTIVATED.remove(modelId);
        releaseCatalogAnimations(modelId);
        for (String key : geometryKeys(source)) {
            releaseInstalledGeometry(ModelIdUtil.getSubModelId(modelId, key));
        }
        for (String name : source.getTexture()
            .keySet()) {
            ResourceLocation textureId = ModelIdUtil.getSubModelId(modelId, name);
            TRANSLUCENT_TEXTURES.remove(textureId);
            ModelTextureRegistry.releaseTexture(textureId);
        }
    }

    /** The optional legacy timer must not release individual parts out from under an active model. */
    public static boolean keepAssetResident(ResourceLocation id) {
        return isDefaultModelId(id) || ModelTargetRetention.INSTANCE.inUse(ModelIdUtil.getParentModelId(id));
    }

    /**
     * Installs finished animation bundles for published models, bounded like {@link #MAX_PUBLISH_PER_TICK}.
     * A bundle for a model whose geometry is not published yet waits for a later tick; a failed preparation is
     * retried inline once (its payload is still parked) so the model settles instead of staying pending forever.
     */
    private static void installPreparedAnimations() {
        if (!PREPARED_ANIMATIONS.isEmpty()) installPreparedAnimations(PREPARED_ANIMATIONS.keySet(), true);
        if (!ANIMATION_PREPARATION_FAILED.isEmpty()) installPreparedAnimations(ANIMATION_PREPARATION_FAILED, false);
    }

    // Both sets are concurrent. Walk only as far as the per-tick install budget needs, even when
    // many bundles finished before their geometry. A completion missed here is picked up next tick.
    private static void installPreparedAnimations(Set<ResourceLocation> mainIds, boolean usePreparedBundle) {
        int installed = 0;
        for (ResourceLocation mainId : mainIds) {
            if (installed >= MAX_ANIMATION_INSTALL_PER_TICK) {
                return;
            }
            if (!GEOMETRY_READY.contains(mainId)) {
                continue;
            }
            if (usePreparedBundle) {
                if (!PREPARED_ANIMATIONS.containsKey(mainId)) {
                    // Replaced by a newer payload since iteration began, or already installed.
                    continue;
                }
                installPendingAnimations(mainId);
            } else if (PENDING_ANIMATIONS.containsKey(mainId)) {
                ensureAnimations(mainId);
            } else {
                continue;
            }
            installed++;
        }
    }

    /**
     * Installs one finished build, refusing the model if anything goes wrong.
     * <p>
     * The guard is here rather than around the polling loop because a throw out of the publish would otherwise escape
     * into the client tick, and because it must leave the model in a settled state: without it the id would be neither
     * ready nor refused while its request marker stays set, so every later frame would be told to keep waiting for a
     * build that already happened, over a half-written engine cache.
     */
    private static void publishBuiltModel(BuiltModel built) {
        try {
            publishBuiltModelChecked(built);
        } catch (Throwable failure) {
            boolean stale = true;
            try {
                synchronized (GEOMETRY_STATE_LOCK) {
                    stale = !isPublishStillOwned(built);
                    rollbackPublishedGeometry(built.geometry);
                    if (!stale) {
                        // Publication is all-or-nothing, which is also upstream's rule: its cache publishes a
                        // candidate and only then commits the Ready entry, and a failure at any step - a texture
                        // component, the host adoption check - rejects the candidate and leaves the previous Ready
                        // target and the intrinsic fallback untouched. So a throw part-way through here must take back
                        // what it already installed rather than refusing a model whose geometry and tables are still
                        // there for the readers that do not ask the markers.
                        ysmu.LOG.warn("Failed to publish model {}; it is quarantined", built.modelId, failure);
                        refuseGeometry(built.modelId, failure);
                    }
                }
            } finally {
                // A stale build may already have put its geometry into the engine cache; only a build that never
                // reached that step owns native handles nobody else can release.
                if (!built.geometryPublished) {
                    discardBuiltGeometry(built.geometry);
                }
                built.close();
            }
            if (stale) {
                ysmu.LOG.warn(
                    "Discarding a failed publish of {} from a superseded payload/connection: {}",
                    built.modelId,
                    failure.toString());
            }
        }
    }

    /**
     * The single final-commit predicate. Callers must hold {@link #GEOMETRY_STATE_LOCK}. The intrinsic
     * source survives a catalog reset, but our shared 1.7 publication queue is drained on reset. An old
     * candidate cannot claim a new submission even when both use the same cached source object.
     */
    private static boolean isPublishStillOwned(BuiltModel built) {
        return isBuildCurrent(built.modelId, built.data, built.generation);
    }

    /** A cancellation hint on the worker, a commit check under GEOMETRY_STATE_LOCK. */
    private static boolean isBuildCurrent(ResourceLocation modelId, ModelData data, long generation) {
        return generation == SYNC_GENERATION && PENDING_GEOMETRY.get(modelId) == data;
    }

    private static void publishBuiltModelChecked(BuiltModel built) {
        // A build that was queued on a connection that has since ended describes a model the next server may not
        // have, or may have in a different version. Its payload was dropped with that connection, so publishing it
        // would install the wrong model *and*, because the id then looks installed, stop the right one from ever
        // being built on this connection. The generation is the only thing that can tell the two apart: the id alone
        // cannot, since the next server is free to reuse it.
        if (built.generation != SYNC_GENERATION) {
            // The build belonged to a connection that has ended. Dropping it is not enough: the request marker was set
            // for this build and nothing else clears it while the payload stays parked, so leaving it would make every
            // later frame ask for a build that can never be submitted again. Clearing it lets the id be requested
            // afresh, and the new request carries the new generation. Remove only this build's marker: the
            // replacement round may already have queued a build for the same id, and removing that one would let a
            // duplicate build through.
            synchronized (GEOMETRY_STATE_LOCK) {
                GEOMETRY_REQUESTED.remove(built.modelId, built.generation);
            }
            // 这次构建不会被发布：原生 handle 随它一起丢弃（原生几何不进入引擎缓存，releaseEngineCaches 看不到）。
            discardBuiltGeometry(built.geometry);
            built.close();
            return;
        }
        if (!PENDING_GEOMETRY.containsKey(built.modelId)) {
            discardBuiltGeometry(built.geometry);
            built.close();
            return;
        }
        // A newer payload for this id may have replaced the bytes this build was made from - both sync channels can
        // carry the same model id - and publishing the older ones would install a model nobody asked for and, because
        // the id then looks ready, stop the newer payload from ever being built.
        if (PENDING_GEOMETRY.get(built.modelId) != built.data) {
            discardBuiltGeometry(built.geometry);
            built.close();
            return;
        }
        // A model is drawable only when its *main* geometry is, because that is the file the player renderer looks
        // up; a build that produced only the arm would otherwise be reported ready and then render nothing at all.
        // This also covers the case where every file was refused.
        Predicate<ResourceLocation> mainGeometryProbe = mainGeometryPresentForTest;
        boolean mainGeometryPresent = mainGeometryProbe != null ? mainGeometryProbe.test(built.modelId)
            : findMainGeometry(built.geometry, built.modelId) != null;
        if (!mainGeometryPresent) {
            ysmu.LOG.warn(
                "YSM client cannot draw model {}: its main geometry could not be built; it is quarantined",
                built.modelId);
            discardBuiltGeometry(built.geometry);
            markGeometryFailed(
                built.modelId,
                built.data,
                built.generation,
                new IllegalStateException("Missing main geometry for " + built.modelId));
            built.close();
            return;
        }
        for (BuiltGeo geo : built.geometry) {
            if (geo != null) {
                publishGeo(geo);
            }
        }
        built.geometryPublished = true;
        ClientPerfTimeline.markGeometryPublished(built.modelId);
        // A texture that could not be uploaded must stop the publish, because the ready marker is the promise that
        // every texture of this model can be bound: marking it ready anyway would let the renderer bind an id that
        // never reached the texture manager, which is the resource-pack fallback and the shared missing texture.
        // TextureManager absorbs an ordinary bad image by substituting the missing texture and still registering the
        // id, so this only triggers on something abnormal.
        //
        // 评审 11b: a model with one texture keeps the synchronous path, so the common "one skin" case is drawable in
        // this tick. A multi-texture model is queued only when its decoded pixels exceed the threshold; it is not
        // marked ready until the last texture has reached the texture manager.
        long totalTexturePixels = 0L;
        for (Map.Entry<String, byte[]> entry : built.textures.entrySet()) {
            totalTexturePixels += texturePixels(built, entry);
        }
        if (!shouldBatchTextures(built.textures.size(), totalTexturePixels)) {
            if (!uploadTextures(
                built.textureBindings,
                built.modelId,
                built.textures,
                built.textureImages,
                built.data.getPbrComponents(),
                built.componentImages)) {
                failTextureUpload(built);
                return;
            }
            finishPublishedModel(built);
        } else {
            PENDING_TEXTURE_UPLOADS.addLast(new PendingTextureUpload(built));
            ClientPerfTimeline.markUploadQueued(built.modelId);
            ysmu.LOG.info(
                "[YSMU-PERF] texture upload queued model={} textures={} pendingModels={}",
                built.modelId,
                built.textures.size(),
                PENDING_TEXTURE_UPLOADS.size());
        }
    }

    /**
     * 评审 11b：按 tick 预算上传队列里的纹理。队首模型不抢占新发布模型的预算：本方法在发布循环之前运行，
     * 所以这一 tick 新入队的模型最早下一 tick 才开始上传。一个纹理即使超过像素预算也至少上传一个，保证
     * 队列不会因为单张大图停滞。
     */
    private static int uploadPendingTextures() {
        int uploads = 0;
        long pixelBudget = MAX_TEXTURE_UPLOAD_PIXELS_PER_TICK;
        while (!PENDING_TEXTURE_UPLOADS.isEmpty() && uploads < MAX_TEXTURE_UPLOADS_PER_TICK) {
            PendingTextureUpload pending = PENDING_TEXTURE_UPLOADS.peekFirst();
            if (pending.isStale()) {
                PENDING_TEXTURE_UPLOADS.removeFirst();
                pending.discard();
                continue;
            }
            if (pending.index >= pending.entries.size()) {
                PENDING_TEXTURE_UPLOADS.removeFirst();
                finishPendingTextureUpload(pending);
                continue;
            }
            Map.Entry<String, byte[]> entry = pending.entries.get(pending.index);
            long pixels = texturePixels(pending.built, entry);
            if (uploads > 0 && pixels > pixelBudget) {
                break;
            }
            if (!uploadTexture(
                pending.built.textureBindings,
                pending.built.modelId,
                entry,
                pending.built.textureImages,
                pending.built.data.getPbrComponents(),
                pending.built.componentImages)) {
                pending.failed = true;
            }
            pending.index++;
            uploads++;
            pixelBudget = Math.max(0L, pixelBudget - pixels);
            if (pending.index >= pending.entries.size()) {
                PENDING_TEXTURE_UPLOADS.removeFirst();
                finishPendingTextureUpload(pending);
            }
        }
        return uploads;
    }

    /** 评审 11b policy: single-texture models stay synchronous; only large multi-texture sets are queued. */
    static boolean shouldBatchTextures(int textureCount, long totalPixels) {
        return textureCount > 1 && totalPixels >= MIN_BATCHED_TEXTURE_PIXELS;
    }

    private static long texturePixels(BuiltModel built, Map.Entry<String, byte[]> entry) {
        BufferedImage image = built.textureImages.get(entry.getKey());
        if (image != null) {
            return (long) image.getWidth() * image.getHeight();
        }
        return estimatePixelBytes(entry.getValue());
    }

    private static void finishPendingTextureUpload(PendingTextureUpload pending) {
        if (pending.isStale()) {
            pending.discard();
            return;
        }
        if (pending.failed) {
            failTextureUpload(pending.built);
            return;
        }
        ysmu.LOG.info(
            "[YSMU-PERF] texture upload complete model={} textures={}",
            pending.built.modelId,
            pending.entries.size());
        finishPublishedModel(pending.built);
    }

    private static void failTextureUpload(BuiltModel built) {
        try {
            synchronized (GEOMETRY_STATE_LOCK) {
                rollbackPublishedGeometry(built.geometry);
                if (isPublishStillOwned(built)) {
                    ysmu.LOG.warn(
                        "YSM client cannot draw model {}: one of its textures could not be uploaded; it is quarantined",
                        built.modelId);
                    refuseGeometry(
                        built.modelId,
                        new IllegalStateException("Texture upload failed for " + built.modelId));
                } else {
                    // A replacement payload or a disconnect owns the id now. Its geometry and parked
                    // payload are independent of the retired candidate.
                    ysmu.LOG.info(
                        "Discarding a failed texture upload for superseded model {}; its replacement is untouched",
                        built.modelId);
                }
            }
        } finally {
            if (!built.geometryPublished) {
                discardBuiltGeometry(built.geometry);
            }
            built.close();
        }
    }

    private static void finishPublishedModel(BuiltModel built) {
        boolean committed = false;
        try {
            synchronized (GEOMETRY_STATE_LOCK) {
                if (!isPublishStillOwned(built)) {
                    rollbackPublishedGeometry(built.geometry);
                    ysmu.LOG.info(
                        "Discarding a publish of model {} finished after a disconnect/replacement",
                        built.modelId);
                    return;
                }
                for (Map.Entry<ResourceLocation, Boolean> entry : built.translucentTextures.entrySet()) {
                    if (entry.getValue()) {
                        TRANSLUCENT_TEXTURES.add(entry.getKey());
                    } else {
                        TRANSLUCENT_TEXTURES.remove(entry.getKey());
                    }
                }
                // ModelRenderTargetLoader.java:565-567,593-601 and ModelRenderTargetCache.java:587-604
                // publish the target together with its own texture. A v32 reopen names that texture
                // base_texture_i even when the MXC catalog used its original name. Keep the current
                // match lists: animation installation may already have withdrawn an unavailable target.
                if (PROJECTILE_MODEL_IDS.containsKey(built.modelId)) {
                    indexReplacementTextures(
                        built.modelId,
                        built.textures.keySet(),
                        PROJECTILE_KEY_PREFIX,
                        PROJECTILE_TEXTURE_IDS);
                }
                if (VEHICLE_MODEL_IDS.containsKey(built.modelId)) {
                    indexReplacementTextures(
                        built.modelId,
                        built.textures.keySet(),
                        VEHICLE_KEY_PREFIX,
                        VEHICLE_TEXTURE_IDS);
                }
                markGeometryReady(built.modelId);
                // Fixed default and manually registered models have no re-loadable catalog source.
                if (!isDefaultModelId(built.modelId) && CATALOG_CONTENT.containsKey(built.modelId)) {
                    ModelTargetRetention.INSTANCE.publish(built.modelId);
                }
                built.textureBindings.commit();
                committed = true;
            }
            if (committed) {
                publishTargets(built.geometry);
                ClientPerfTimeline.markUploadComplete(built.modelId);
            }
            if (committed && isDefaultModelId(built.modelId)) {
                // 评审 14：默认模型的动画仍在安装半边补齐；有后台准备包时直接安装，否则走原来的 inline 回退。
                ensureAnimationsImmediately(ModelIdUtil.getMainId(built.modelId));
            }
            ysmu.LOG.info("YSM client built model {} on demand: pending={}", built.modelId, PENDING_GEOMETRY.size());
        } finally {
            // The lease covers the geometry and decoded textures this build carried; both are now installed (or the
            // install was rejected) and the publish path owns the bytes, so this is the final terminal state.
            built.close();
        }
    }

    /** 评审 11b：一个已发布几何、等待纹理上传完成的模型。Client thread only. */
    private static final class PendingTextureUpload {

        private final BuiltModel built;
        private final List<Map.Entry<String, byte[]>> entries;
        private int index;
        private boolean failed;

        private PendingTextureUpload(BuiltModel built) {
            this.built = built;
            this.entries = new ArrayList<>(built.textures.entrySet());
        }

        private boolean isStale() {
            return !isBuildCurrent(built.modelId, built.data, built.generation);
        }

        private void discard() {
            try {
                rollbackPublishedGeometry(built.geometry);
            } finally {
                built.close();
            }
        }
    }

    /**
     * Computes, per texture of a candidate, whether any face of it samples a non-opaque texel.
     * <p>
     * This is how the port answers the question upstream answers before it draws a model: "does it have a translucent
     * vertex?" Upstream picks {@code entityTranslucent} - which culls back faces - when it does and
     * {@code entityCutoutNoCull} when it does not ({@code com/elfmcys/ysm/geckolib3/geo/IGeoRenderer.java:33-39},
     * {@code GeoModelState:73-74}), and its bake learns that from the texture pixels
     * ({@code BakedModelCache} receives a {@code TexturePixelsSupplier}). A flat decal is the case that needs it: the
     * pack only gives art to one face, the others are built anyway with a zero uv span, and only culling keeps the
     * coincident back face - a single stretched texel - from covering the decal.
     * <p>
     * Sampling the faces matters: these atlases are 58-65% transparent overall because that space is unused, and a
     * whole-image test would mark every model translucent.
     */
    private static Map<ResourceLocation, Boolean> computeTranslucentTextures(ResourceLocation modelId,
        List<BuiltGeo> geometry, Map<String, BufferedImage> textureImages) {
        Map<ResourceLocation, Boolean> result = new LinkedHashMap<>();
        for (Map.Entry<String, BufferedImage> entry : textureImages.entrySet()) {
            ResourceLocation textureId = ModelIdUtil.getSubModelId(modelId, entry.getKey());
            result.put(textureId, samplesTranslucentTexel(entry.getValue(), geometry));
        }
        return result;
    }

    /**
     * Whether any quad of the built geometry samples a texel of {@code image} that is not fully opaque. Quads carry
     * normalized uvs, so the texel is the image size times the coordinate; the scan stops at the first hit.
     */
    private static boolean samplesTranslucentTexel(BufferedImage image, List<BuiltGeo> geometry) {
        if (image == null || geometry == null) {
            return false;
        }
        boolean hasNativeGeometry = false;
        for (BuiltGeo geo : geometry) {
            if (geo != null && geo.model != null && geo.model.nativeHandle != 0L) {
                hasNativeGeometry = true;
                break;
            }
        }
        if (!hasNativeGeometry) {
            for (BuiltGeo geo : geometry) {
                if (geo != null && samplesTranslucentTexel(image, geo.model)) {
                    return true;
                }
            }
            return false;
        }
        // 评审 11a：同一张图的 Pixels 在本次多几何采样中只建立一次。旧路径每个 native 几何都新建/关闭一份
        // 4·w·h 的纹理副本；一张 4096² 图一次就是 64 MiB 的临时 ARGB。
        try (NativeFaces.Pixels pixels = new NativeFaces.Pixels(image)) {
            for (BuiltGeo geo : geometry) {
                if (geo == null || geo.model == null) {
                    continue;
                }
                boolean translucent = geo.model.nativeHandle != 0L
                    ? NativeFaces.samplesTranslucent(geo.model.nativeHandle, pixels)
                    : samplesTranslucentTexel(image, geo.model);
                if (translucent) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Whether any quad of {@code model} samples a texel of {@code image} that is not fully opaque. Package-visible so
     * a test can drive exactly the rule the publish uses, in particular that an opaque texture never trips it.
     */
    public static boolean samplesTranslucentTexel(BufferedImage image, GeoModel model) {
        if (image == null || model == null) {
            return false;
        }
        if (model.nativeHandle != 0L) return NativeFaces.samplesTranslucent(model.nativeHandle, image);
        int width = image.getWidth();
        int height = image.getHeight();
        if (width <= 0 || height <= 0) {
            return false;
        }
        for (GeoBone bone : model.topLevelBones) {
            if (samplesTranslucentTexel(image, bone, width, height)) {
                return true;
            }
        }
        return false;
    }

    private static boolean samplesTranslucentTexel(BufferedImage image, GeoBone bone, int width, int height) {
        for (GeoCube cube : bone.childCubes) {
            if (cube.quads == null) {
                continue;
            }
            for (GeoQuad quad : cube.quads) {
                if (quad == null || quad.vertices == null) {
                    continue;
                }
                for (GeoVertex vertex : quad.vertices) {
                    int x = (int) (vertex.textureU * width);
                    int y = (int) (vertex.textureV * height);
                    if (x < 0 || y < 0 || x >= width || y >= height) {
                        continue;
                    }
                    if ((image.getRGB(x, y) >>> 24) < 255) {
                        return true;
                    }
                }
            }
        }
        for (GeoBone child : bone.childBones) {
            if (samplesTranslucentTexel(image, child, width, height)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Takes back what a publish installed before it decided to refuse the model.
     * <p>
     * The publish installs the geometry and the tables that describe it before it uploads textures, so a failure at
     * the texture step would otherwise leave a refused model with installed geometry. No marker says it is drawable -
     * the predicates are marker-only - but two readers do not ask: the model tooltip returns the extra info
     * unconditionally, and the animation roulette reads the label table gated only on the build being settled.
     * <p>
     * Client thread only. The loader thread's refusal path runs before anything has been installed, which is why this
     * is not part of the locked refusal itself.
     */
    private static void rollbackPublishedGeometry(List<BuiltGeo> candidate) {
        // ModelRenderTargetCache.java:587-643,658-665 rejects the exact candidate. In this port a
        // single candidate may also publish vehicle and projectile parts. Remove only objects still
        // owned by that publication, even if a newer model has already reused the same keys.
        Map<ResourceLocation, GeoModel> installed = GeckoLibCache.getInstance()
            .getGeoModels();
        for (BuiltGeo geo : candidate) {
            if (geo == null || installed.get(geo.id) != geo.model) continue;
            retireGeometryPart(geo.id);
        }
    }

    /** Client thread only. The optional idle cache may already own the installed object or a pending reload. */
    private static void releaseInstalledGeometry(ResourceLocation id) {
        AssetManager.releaseCatalogGeometry(id);
        GeoModel model = GeckoLibCache.getInstance()
            .getGeoModels()
            .remove(id);
        if (model != null) {
            releaseNativeGeometry(model);
            CustomPlayerModel.onGeoModelReleased(model);
        }
    }

    /** Unlike idle eviction, rejection and replacement also withdraw the old part's metadata. */
    private static void retireGeometryPart(ResourceLocation id) {
        releaseInstalledGeometry(id);
        SCALE_INFO.remove(id);
        RENDER_LAYERS_FIRST.remove(id);
        DECLARED_DEFAULT_TEXTURES.remove(id);
        EXTRA_INFO.remove(id);
        EXTRA_ANIMATION_NAME.remove(id);
    }

    /**
     * Frees the native handles of a build that will never be published.
     *
     * <p>
     * A dropped build (stale generation, replaced payload, missing main geometry) is not in the engine's cache,
     * so {@code releaseEngineCaches} never sees it. The current owner rejects the candidate directly
     * (upstream ModelRenderTargetCache.java:504-530,587-643).
     * Released entries are no-ops when called twice (see {@link #releaseNativeGeometry}).
     */
    private static void discardBuiltGeometry(@Nullable List<BuiltGeo> built) {
        if (built == null) {
            return;
        }
        for (BuiltGeo geo : built) {
            if (geo != null) {
                releaseNativeGeometry(geo.model);
            }
        }
    }

    /**
     * Gives up on a model: it is never built again, and every reader sees it as one this client does not have.
     * <p>
     * Both failure paths land here - a build that threw, and a build that produced no main geometry - because both
     * are deterministic. {@link #isModelPublished} answers false for a quarantined id whatever the engine's cache
     * holds, so the render path substitutes the built-in default instead of drawing geometry left over from an
     * earlier connection.
     */
    private static void markGeometryFailed(ResourceLocation modelId, ModelData data, long generation,
        Throwable failure) {
        synchronized (GEOMETRY_STATE_LOCK) {
            // Only the payload currently parked for this id may be refused, and the test and the removal have to be
            // one step: a loader task outlives the registration that queued it, so if a newer payload replaced these
            // bytes in between, the check would pass and the removal would evict the newer payload and mark a live
            // model dead - for the rest of the connection, since a refused id is never requested again.
            if (!isBuildCurrent(modelId, data, generation)) return;
            refuseGeometryLocked(modelId, failure);
        }
    }

    /** Refuses a model unconditionally; for the eager path, which has no loader task that could have gone stale. */
    private static void refuseGeometry(ResourceLocation modelId, Throwable failure) {
        synchronized (GEOMETRY_STATE_LOCK) {
            refuseGeometryLocked(modelId, failure);
        }
    }

    public enum RuntimeModelFailureResult {
        REJECTED,
        FALLBACK_UNAVAILABLE,
        STALE
    }

    /** Rejects the currently installed identity after its Molang execution failed, if it is still the same content. */
    public static RuntimeModelFailureResult failRuntimeModel(ResourceLocation modelId, String expectedIdentity,
        long expectedRegistrationEpoch) {
        return failRuntimeModel(
            modelId,
            expectedIdentity,
            expectedRegistrationEpoch,
            new IllegalStateException("Runtime failure for " + modelId));
    }

    public static RuntimeModelFailureResult failRuntimeModel(ResourceLocation modelId, String expectedIdentity,
        long expectedRegistrationEpoch, Throwable failure) {
        if (modelId == null || expectedIdentity == null || expectedRegistrationEpoch < 0L)
            return RuntimeModelFailureResult.STALE;
        // Runtime targets carry the model id itself, while geometry callers may carry main/arm sub-model ids. Do not
        // strip a path segment here: for a nested model such as wine_fox/05_magical that would target wine_fox.
        synchronized (GEOMETRY_STATE_LOCK) {
            ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
            if (expectedRegistrationEpoch != registrationEpoch(mainId)
                || !expectedIdentity.equals(ModelIdentities.identity(modelId))
                || !isModelPublished(modelId)) return RuntimeModelFailureResult.STALE;
            if (isDefaultModelId(modelId)) {
                // Upstream's EntityModelBinding keeps the intrinsic default fatal in failExpression:426-434. The
                // 1.7 host can return control to vanilla when its required fallback becomes unavailable, so retire
                // that fallback through the same refusal path used for a malformed default model.
                refuseGeometryLocked(modelId, failure);
                return RuntimeModelFailureResult.FALLBACK_UNAVAILABLE;
            }
            refuseGeometryLocked(modelId, failure);
            return RuntimeModelFailureResult.REJECTED;
        }
    }

    /** Body of the refusal paths; callers hold {@link #GEOMETRY_STATE_LOCK}. */
    private static void refuseGeometryLocked(ResourceLocation modelId, Throwable failure) {
        if (isDefaultModelId(modelId)) {
            // The fallback itself failed: whatever was installed is rolled back with the same refusal, so no render
            // path may keep assuming it can fall back on it. See #isFallbackAvailable.
            fallbackAvailable = false;
        }
        // Upstream's FALLBACK outcome: this model failed and the affected entities are drawn as the built-in default
        // (its own wording, ModelFailureNotificationAggregator.Outcome.FALLBACK). The port reports it at the model
        // level, because that is where a refusal happens; upstream reports it per entity binding, so the same failure
        // reaches a projectile or vehicle as STOPPED instead - those renderers restore their host, which is what this
        // port's arrow and vehicle paths report for their own content failures.
        com.fox.ysmu.client.render.ModelFailureNotifier
            .report(modelId, com.fox.ysmu.client.render.ModelFailureNotifier.Outcome.FALLBACK);
        for (ResourceLocation id : allIdsOf(modelId)) {
            GEOMETRY_FAILED.put(id, failure);
            // A refusal supersedes a publish: leaving the ready marker set would make the id report itself published
            // while it also reports itself refused, which is the one combination no reader expects.
            GEOMETRY_READY.remove(id);
            PENDING_GEOMETRY.remove(id);
        }
        GEOMETRY_REQUESTED.remove(modelId);
    }

    private static void publishTargets(List<BuiltGeo> geometry) {
        for (BuiltGeo geo : geometry) {
            if (geo != null) ModelResourceDiagnostics.published(geo.id, geo.model);
        }
    }

    private static void markGeometryReady(ResourceLocation modelId) {
        synchronized (GEOMETRY_STATE_LOCK) {
            if (isDefaultModelId(modelId)) {
                // Geometry published and this model's textures uploaded by the same publish step: the fallback is
                // usable from here on, and stays so across a sync (see #isFallbackAvailable).
                fallbackAvailable = true;
            }
            // Upstream forgets a model that is loaded again, so a failure of a later payload is announced again
            // (ModelFailureNotificationAggregator#recovered:42-46).
            com.fox.ysmu.client.render.ModelFailureNotifier.recovered(modelId);
            for (ResourceLocation id : allIdsOf(modelId)) {
                GEOMETRY_READY.add(id);
                PENDING_GEOMETRY.remove(id);
                // Belt and braces: a refusal already clears the ready marker, so this pair is not reachable today.
                // Recovery from a refusal comes from parkGeometry, which drops it when the bytes are replaced - a
                // refusal removes the parking entry, so there is no later build of the same data to succeed here.
                GEOMETRY_FAILED.remove(id);
            }
            GEOMETRY_REQUESTED.remove(modelId);
        }
    }

    private static ExecutorService modelLoader() {
        ExecutorService loader = modelLoaderForTest;
        if (loader != null) {
            return loader;
        }
        loader = modelLoader;
        if (loader != null) {
            return loader;
        }
        synchronized (ClientModelManager.class) {
            if (modelLoader == null) {
                AtomicInteger counter = new AtomicInteger();
                // Upstream's shape: a dedicated pool of half the cores, at least two, one step below normal
                // priority (model/service/ClientModelService.java:94-102). Safe here because building a model only
                // reads the payload it was handed - GeoBuilder.constructGeoModel allocates its own GeoModel and the
                // engine's geo builder registry is written once at mod init.
                int threads = Math.max(
                    2,
                    Runtime.getRuntime()
                        .availableProcessors() / 2);
                modelLoader = Executors.newFixedThreadPool(threads, runnable -> {
                    Thread thread = new Thread(runnable, "YSMU Model Loader " + counter.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setPriority(Thread.NORM_PRIORITY - 1);
                    return thread;
                });
            }
            return modelLoader;
        }
    }

    private static ResourceLocation getModelId(ModelData data) {
        return new ResourceLocation(ysmu.MODID, data.getModelId());
    }

    /**
     * Content fingerprint of everything {@link #registerAll} installs for a model: the geometry, texture and
     * animation bytes plus the digest the server published as this model's metadata.
     * <p>
     * The GUI presentation images are part of it because {@code registerAll} indexes them too: a payload whose only
     * change is its {@code gui_background} / {@code gui_foreground} must not be skipped as "identical content is
     * already registered", or the tile would keep drawing the previous payload's images.
     * <p>
     * The GUI preview declaration ({@code preview_animation} / {@code disable_preview_rotation}) is part of it for the
     * same reason: {@code registerAll} hands it to {@code ModelPreviewRegistry}, so a payload whose only change is the
     * clip its tile plays must not be skipped either.
     * <p>
     * Returns {@code null} when no digest is available, in which case the caller registers unconditionally rather
     * than assuming that two models are equal.
     */
    @Nullable
    private static String contentSignature(ModelData data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            updateDigest(digest, data.getModel());
            updateDigest(digest, data.getTexture());
            updateDigest(digest, data.getAnimation());
            updateDigest(digest, data.getGuiImages());
            // Separated like the file names above, so the declaration cannot run into whatever is hashed next.
            digest.update(
                data.getPreviewAnimation()
                    .getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update((byte) (data.isDisablePreviewRotation() ? 1 : 0));
            digest.update(
                data.getWheelDeclarations()
                    .encode()
                    .getBytes(StandardCharsets.UTF_8));
            for (Map.Entry<String, Map<Integer, byte[]>> base : data.getPbrComponents()
                .entrySet()) {
                digest.update(
                    base.getKey()
                        .getBytes(StandardCharsets.UTF_8));
                for (Map.Entry<Integer, byte[]> role : base.getValue()
                    .entrySet()) {
                    digest.update((byte) (int) role.getKey());
                    digest.update(role.getValue());
                }
            }
            ServerModelInfo info = data.getInfo();
            String md5 = info == null ? null : info.getMd5();
            if (md5 != null) {
                digest.update(md5.getBytes(StandardCharsets.UTF_8));
            }
            return Md5Utils.toHexString(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            ysmu.LOG.warn("Cannot fingerprint YSM model {} for duplicate detection", data.getModelId(), e);
            return null;
        }
    }

    /**
     * Hashes the files of one {@code name -> bytes} map in name order. The name and the length are part of the
     * digest so that two different maps cannot hash to the same value.
     */
    private static void updateDigest(MessageDigest digest, Map<String, byte[]> files) {
        if (files == null) {
            digest.update((byte) -2);
            return;
        }
        List<String> names = new ArrayList<>(files.keySet());
        Collections.sort(names);
        for (String name : names) {
            byte[] bytes = files.get(name);
            digest.update(name.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            if (bytes == null) {
                digest.update((byte) -1);
                continue;
            }
            digest.update((byte) (bytes.length >>> 24));
            digest.update((byte) (bytes.length >>> 16));
            digest.update((byte) (bytes.length >>> 8));
            digest.update((byte) bytes.length);
            digest.update(bytes);
        }
    }

    /**
     * Parks a model's animation payload so it can be installed on first use instead of at registration.
     * <p>
     * Keyed by the model's {@code main} id only, because that is the id the engine asks for the animation file by
     * ({@link ModelIdUtil#getMainId}); the callers here hold model ids and convert. A payload that declares no
     * animations of its own clears whatever is parked or already installed under that id instead, so a re-registered
     * model cannot keep playing the previous payload's clips.
     */
    static void deferAnimations(ResourceLocation modelId, ModelData data) {
        ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
        // Anything already installed for this model belongs to the payload being replaced, so it goes first: readers
        // that ask CustomPlayerEntity.getAnimation() without installing first (the id-only users in AnimationManager)
        // would otherwise act on the previous payload's store until the new one happens to be installed. Closing the
        // stores covers both domains and the model's projectile/vehicle sub-model stores.
        releaseAnimationStores(mainId);
        AnimationPayload payload = AnimationPayload.of(data);
        // Replace the owner together with its preparation state. The old worker is free to finish
        // but cannot admit a bundle or clear the in-flight marker for this new payload.
        synchronized (GEOMETRY_STATE_LOCK) {
            if (payload.isEmpty()) {
                // Empty payloads use the built-in animations.
                PENDING_ANIMATIONS.remove(mainId);
            } else {
                // Only retain the animation inputs here, never the geometry and texture bytes.
                PENDING_ANIMATIONS.put(mainId, payload);
            }
            PREPARED_ANIMATIONS.remove(mainId);
            ANIMATION_PREPARATION_IN_FLIGHT.remove(mainId);
            ANIMATION_PREPARATION_FAILED.remove(mainId);
        }
    }

    /** Whether this model's animations are still parked; see {@link #PENDING_ANIMATIONS}. */
    public static boolean animationsPending(@Nullable ResourceLocation mainId) {
        return mainId != null && PENDING_ANIMATIONS.containsKey(mainId);
    }

    /**
     * Takes a parked animation payload, returning it exactly once.
     * <p>
     * The entry is removed before the caller installs anything, so a re-entrant request - the engine asks for an
     * animation while that same model's animations are being installed - sees a miss and falls through to whatever is
     * already in the cache rather than starting a second install.
     */
    @Nullable
    static AnimationPayload takePendingAnimations(ResourceLocation mainId) {
        synchronized (GEOMETRY_STATE_LOCK) {
            ANIMATION_PREPARATION_IN_FLIGHT.remove(mainId);
            ANIMATION_PREPARATION_FAILED.remove(mainId);
            return PENDING_ANIMATIONS.remove(mainId);
        }
    }

    /**
     * Records the calling thread as the client's, so {@link #ensureAnimations} can tell whether it is on it.
     * <p>
     * Called from the client-side entry points only. Recording it here rather than asking the game keeps the check
     * free of any client class, which is what makes it safe to reach from a host mod on a dedicated server.
     */
    public static void markClientThread() {
        clientThread = Thread.currentThread();
    }

    /**
     * Whether the calling thread is the client's.
     * <p>
     * Fails <em>open</em> while no thread has been recorded, which is deliberate: the guard exists to stop a host mod
     * on the server thread from installing animations, and a fail-closed guard would silently stop installing them on
     * the client if the recording ever moved. On a dedicated server nothing is ever parked - every writer of
     * {@link #PENDING_ANIMATIONS} is reachable only from the client - so the open case installs nothing anyway.
     */
    private static boolean isClientThread() {
        Thread known = clientThread;
        return known == null || known == Thread.currentThread();
    }

    /**
     * The animation store an animatable's animation-file id resolves to, installing that model's animations first if
     * they are still parked.
     *
     * <p>
     * The id is what an animatable answers with as its animation file ({@code CustomPlayerEntity#getAnimation}): the
     * model's {@code main} id for the body, its {@code arm} id for the first-person arm
     * ({@link AnimationDomain#isFirstPersonId}). The parent model id - and therefore the id whose parked payload has to
     * be installed - is derived from it, so the first-person arm does not need its own install path.
     *
     * <p>
     * The built-in default is made the store's fallback <b>before</b> any model store is created: its pinned stores are
     * replaced (never mutated) when they are published, so a store created earlier would keep the empty
     * pre-publication fallback for the rest of the session. That is why the default model is installed eagerly at
     * startup ({@link #loadDefaultModel}); upstream has the same ordering requirement and the same answer - the default
     * target is the one eager set ({@code .agent/perf-audit-memory.md:268-270},
     * {@code ModelRenderTargetLoader.java:370-374}). Should the default be unavailable, this answers {@code null} and
     * the caller keeps its "no animations" answer, which is what it gave before this method existed.
     *
     * <p>
     * The built-in default's own ids answer its pinned store directly: those stores outlive the connection, so unlike a
     * model store they are never closed or dropped by {@link #releaseEngineCaches}.
     *
     * @param animationFileId an animatable's animation-file id
     * @return the store, or {@code null} when it cannot be created (not the client thread, model not known yet, or the
     *         built-in default has not been published)
     */
    @Nullable
    public static AnimationStore animationStoreFor(@Nullable ResourceLocation animationFileId) {
        if (animationFileId == null || !isClientThread()) {
            // The store map is written by the client thread's install, and EntityAnimationApi is reachable from the
            // server thread; reading it there would be a read concurrent with that write.
            return null;
        }
        var preview = DetachedPreviewTarget.current(animationFileId);
        if (preview != null) return preview.animationStores()
            .get(animationFileId);
        if (isDefaultModelId(animationFileId)) {
            ensureDefaultAnimationStores();
            return registrationStore(animationFileId);
        }
        AnimationStore store = ANIMATION_STORES.get(animationFileId);
        if (store != null) {
            return store;
        }
        ensureDefaultAnimationStores();
        ensureAnimations(ModelIdUtil.getMainIdFromSubId(animationFileId));
        return ANIMATION_STORES.get(animationFileId);
    }

    /**
     * Every animation name any installed store knows, for the command completion that used to walk the engine cache's
     * files.
     *
     * <p>
     * This includes the built-in default's names through the model stores' fallback pointer (the store's
     * {@code names()}
     * is local plus fallback, like upstream's {@code AnimationStore#keySet}, {@code AnimationStore.java:237-259}), so a
     * model that inherits a clip still offers it in the suggestion list - exactly what the old merged files answered.
     *
     * <p>
     * Safe from any thread: on the client thread it computes the answer from the stores, everywhere else it answers the
     * client thread's last published {@link #INSTALLED_ANIMATION_NAMES snapshot} (1.7.10 command completion runs on the
     * integrated server's thread). A dedicated server has no client stores at all, so its snapshot is empty - the same
     * answer the old engine-cache read gave there.
     */
    public static Set<String> allAnimationNames() {
        if (!isClientThread()) {
            return INSTALLED_ANIMATION_NAMES;
        }
        Set<String> names = new LinkedHashSet<>();
        for (AnimationStore store : ANIMATION_STORES.values()) {
            names.addAll(store.names());
        }
        for (String domain : AnimationDomain.ALL) {
            names.addAll(
                DefaultAnimationStores.instance()
                    .store(domain)
                    .names());
        }
        return names;
    }

    /**
     * Republishes the cross-thread mirrors after a change to {@link #ANIMATION_STORES} or the pinned default stores;
     * see {@link #INSTALLED_ANIMATION_NAMES} and {@link #INSTALLED_ANIMATION_STORE_IDS}. Client thread only, called
     * from
     * the store lifecycle points.
     */
    private static void refreshInstalledAnimationNames() {
        // allAnimationNames already assembles a fresh client-thread set across every installed store.
        INSTALLED_ANIMATION_NAMES = Collections.unmodifiableSet(allAnimationNames());
        Set<ResourceLocation> ids = new LinkedHashSet<>(ANIMATION_STORES.keySet());
        ResourceLocation defaultModelId = new ResourceLocation(ysmu.MODID, BUILT_IN_DEFAULT_MODEL);
        for (String domain : AnimationDomain.ALL) {
            ids.add(AnimationDomain.animationFileId(defaultModelId, domain));
        }
        INSTALLED_ANIMATION_STORE_IDS = Collections.unmodifiableSet(ids);
    }

    /**
     * Whether an animatable's animation-file id currently has a store; safe from any thread (answers the client
     * thread's last published mirror, see {@link #INSTALLED_ANIMATION_STORE_IDS}).
     *
     * <p>
     * This is the "is my own file installed?" question {@code CustomPlayerEntity#getAnimation} asks: while the answer
     * is
     * no, the animatable reports the built-in default's animation id so the engine keeps drawing the default clips
     * until
     * the model's own store exists - the same substitution the merged-file lookup used to drive.
     */
    public static boolean isAnimationStoreInstalled(@Nullable ResourceLocation animationFileId) {
        return animationFileId != null && INSTALLED_ANIMATION_STORE_IDS.contains(animationFileId);
    }

    /**
     * Installs the built-in default model's animations if that has not happened yet, so its pinned stores exist before
     * any model store captures them as a fallback; see {@link #animationStoreFor}.
     *
     * <p>
     * The default is normally installed eagerly by {@link #loadDefaultModel}; this covers the paths that reach a store
     * first (a client that disabled the eager install, a reload that dropped it, or an API call before startup
     * finished)
     * and is a two-boolean check once it has run.
     */
    private static void ensureDefaultAnimationStores() {
        DefaultAnimationStores stores = DefaultAnimationStores.instance();
        if (stores.isPublished(AnimationDomain.MAIN) && stores.isPublished(AnimationDomain.FIRST_PERSON)) {
            return;
        }
        ensureAnimations(ModelIdUtil.getMainId(new ResourceLocation(ysmu.MODID, BUILT_IN_DEFAULT_MODEL)));
    }

    /**
     * Publishes one payload's per-domain stores from the payload's own binders.
     *
     * <p>
     * Called before the default model's clips are merged into the legacy files: the store must hold only the model's
     * <b>own</b> clips, because a name it does not define is answered by the fallback store, not by a copy. The
     * fallback is the built-in default's pinned store for the same domain - upstream's per-domain fallback
     * ({@code ModelRenderTargetLoader.java:375-379}, {@code DefaultAnimationKey.java:36-38}) - and the built-in default
     * model's own stores have none (they <em>are</em> the fallback).
     *
     * <p>
     * Each binder holds the payload's file (its parsed JSON tree, or the binary channel's structures) and binds one
     * clip on demand - upstream's per-animation {@code AnimationSource}/{@code AnimationBinder} seam
     * ({@code AnimationStore.java:48-108,338-341}), collapsed into one binder per payload file because the port's
     * payload carries whole files. The legacy merged files are still built next to this for the readers that have not
     * been migrated yet; removing them is the last step of {@code .agent/plan-animation-store-port.md} M3.
     */
    private static void installAnimationStores(ResourceLocation id, ResourceLocation baseId,
        Map<String, List<AnimationBinder>> bindersByDomain, Map<String, Set<String>> binderNamesByDomain) {
        boolean builtInDefault = isDefaultModelId(id);
        if (builtInDefault) {
            // The default model's own ids resolve to the pinned stores (see animationStoreFor), so it needs no lazy
            // store
            // of its own: building one would hold a second copy of its source for the whole session and nothing reads
            // it.
            return;
        }
        ensureDefaultAnimationStores();
        DefaultAnimationStores pinned = DefaultAnimationStores.instance();
        for (String domain : AnimationDomain.ALL) {
            List<AnimationBinder> binders = bindersByDomain.get(domain);
            // A domain the default does not publish yet gets no fallback rather than a pointer to the store that is
            // about to be replaced; a model whose own store has no fallback simply answers its own names until the
            // default is published (which the eager default install makes happen before any synced model registers).
            AnimationStore fallback = !pinned.isPublished(domain) ? null : pinned.store(domain);
            ANIMATION_STORES.put(
                AnimationDomain.animationFileId(baseId, domain),
                createAnimationStore(binders, binderNamesByDomain.get(domain), fallback));
        }
        refreshInstalledAnimationNames();
    }

    public static AnimationStore createAnimationStore(List<AnimationBinder> binders, Set<String> names,
        @Nullable AnimationStore fallback) {
        return AnimationStore.lazy(names, AnimationBinder.composite(binders), fallback);
    }

    /** ModelRenderTargetLoader.java:481-503,528-541. A replacement borrows only from its full match-set domain. */
    private static void installSubModelAnimationStores(ResourceLocation baseId, Map<String, String> domains,
        Map<ResourceLocation, List<AnimationBinder>> subModelBinders,
        Map<ResourceLocation, Set<String>> subModelNames) {
        // The player stores already published their name snapshot. Most packs add no sub-entity stores.
        if (domains.isEmpty() && subModelBinders.isEmpty()) return;
        var defaults = DefaultAnimationStores.instance();
        boolean intrinsic = isDefaultModelId(baseId);
        // A fully inherited target has no local animation file, so walking the binders alone would lose it.
        Map<ResourceLocation, String> targets = new LinkedHashMap<>();
        domains.forEach((key, domain) -> {
            boolean projectile = key.startsWith(PROJECTILE_KEY_PREFIX);
            if (!projectile && !key.startsWith(VEHICLE_KEY_PREFIX)) return;
            var target = ModelIdUtil.getSubModelId(baseId, key);
            if (!intrinsic && defaults.replacementSource(domain) == null) {
                // ModelRenderTargetLoader.java:498-503 rejects this target alone. Keep the declaration
                // so prepareReplacement can resolve a real request, including after a cache eviction.
                subModelBinders.remove(target);
                ANIMATION_STORES.remove(target);
                return;
            }
            targets.put(target, domain);
            subModelBinders.computeIfAbsent(target, ignored -> new ArrayList<>());
        });
        for (Map.Entry<ResourceLocation, List<AnimationBinder>> entry : subModelBinders.entrySet()) {
            ResourceLocation target = entry.getKey();
            String domain = targets.get(target);
            var names = subModelNames.getOrDefault(target, Collections.emptySet());
            var source = domain == null ? null : defaults.replacementSource(domain);
            if (intrinsic && domain != null) {
                if (source == null) {
                    var warnings = new ArrayList<AnimationStore.ExpressionWarning>();
                    var file = eagerAnimationFile(entry.getValue(), names, warnings);
                    source = defaults.publishReplacement(domain, file, warnings);
                }
                ANIMATION_STORES.put(target, source);
            } else {
                // Legacy 1.7 payloads may only carry a local file, without an original target descriptor.
                // Preserve that file without guessing a domain from the split renderer id.
                ANIMATION_STORES.put(target, createAnimationStore(entry.getValue(), names, source));
            }
        }
        refreshInstalledAnimationNames();
    }

    /**
     * Installs a model's animations if they are still parked, and does nothing otherwise.
     * <p>
     * This is called from the engine's animation lookup, so it runs on every frame for whatever animation is
     * playing; after the first call it is a single lookup in a map that holds only the models not yet drawn.
     *
     * <p>
     * <b>The parse waits for the loader thread.</b> The animation graph of a model is built off the client thread by
     * {@link #requestAnimationPreparation} (scheduled when the model is first wanted for drawing). If that bundle is
     * not ready yet, this answers "not installed" and returns: the engine then keeps the model on the built-in default
     * animation fallback ({@code CustomPlayerEntity#getAnimation}) and asks again next frame, exactly as it does for a
     * model whose geometry is still being built. The first call also schedules the preparation itself, so a model
     * that was never requested for drawing cannot end up parked forever.
     * <p>
     * The alternative - the previous behaviour - parsed the whole graph inline the first time a model was seen. A
     * spark profile of the model-selection screen measured that at ~4.2 s of client-thread JSON/Molang parsing while
     * the tiles of one page installed their animations. Upstream builds a render target's animations as part of
     * loading that target off-thread and only installs a ready target
     * ({@code model/resource/client/render/ModelRenderTargetLoader.java:232-253};
     * {@code EntityModelBinding#synchronize:145-167} keeps the old target until the new one is ready), so deferring is
     * its shape. Preparation failure falls back to the inline install (one attempt, then
     * {@link #ANIMATION_PREPARATION_FAILED} keeps it from being retried); with the loader disabled there is no failure
     * at all - the scheduling throws synchronously and the install happens inline as before.
     */
    public static void ensureAnimations(@Nullable ResourceLocation mainId) {
        if (DetachedPreviewTarget.current(mainId) != null) return;
        if (mainId == null) {
            return;
        }
        if (!isClientThread()) {
            // Installing parses JSON and writes several tables the client thread reads every frame, including the
            // engine's plain-HashMap animation cache. This method is reachable from EntityAnimationApi, which a host
            // mod may call from the server thread and which promises to answer rather than throw, so it must not
            // install from there. The caller simply sees "not installed", which is the answer it got before
            // installation became lazy; the render path installs it on the client thread the moment the model is
            // drawn.
            return;
        }
        AnimationPayload animations = PENDING_ANIMATIONS.get(mainId);
        if (animations == null && !isAnimationStoreInstalled(mainId)) {
            ResourceLocation baseId = ModelIdUtil.getParentModelId(mainId);
            ModelData catalogData = CATALOG_CONTENT.get(baseId);
            if (catalogData != null && CATALOG_ANIMATIONS_ACTIVATED.add(baseId)) {
                deferAnimations(baseId, catalogData);
                animations = PENDING_ANIMATIONS.get(mainId);
            }
        }
        if (animations == null) {
            // Nothing parked: either this model's animations are already installed, or it declares none of its own
            // and reads the built-in default. The eviction seam is the animation half of ensureGeometry's.
            keepAnimationsResident(mainId);
            return;
        }
        PreparedAnimations prepared = PREPARED_ANIMATIONS.get(mainId);
        if (prepared != null && prepared.payload() != animations) {
            // Built from a payload that has since been replaced; installing it would show the older bytes.
            prepared = null;
        }
        if (prepared == null && deferAnimationsUntilPrepared(mainId, animations)) {
            return;
        }
        installPendingAnimations(mainId);
    }

    /**
     * Installs a model's parked animations on the calling (client) thread without waiting for the loader-thread
     * bundle; see {@link #ensureAnimations} for the deferred path and why it exists.
     * <p>
     * Two callers need the old synchronous answer: the eager path that publishes the built-in default model, which
     * must be drawable immediately, and the host-facing {@code EntityAnimationApi}, whose "does this model define clip
     * X" answer was immediate before the deferral. The first call for a model pays the inline parse, exactly as
     * before.
     */
    public static void ensureAnimationsImmediately(@Nullable ResourceLocation mainId) {
        if (mainId == null || !isClientThread()) {
            return;
        }
        installPendingAnimations(mainId);
    }

    /**
     * The install half of {@link #ensureAnimations}: takes the parked payload once (a re-entrant request during the
     * install sees the miss and falls through to the cache) and replays the port's install rule, with the
     * loader-thread bundle when it describes exactly that payload.
     */
    private static void installPendingAnimations(ResourceLocation mainId) {
        // ModelRenderTargetLoader.java:498-503. A store captures its fallback at construction. While startup
        // is preparing the required source leave other payloads parked so they cannot permanently miss it.
        if (!isDefaultModelId(mainId) && isFallbackInitializing()) {
            var defaults = DefaultAnimationStores.instance();
            if (!defaults.isPublished(AnimationDomain.MAIN) || !defaults.isPublished(AnimationDomain.FIRST_PERSON))
                return;
        }
        // Take once, after the caller's decision: a deferred call leaves the payload parked for the next frame.
        AnimationPayload animations;
        PreparedAnimations prepared;
        synchronized (GEOMETRY_STATE_LOCK) {
            animations = takePendingAnimations(mainId);
            prepared = PREPARED_ANIMATIONS.remove(mainId);
        }
        if (animations == null) {
            keepAnimationsResident(mainId);
            return;
        }
        if (prepared != null && prepared.payload() != animations) {
            // Built from a payload that has since been replaced; installing it would show the older bytes.
            prepared = null;
        }
        try {
            registerAnimations(mainId, animations, prepared);
        } catch (Throwable failure) {
            // Throwable, like the geometry path: an Error from a JSON parse or a table registration would otherwise
            // escape into the engine's animation lookup on the render thread, which catches only Exception. The
            // payload is gone either way, so the model simply has no animation file of its own for this connection -
            // the same outcome it had before installation became lazy, where the one attempt happened at registration.
            ysmu.LOG.warn("Failed to register animations for model {}", mainId, failure);
            // A failed install must not be adopted: the eviction would then hold an entry the reload cannot
            // restore into the state a successful install would have produced.
            return;
        }
        // Reference wiring, adapted to this port's lazy install. The reference hands the file it just installed to
        // the asset framework at the same moment (reference ClientModelManager.java:644, inside applyPreParsed) and
        // its AssetManager.tick() touches exactly this entry to pin the built-in default (reference
        // AssetManager.java:81-82). Two gates, the same pair as publishGeo's: the switch, and the port-specific
        // reloadability test documented on hasReloadableClientCache - a payload this port cannot re-read must never
        // be adopted by a cache whose whole job is to evict it. What is cached is the animation map itself, i.e. the
        // install rule's own input - which is exactly what the parking lot keeps now (see PENDING_ANIMATIONS).
        if (AssetManager.isEnabled() && hasReloadableClientCache(mainId)) {
            AssetManager.registerAnim(mainId, animations);
        }
    }

    /**
     * Whether {@link #ensureAnimations} must wait for the loader-thread bundle instead of parsing the graph inline.
     * <p>
     * True while a preparation is running (or just got scheduled here). False when the bundle is ready (the caller
     * installs it) or when preparation already failed / no loader exists (the caller installs inline, which is the
     * pre-preparation behaviour). The checks are plain concurrent-map lookups: this runs once per drawn model per
     * frame until the install happens.
     */
    private static boolean deferAnimationsUntilPrepared(ResourceLocation mainId, AnimationPayload payload) {
        if (PREPARED_ANIMATIONS.containsKey(mainId)) {
            return false;
        }
        if (ANIMATION_PREPARATION_FAILED.contains(mainId)) {
            return false;
        }
        if (!ANIMATION_PREPARATION_IN_FLIGHT.contains(mainId)) {
            // Never requested (e.g. the model was drawn through a path that skipped requestBuild): schedule it now.
            scheduleAnimationPreparation(mainId, payload);
        }
        return true;
    }

    /**
     * The animation half of {@link #ensureGeometry}'s anti-eviction seam: a model whose animations were evicted must
     * get them back, and one that is being drawn must not be evicted at all.
     * <p>
     * Called from {@link #ensureAnimations}, which {@code CustomPlayerModel.getAnimation} reaches on every animation
     * lookup - i.e. once per drawn model per frame - and which is the port's single animation choke point, exactly as
     * {@code ensureGeometry} is for geometry. The reference instead asks at each render site
     * ({@code CustomPlayerEntity.java:198}, {@code RenderUtil.java:193}); one seam does the same job here.
     * <p>
     * Why the {@code managesAnimations} test rather than the engine cache alone: geometry has the invariant that a
     * published model's geometry is in {@code GeckoLibCache}, so "the cache has no geometry" means "it was evicted".
     * Animations have no such invariant - a model that declares no animations of its own legitimately has no file and
     * falls back to the built-in default ({@code CustomPlayerEntity.getAnimation()} answers
     * {@code DEFAULT_MAIN_ANIMATION} on a miss), and asking for a reload there would decrypt the whole payload to
     * install clips it already falls back to. {@link com.fox.ysmu.client.asset.AssetManager#managesAnimations} is
     * the record of "this subsystem adopted this model", which survives the eviction that drops the cache entry.
     * <p>
     * Both calls are gated on the switch, and the reloadability test is repeated because the "model to cache file"
     * association can be dropped by a disconnect between the adoption and this call; a stale adoption then goes
     * quiet instead of starting a load that is bound to fail.
     */
    private static void keepAnimationsResident(ResourceLocation mainId) {
        if (!AssetManager.isEnabled() || !AssetManager.managesAnimations(mainId) || !hasReloadableClientCache(mainId)) {
            return;
        }
        if (!isAnimationStoreInstalled(mainId)) {
            AssetManager.anim(mainId)
                .get();
        } else {
            AssetManager.anim(mainId)
                .touch();
        }
    }

    /**
     * Re-installs one model's animations after the per-domain files were released from the engine cache.
     * <p>
     * Client thread only, called from the asset framework's apply phase
     * ({@code client/asset/provider/AnimationProvider#apply}). It is deliberately <em>not</em> a second
     * implementation of this port's install rule: it calls {@link #registerAnimations} - the same private pipeline
     * the first install ran, and the only thing that produces the two per-domain files ({@link AnimationDomain}),
     * the per-domain default fallback and the conditions and controllers that go with them.
     * <p>
     * The reference's provider can be narrower because its model has one merged animation file: its
     * {@code apply} only puts that file into {@code GeckoLibCache} (reference
     * {@code provider/AnimationProvider.java:27-34}).
     * A merged file cannot express this port's two domains - it is the defect {@code AnimationDomain} exists to fix -
     * so the reload replays the rule with the animation map the provider just re-read. See
     * {@code .agent/phase40-eviction-members.md}.
     *
     * @param animations the payload's animation half, exactly as {@link com.fox.ysmu.client.model.AnimationPayload#of}
     *                   builds it from a {@link ModelData}
     */
    public static void reinstallAnimations(@Nullable ResourceLocation mainId, @Nullable AnimationPayload animations) {
        if (mainId == null || isDefaultModelId(mainId) || animations == null || animations.isEmpty()) {
            return;
        }
        if (!isClientThread()) {
            // Same reason as ensureAnimations: this writes the engine's caches and several per-domain tables, and
            // the apply phase that calls it runs on the client thread.
            return;
        }
        try {
            // The eviction that triggered this apply dropped the model's stores; closing the stale ones first means a
            // re-install never leaves two live stores for one id (upstream closes a target's stores when it is cleaned,
            // ModelRenderTarget.java:136-143).
            releaseAnimationStores(mainId);
            registerAnimations(mainId, animations);
        } catch (Throwable failure) {
            // Same guard as ensureAnimations': the payload is the freshly re-read one, so a failure here leaves the
            // model on the built-in default fallback rather than taking down the client thread's task queue.
            ysmu.LOG.warn("Failed to re-register animations for model {}", mainId, failure);
        }
    }

    /** Client thread. A cache entry may still be loading, or the model may have no asset-cache entry at all. */
    private static void releaseCatalogAnimations(ResourceLocation modelId) {
        ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
        AssetManager.releaseCatalogAnimations(mainId);
        if (ANIMATION_STORES.containsKey(mainId)) AnimationProvider.releaseInstalled(mainId);
    }

    /**
     * Closes and forgets one model's animation stores: the two per-domain stores plus every projectile/vehicle
     * sub-model store that belongs to it.
     *
     * <p>
     * Client thread only. Called by the eviction seam ({@code client/asset/provider/AnimationProvider#release}) when a
     * model's animation payload is released, and before a re-install. The built-in default's pinned stores are never
     * touched - they outlive every connection and are the fallback of every model store (upstream never releases the
     * default target, {@code ClientModelRenderTargetManager.java:620-632}).
     */
    public static void releaseAnimationStores(@Nullable ResourceLocation mainId) {
        if (mainId == null || !isClientThread()) {
            return;
        }
        ResourceLocation baseId = ModelIdUtil.getParentModelId(mainId);
        ResourceLocation armId = ModelIdUtil.getArmId(baseId);
        List<ResourceLocation> released = new ArrayList<>();
        for (Map.Entry<ResourceLocation, AnimationStore> entry : ANIMATION_STORES.entrySet()) {
            ResourceLocation animationFileId = entry.getKey();
            if (isDefaultModelId(animationFileId)) {
                continue;
            }
            if (animationFileId.equals(mainId) || animationFileId.equals(armId)
                || ModelIdUtil.getParentModelId(animationFileId)
                    .equals(baseId)) {
                entry.getValue()
                    .close();
                released.add(animationFileId);
            }
        }
        for (ResourceLocation animationFileId : released) {
            ANIMATION_STORES.remove(animationFileId);
            ConditionManager.release(animationFileId);
            OpenYsmAnimationControllerRegistry.release(animationFileId);
        }
        // First use parks a fresh payload and usually releases nothing. Keep the initial publication
        // of the pinned default ids but avoid rebuilding all installed names on every later demand.
        if (!released.isEmpty() || INSTALLED_ANIMATION_STORE_IDS.isEmpty()) refreshInstalledAnimationNames();
    }

    /**
     * Builds and installs a payload's geometry directly, without the loader and without the per-tick budget.
     * <p>
     * Client thread only, like everything else that writes the engine's caches. A model installed through here
     * becomes drawable only when its {@code main} geometry could be built, exactly as a publish does - without that
     * gate the model would be listed in the GUI but never drawn, because the readiness predicates are keyed on this
     * class's markers rather than on the engine's cache. No production caller today; {@link #registerAll} is the
     * entry point every sync path uses.
     */
    public static void registerGeo(ResourceLocation id, Map<String, byte[]> mapData) {
        List<BuiltGeo> built = new ArrayList<>(mapData.size());
        try {
            for (Map.Entry<String, byte[]> entry : mapData.entrySet()) {
                built.add(buildGeo(ModelIdUtil.getSubModelId(id, entry.getKey()), entry.getValue()));
            }
            if (findMainGeometry(built, id) == null) {
                discardBuiltGeometry(built);
                refuseGeometry(id, new IllegalStateException("Missing main geometry for " + id));
                return;
            }
            for (BuiltGeo geo : built) {
                if (geo != null) publishGeo(geo);
            }
        } catch (RuntimeException | Error failure) {
            // Same candidate ownership as the queued path, including a failure between sub-models.
            try {
                rollbackPublishedGeometry(built);
            } finally {
                discardBuiltGeometry(built);
            }
            throw failure;
        }
        markGeometryReady(id);
        publishTargets(built);
    }

    /**
     * ClientModelRenderTargetManager.java:379-396. Does not publish the geometry or mark its id ready.
     * The preview worker owns the returned model and releases any native handle after the draw.
     */
    public static GeoModel buildPreviewGeometry(ResourceLocation main, byte[] bytes) throws IOException {
        var built = buildGeo(main, bytes);
        if (built == null) throw new IOException("Cannot build preview geometry " + main);
        return built.model;
    }

    /** One model's geometry, baked but not yet installed; see {@link #buildGeo} and {@link #publishGeo}. */
    private static final class BuiltGeo {

        private final ResourceLocation id;
        private final GeoModel model;
        private final double heightScale;
        private final double widthScale;
        private final boolean renderLayersFirst;
        /**
         * The texture this model declares as its own default, as the full sub-model id, or {@code null} when it
         * declares none. Carried in the same {@code ysm_} property block as {@link #renderLayersFirst}; see
         * {@link #DECLARED_DEFAULT_TEXTURES} for why it exists.
         */
        @Nullable
        private final ResourceLocation declaredDefaultTexture;
        @Nullable
        private final ExtraInfo extraInfo;

        /**
         * Derives the published side tables from the built model's own properties.
         * <p>
         * {@code GeoBuilder} carries the source {@code ModelProperties} onto the {@code GeoModel} it returns
         * ({@code GeoBuilder.java:44}), so a model read back from the baked-geometry cache has everything these
         * fields need without a second copy being stored next to it.
         */
        private BuiltGeo(ResourceLocation id, GeoModel model) {
            this.id = id;
            this.model = model;
            this.heightScale = model.properties.getHeightScale();
            this.widthScale = model.properties.getWidthScale();
            this.renderLayersFirst = Boolean.TRUE.equals(model.properties.getRenderLayersFirst());
            this.declaredDefaultTexture = declaredDefaultTexture(id, model.properties.getDefaultTexture());
            this.extraInfo = model.properties.getExtraInfo();
            ModelResourceDiagnostics.prepared(id, model);
        }

        /**
         * The declared default as a bindable id, or {@code null} when the model declares none. The name is a
         * texture key of this model, the same form {@link #indexTextures} turns into an id; whether it really is one
         * of this model's textures is checked where it is used, which is what upstream's {@code containsTexture}
         * does.
         */
        @Nullable
        private static ResourceLocation declaredDefaultTexture(ResourceLocation id, @Nullable String name) {
            return name == null || name.isEmpty() ? null : ModelIdUtil.getSubModelId(id, name);
        }
    }

    /** One model's finished build, waiting to be installed on the client thread. */
    private static final class BuiltModel implements AutoCloseable {

        private final ResourceLocation modelId;
        private final List<BuiltGeo> geometry;
        private final Map<String, byte[]> textures;
        private final UploadBatch textureBindings;
        /**
         * The textures already decoded on the loader thread, keyed the same way as {@link #textures}; a texture missing
         * from here failed to decode and is left to the client thread. See {@link #buildModel}.
         */
        private final Map<String, BufferedImage> textureImages;
        private final Map<String, Map<Integer, BufferedImage>> componentImages;
        private final Map<ResourceLocation, Boolean> translucentTextures;
        /** The exact payload these bytes came from; see the identity check in {@link #publishBuiltModel}. */
        private final ModelData data;
        /** The connection this build was queued on; see {@link #publishBuiltModel}. */
        private final long generation;
        /** Whether this build's geometry was handed to the engine cache (used to avoid double native release). */
        private boolean geometryPublished;
        /** The in-flight byte/pixel reservation carried until this build reaches a terminal state. */
        @Nullable
        private final BuildBudgetLease budget;

        private BuiltModel(ResourceLocation modelId, List<BuiltGeo> geometry, Map<String, byte[]> textures,
            Map<String, BufferedImage> textureImages, Map<String, Map<Integer, BufferedImage>> componentImages,
            ModelData data, long generation) {
            this(modelId, geometry, textures, textureImages, componentImages, data, generation, null);
        }

        private BuiltModel(ResourceLocation modelId, List<BuiltGeo> geometry, Map<String, byte[]> textures,
            Map<String, BufferedImage> textureImages, Map<String, Map<Integer, BufferedImage>> componentImages,
            ModelData data, long generation, @Nullable BuildBudgetLease budget) {
            this.modelId = modelId;
            this.geometry = geometry;
            this.textures = textures;
            this.textureBindings = new UploadBatch(textures.size());
            this.textureImages = textureImages;
            this.componentImages = componentImages;
            // ModelRenderTargetLoader.java:196-206,565-584 and gfx/src/bake/baked_model.cc:389-439,771-788
            // inspect pixels during the worker bake. Keep the port's per-skin sampling rule and decoded source
            // (OuterFileTexture downsizes into a separate image). Only commit the result after the last upload.
            this.translucentTextures = computeTranslucentTextures(modelId, geometry, textureImages);
            this.data = data;
            this.generation = generation;
            this.budget = budget;
        }

        /** The terminal path returns the lease and any bindings the target did not adopt. Both are idempotent. */
        @Override
        public void close() {
            try {
                textureBindings.close();
            } finally {
                if (budget != null) budget.release();
            }
        }
    }

    /**
     * Parses and bakes one geometry file.
     * <p>
     * Pure CPU: it reads no engine cache and writes none, which is what lets {@link #buildModel} run it on the loader
     * thread. Everything it produces is a plain object that {@link #publishGeo} installs on the client thread.
     *
     * @return the baked geometry, or {@code null} when the file declares a layout this port cannot build.
     */
    @Nullable
    private static BuiltGeo buildGeo(ResourceLocation id, byte[] data) {
        try {
            // Native first: 解析 + 烘焙 + 物化一次完成（.agent/phase78-rust-native-modules.md M3）。
            // null = native 不可用/拒绝该文档/结果不一致，逐调用退回下面的 Jackson+GeoBuilder 路径。
            BuiltGeo nativeBuilt = buildGeoNative(id, data);
            if (nativeBuilt != null) {
                return nativeBuilt;
            }
            // 直接从字节数组解析JSON，而不是尝试反序列化对象
            String modelJson = new String(data, StandardCharsets.UTF_8);
            RawGeoModel rawModel = Converter.fromJsonString(modelJson);
            return buildGeo(id, rawModel);
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to register geometry " + id, e);
            return null;
        }
    }

    /**
     * Native half of {@link #buildGeo(ResourceLocation, byte[])}: bake the JSON, materialise the native
     * blob into the engine object graph and keep the handle on the model for the renderer.
     *
     * <p>
     * The native bake is only trusted when its own report and the materialised graph agree; otherwise the
     * handle is released and the Java path runs, so a bug can cost speed but never install a wrong model.
     * Every failure path frees the handle, and the success path's handle is owned by the returned
     * {@link GeoModel} ({@code nativeHandle}) and freed by the geometry release paths.
     */
    @Nullable
    private static BuiltGeo buildGeoNative(ResourceLocation id, byte[] data) {
        if (!NativeGeometry.isUsable()) {
            return null;
        }
        long handle = NativeGeometry.bake(data, 0);
        if (handle == 0L) {
            return null;
        }
        try {
            int[] info = NativeGeometry.info(handle);
            byte[] blob = NativeGeometry.blob(handle);
            if (info.length != 4 || blob == null) {
                return null;
            }
            GeoModel model = NativeGeometryReader.read(blob);
            if (!isNativeModelConsistent(model, info)) {
                ysmu.LOG.warn("Native geometry bake for {} disagrees with its own report; using the Java bake", id);
                return null;
            }
            // The v1 native blob predates this host metadata. Read only its description, without building
            // another geometry tree or changing the native ABI; the POJO/Java bake already retains the field.
            model.properties.setOriginVersion(readOriginVersion(data));
            model.nativeHandle = handle;
            BuiltGeo built = new BuiltGeo(id, model);
            handle = 0L;
            return built;
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to materialise native geometry " + id + "; using the Java bake", e);
            return null;
        } finally {
            // ModelRenderTargetLoader.java:559-584. The caller cannot own a failed construction,
            // including an Error that must propagate to the worker's transient-failure path.
            NativeGeometry.release(handle);
        }
    }

    private static Integer readOriginVersion(byte[] data) throws IOException {
        try (JsonReader reader = new JsonReader(
            new InputStreamReader(new ByteArrayInputStream(data), StandardCharsets.UTF_8))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("minecraft:geometry".equals(name)) {
                    reader.beginArray();
                    if (reader.hasNext()) return readGeometryOrigin(reader);
                    reader.endArray();
                } else if (name.startsWith("geometry.")) {
                    return readGeometryOrigin(reader);
                } else reader.skipValue();
            }
        }
        return ModelOriginVersion.CURRENT;
    }

    private static Integer readGeometryOrigin(JsonReader reader) throws IOException {
        reader.beginObject();
        while (reader.hasNext()) {
            if ("description".equals(reader.nextName())) {
                reader.beginObject();
                while (reader.hasNext()) {
                    if ("ysm_origin_version".equals(reader.nextName())) return reader.nextInt();
                    reader.skipValue();
                }
                reader.endObject();
            } else reader.skipValue();
        }
        reader.endObject();
        return ModelOriginVersion.CURRENT;
    }

    /**
     * Cross-checks a materialised native model against the bake's own {@code info} report: the bone count
     * must match, every bone must carry a unique depth-first index in {@code [0, boneCount)}, and the cube
     * and quad counts must agree. A mismatch means the Java reader and the Rust writer disagree about the
     * blob, which is exactly the case where the Java bake must take over.
     */
    private static boolean isNativeModelConsistent(GeoModel model, int[] info) {
        if (model == null || model.properties == null
            || model.topLevelBones == null
            || info[0] <= 0
            || info[1] < 0
            || info[2] < 0) {
            return false;
        }
        int[] counts = new int[3];
        boolean[] seen = new boolean[info[0]];
        for (GeoBone root : model.topLevelBones) {
            if (!countNativeGeometry(root, counts, seen)) {
                return false;
            }
        }
        return counts[0] == info[0] && counts[1] == info[1] && counts[2] == info[2];
    }

    /** Depth-first count used by {@link #isNativeModelConsistent}; also rejects cycles/duplicate indices. */
    private static boolean countNativeGeometry(GeoBone bone, int[] counts, boolean[] seen) {
        if (bone == null) {
            return false;
        }
        int index = bone.nativeBoneIndex;
        if (index < 0 || index >= seen.length || seen[index]) {
            return false;
        }
        seen[index] = true;
        counts[0]++;
        for (GeoCube cube : bone.childCubes) {
            if (cube == null) {
                continue;
            }
            counts[1]++;
            for (GeoQuad quad : cube.quads) {
                if (quad != null) {
                    counts[2]++;
                }
            }
        }
        for (GeoBone child : bone.childBones) {
            if (!countNativeGeometry(child, counts, seen)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses and bakes one geometry file from an already-parsed engine POJO.
     * <p>
     * Same body as the byte overload below the parse: the byte form exists only because a payload may still carry
     * JSON (folder models, the legacy encrypted container, the built-in default). The OpenYSM binary channel hands the
     * POJO straight in, which is what removes the "structure -> pretty JSON -> Gson" round trip from the load path.
     */
    @Nullable
    private static BuiltGeo buildGeo(ResourceLocation id, RawGeoModel rawModel) {
        try {
            if (rawModel.nativeResource != null) {
                long handle = rawModel.nativeResource.bake(rawModel.nativeIncludeModelInfo);
                try {
                    GeoModel model = NativeGeometryReader.readSkeleton(handle);
                    model.properties = rawModel.getMinecraftGeometry()[0].getProperties();
                    model.nativeHandle = handle;
                    return new BuiltGeo(id, model);
                } catch (RuntimeException | Error failure) {
                    NativeGeometry.release(handle);
                    throw failure;
                }
            }
            // MON-01: whether this port attempts a layout is the engine's decision, not a second table kept here.
            // The previous local whitelist is what made every 1.8.0/1.10.0 model disappear.
            FormatVersion formatVersion = rawModel.getFormatVersion();
            if (formatVersion == null || !formatVersion.isSupportedLayout()) {
                warnUnsupportedLayout(id, formatVersion);
                return null;
            }
            RawGeometryTree rawGeometryTree = RawGeometryTree.parseHierarchy(rawModel);
            GeoModel geoModel = GeoBuilder.getGeoBuilder(id.getResourceDomain())
                .constructGeoModel(rawGeometryTree);
            return new BuiltGeo(id, geoModel);
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to register geometry " + id, e);
            return null;
        }
    }

    /**
     * The sub-model keys of one payload, JSON bytes and pre-parsed POJOs merged in payload order.
     * <p>
     * A payload uses one form for all of its geometry files - the binary channel carries no bytes at all and the
     * folder/legacy channels carry no POJOs - but the two-overload build path stays tolerant of a mix, because that
     * keeps the invariant local to this method instead of in every caller.
     */
    private static Set<String> geometryKeys(ModelData data) {
        // Both immutable input maps already own ordered keys. Binary models with many sub-entities
        // previously performed a linear contains scan per key, even for an empty JSON input.
        Set<String> json = data.getModel()
            .keySet();
        Set<String> structured = data.getPreParsedGeometry()
            .keySet();
        if (json.isEmpty()) return structured;
        if (structured.isEmpty()) return json;
        Set<String> keys = new LinkedHashSet<>(json);
        keys.addAll(structured);
        return keys;
    }

    /** Builds one sub-model from whichever form the payload carries; see {@link #geometryKeys(ModelData)}. */
    @Nullable
    private static BuiltGeo buildGeometry(ResourceLocation modelId, ModelData data, String key) {
        BuiltGeo built = buildGeometryAsset(modelId, data, key);
        if (built == null || !"main".equals(key) || data.getPlayerPhysics() == null) return built;
        // ModelRenderTargetLoader.java:576-584 owns main before binding physics. The outer build list
        // cannot take ownership until this method returns, including on a geometry cache hit.
        boolean transferred = false;
        try {
            var bones = new ArrayList<String>();
            var pending = new ArrayDeque<>(built.model.topLevelBones);
            while (!pending.isEmpty()) {
                var bone = pending.removeFirst();
                bones.add(bone.getName());
                for (int i = bone.childBones.size() - 1; i >= 0; --i) pending.addFirst(bone.childBones.get(i));
            }
            built.model.playerPhysics = data.getPlayerPhysics()
                .prepare(bones);
            transferred = true;
            return built;
        } catch (IOException | IllegalArgumentException failure) {
            throw new IllegalArgumentException("Cannot compile physics for " + modelId, failure);
        } finally {
            if (!transferred) releaseNativeGeometry(built.model);
        }
    }

    // ContentStorageBinding.java:41-51, ModelStorageInfra.java:36-55,148-179, RegionalBakeStores.java:21-39.
    // A server can deliver a name also present locally. The registration owns its provenance, not the name.
    // An evicted OpenYSM file is reopened under "l:<cachePath>". Use its original advertised identity across
    // instances, and never attach an obsolete worker's bytes to a replacement registration.
    @Nullable
    private static String sharedBakeIdentity(ResourceLocation modelId, @Nullable String identity) {
        if (identity == null || identity.isEmpty() || !GlobalCache.enabled()) return null;
        CatalogLocation location = ModelIdentities.location(modelId);
        if (!CONNECTION_REGISTERED_MODELS.contains(modelId)
            && (location == null || location.root() != CatalogRoot.GLOBAL)) return null;
        String registered = REGISTERED_MODEL_CONTENT.get(modelId);
        if (identity.equals(registered)) return registered;
        String path = CACHED_MODEL_MD5.get(ModelIdUtil.getMainId(modelId));
        return path != null && identity.equals("l:" + path) ? registered : null;
    }

    @Nullable
    private static BuiltGeo buildGeometryAsset(ResourceLocation modelId, ModelData data, String key) {
        ResourceLocation subModelId = ModelIdUtil.getSubModelId(modelId, key);
        String identity = data.getBakeIdentity();
        // The digest is only worth computing when the cache is on; it walks the same arrays the bake will.
        boolean caching = identity != null && !identity.isEmpty() && BakedGeometryCache.isEnabled();
        RawGeoModel preParsed = data.getPreParsedGeometry()
            .get(key);
        // Decoded native resources already own the baked source. A Java snapshot would lose its handle.
        if (preParsed != null && preParsed.nativeResource != null) return buildGeo(subModelId, preParsed);
        String sharedIdentity = caching ? sharedBakeIdentity(modelId, identity) : null;
        boolean shared = sharedIdentity != null;
        if (shared) identity = sharedIdentity;
        if (preParsed != null) {
            String digest = caching ? BakedGeometryCache.geometryDigest(preParsed) : null;
            BuiltGeo cached = cachedGeometry(subModelId, identity, key, digest, shared);
            if (cached != null) {
                return cached;
            }
            BuiltGeo built = buildGeo(subModelId, preParsed);
            rememberGeometry(identity, key, digest, built, shared);
            return built;
        }
        byte[] bytes = data.getModel()
            .get(key);
        if (bytes == null) {
            return null;
        }
        String digest = caching ? BakedGeometryCache.bytesDigest(bytes) : null;
        BuiltGeo cached = cachedGeometry(subModelId, identity, key, digest, shared);
        if (cached != null) {
            return cached;
        }
        BuiltGeo built = buildGeo(subModelId, bytes);
        rememberGeometry(identity, key, digest, built, shared);
        return built;
    }

    /**
     * A previously baked geometry for exactly these bytes, or {@code null} when the cache has no usable entry.
     * <p>
     * The hit is logged because it is the visible difference this cache makes: the model still appears in the same
     * frame it would have anyway, only without the bake that used to run first.
     */
    @Nullable
    private static BuiltGeo cachedGeometry(ResourceLocation subModelId, @Nullable String identity, String key,
        @Nullable String digest, boolean shared) {
        if (identity == null || digest == null) {
            return null;
        }
        GeoModel cached = BakedGeometryCache.load(identity, key, digest, shared);
        if (cached == null) {
            return null;
        }
        ysmu.LOG.info("YSM bake cache hit {}", subModelId);
        return new BuiltGeo(subModelId, cached);
    }

    /** Writes a finished bake to the disk cache; a failed or skipped write never affects this session's geometry. */
    private static void rememberGeometry(@Nullable String identity, String key, @Nullable String digest,
        @Nullable BuiltGeo built, boolean shared) {
        if (identity == null || digest == null || built == null) {
            return;
        }
        try {
            BakedGeometryCache.store(identity, key, digest, built.model, shared);
        } catch (RuntimeException | Error failure) {
            // A failed cache write can abort buildGeometryAsset before its caller receives this bake.
            releaseNativeGeometry(built.model);
            throw failure;
        }
    }

    // GeoModel.java:27-44. Both normal publication and the eviction reload have the sub-model key.
    public static void bindLocators(ResourceLocation id, GeoModel model) {
        String part = ModelIdUtil.getSubNameFromId(id);
        if ("main".equals(part)) model.bindLocators(PlayerLocator.get());
        else if ("arm".equals(part)) model.bindLocators(FirstPersonLocator.get());
        else if (part.startsWith("projectile_")) model.bindLocators(ProjectileLocator.get());
        else if (part.startsWith("vehicle_")) model.bindLocators(VehicleLocator.get());
    }

    /** Installs one baked geometry file; client thread only. */
    private static void publishGeo(@Nullable BuiltGeo built) {
        if (built == null) {
            return;
        }
        // A replaced model no longer has an engine owner to release its handle.
        bindLocators(built.id, built.model);
        GeoModel replaced = GeckoLibCache.getInstance()
            .getGeoModels()
            .put(built.id, built.model);
        if (replaced != null && replaced != built.model) {
            releaseNativeGeometry(replaced);
        }
        SCALE_INFO.put(built.id, Pair.of(built.heightScale, built.widthScale));
        RENDER_LAYERS_FIRST.put(built.id, built.renderLayersFirst);
        // Self-healing: a payload that declares no default must not inherit the previous bytes' declaration, so the
        // absence removes rather than merely skipping the put. The invalidation sites drop it too, for the ids this
        // build does not publish.
        if (built.declaredDefaultTexture == null) {
            DECLARED_DEFAULT_TEXTURES.remove(built.id);
        } else {
            DECLARED_DEFAULT_TEXTURES.put(built.id, built.declaredDefaultTexture);
        }
        EXTRA_INFO.put(built.id, handleExtraInfo(built.id, built.extraInfo));
        // The information screen wants the same block, keyed by the model rather than by its main/arm
        // sub-model. The richer author list (with avatars) arrives separately over the OpenYSM channel.
        ClientModelMetadataRegistry.acceptExtraInfo(ModelIdUtil.getParentModelId(built.id), built.extraInfo);
        String[] extraAnimationNames = built.extraInfo == null ? null : built.extraInfo.getExtraAnimationNames();
        if (extraAnimationNames != null && extraAnimationNames.length > 0) {
            EXTRA_ANIMATION_NAME.put(built.id, extraAnimationNames);
        }
        ysmu.LOG.info(
            "YSM client registered geometry {}: heightScale={}, widthScale={}, hasExtraInfo={}, extraAnimationNames={}",
            built.id,
            built.heightScale,
            built.widthScale,
            built.extraInfo != null,
            extraAnimationNames != null ? extraAnimationNames.length : 0);
        // Reference wiring: applyPreParsed hands every installed geometry to AssetManager
        // (reference ClientModelManager.java:599). Gated twice for the same reason as every other
        // AssetManager call site: with Config.ENABLE_IDLE_ASSET_EVICTION off the subsystem must do
        // nothing at all. The reloadability test is the port-specific safety gate documented on
        // hasReloadableClientCache: a geometry the port cannot re-read must never be adopted by a
        // cache whose whole job is to evict it.
        if (AssetManager.isEnabled() && hasReloadableClientCache(built.id)) {
            AssetManager.registerGeo(built.id, built.model);
        }
    }

    /**
     * Releases the native geometry handle a baked model owns, if any.
     *
     * <p>
     * A handle is only set on models materialised by {@link #buildGeoNative} and is transient on
     * {@link GeoModel}, so a model that came from the Java bake or from the baked-geometry cache is a
     * cheap no-op. Calling it twice (or after {@code NativeGeometry.releaseAll}) is safe: the field is
     * cleared first and the native registry drops an unknown handle silently.
     */
    public static void releaseNativeGeometry(@Nullable GeoModel model) {
        if (model == null) {
            return;
        }
        long handle = model.nativeHandle;
        if (handle != 0L) {
            model.nativeHandle = 0L;
            NativeGeometry.release(handle);
        }
        ModelResourceDiagnostics.released(model);
    }

    /**
     * Reports a geometry file this port cannot build, once per declared version.
     * <p>
     * The version gate itself delegates to {@link FormatVersion#isSupportedLayout()}, so this only fires for a
     * file that declares no usable {@code format_version} at all: a value the enum cannot represent is already
     * rejected inside the engine's converter and logged by the caller's catch block.
     * <p>
     * Note that the gate only decides whether a layout is attempted. Whether the engine's geometry tree can parse
     * a newer Bedrock layout is a separate engine-side question, so passing this gate is not a promise that such a
     * model builds - it only stops this port from silently skipping a compatible one.
     */
    private static void warnUnsupportedLayout(ResourceLocation id, @Nullable FormatVersion version) {
        String key = String.valueOf(version);
        if (WARNED_UNSUPPORTED_LAYOUTS.putIfAbsent(key, Boolean.TRUE) == null) {
            ysmu.LOG.warn(
                "YSM client cannot build geometry {}: the engine does not support its declared layout ({}); skipping",
                id,
                version == null ? "no format_version" : version);
        }
    }

    public static void registerTexture(ResourceLocation id, Map<String, byte[]> mapData) {
        indexTextures(id, mapData);
        try (UploadBatch textures = new UploadBatch(mapData.size())) {
            if (uploadTextures(
                textures,
                id,
                mapData,
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap())) {
                textures.commit();
            }
        }
    }

    /** Records which textures a model has, without uploading them; this is the index the selection screen lists. */
    private static void indexTextures(ResourceLocation id, Map<String, byte[]> mapData) {
        List<ResourceLocation> textures = Lists.newArrayList();
        for (String name : mapData.keySet()) {
            // A sub-entity's own texture travels in the same payload map - its key carries the match id, see
            // RawYsmModelAdapter - but it is not one of the player's skins. Upstream keeps each render target's
            // textures to itself: the player gets files.player.texture
            // (format/parser/RawModelAssembler.java:189-200) and a projectile/vehicle target gets its own single
            // "default" texture (:274-280), so it never even has the name to offer. Listing one here let a player pick
            // an arrow's art as their model's skin, and inflated the texture count beside the tile.
            if (ModelData.isSubEntityTextureKey(name)) {
                continue;
            }
            textures.add(ModelIdUtil.getSubModelId(id, name));
        }
        MODELS.put(id, textures);
    }

    /**
     * Records the projectile sub-entities a model declares, so the arrow renderer can ask "does this model have a
     * projectile for the entity I am drawing, and which texture is its own".
     * <p>
     * Both answers come out of the payload's key naming, which {@code RawYsmModelAdapter} produces:
     * {@code projectile_<matchId>} for the geometry and {@code projectile_<matchId>_<file>.png} for the textures. The
     * geometry and textures themselves are installed by the ordinary build and upload paths; this only records how to
     * find them.
     */
    private static void indexProjectiles(ResourceLocation modelId, ModelData data) {
        List<String> matchIds = new ArrayList<>();
        for (String key : geometryKeys(data)) {
            if (key.startsWith(PROJECTILE_KEY_PREFIX)) {
                String matchId = key.substring(PROJECTILE_KEY_PREFIX.length());
                if (!matchId.isEmpty()) {
                    matchIds.add(matchId);
                }
            }
        }
        if (matchIds.isEmpty()) {
            // Assigned rather than skipped, so a re-registration that drops the projectiles stops answering with the
            // previous payload's list.
            PROJECTILE_MODEL_IDS.remove(modelId);
            PROJECTILE_TEXTURE_IDS.remove(modelId);
            return;
        }
        PROJECTILE_MODEL_IDS.put(modelId, matchIds);

        int textureCount = indexReplacementTextures(modelId, data, PROJECTILE_KEY_PREFIX, PROJECTILE_TEXTURE_IDS);
        if (Config.DEBUG_MODEL_LOAD) {
            ysmu.LOG.info(
                "YSM client indexed projectile sub-entities for {}: match={}, textures={}",
                modelId,
                matchIds,
                textureCount);
        }
    }

    /**
     * Records the vehicle sub-entities a model declares, so {@code VehicleRenderer} can ask "does this model have a
     * vehicle for the entity I am drawing, and which texture is its own".
     * <p>
     * Both answers come out of the payload's key naming, which {@code RawYsmModelAdapter} produces:
     * {@code vehicle_<matchId>} for the geometry and {@code vehicle_<matchId>_<file>.png} for the textures. The match
     * id is kept exactly as the pack wrote it (a leading {@code #} included, e.g. {@code #minecraft:boat}), because
     * that same string is the one embedded in the sub-model id the renderer has to build.
     */
    private static void indexVehicles(ResourceLocation modelId, ModelData data) {
        List<String> matchIds = new ArrayList<>();
        for (String key : geometryKeys(data)) {
            if (key.startsWith(VEHICLE_KEY_PREFIX)) {
                String matchId = key.substring(VEHICLE_KEY_PREFIX.length());
                if (!matchId.isEmpty()) {
                    matchIds.add(matchId);
                }
            }
        }
        if (matchIds.isEmpty()) {
            // Assigned rather than skipped, so a re-registration that drops the vehicles stops answering with the
            // previous payload's list.
            VEHICLE_MODEL_IDS.remove(modelId);
            VEHICLE_TEXTURE_IDS.remove(modelId);
            return;
        }
        VEHICLE_MODEL_IDS.put(modelId, matchIds);

        int textureCount = indexReplacementTextures(modelId, data, VEHICLE_KEY_PREFIX, VEHICLE_TEXTURE_IDS);
        if (Config.DEBUG_MODEL_LOAD) {
            ysmu.LOG.info(
                "YSM client indexed vehicle sub-entities for {}: match={}, textures={}",
                modelId,
                matchIds,
                textureCount);
        }
    }

    /** A newly accepted sidecar row uses the same texture index as a full payload. */
    public static int indexReplacementTextures(ResourceLocation modelId, ModelData data, String prefix,
        Map<ResourceLocation, List<ResourceLocation>> index) {
        return indexReplacementTextures(
            modelId,
            data.getTexture()
                .keySet(),
            prefix,
            index);
    }

    private static int indexReplacementTextures(ResourceLocation modelId, Set<String> names, String prefix,
        Map<ResourceLocation, List<ResourceLocation>> index) {
        List<ResourceLocation> textures = new ArrayList<>();
        for (String name : names) {
            if (name.startsWith(prefix)) textures.add(ModelIdUtil.getSubModelId(modelId, name));
        }
        if (textures.isEmpty()) index.remove(modelId);
        else index.put(modelId, textures);
        return textures.size();
    }

    /**
     * Uploads every texture of a model.
     * <p>
     * A texture the game cannot decode is <em>not</em> a failure here: {@code TextureManager.loadTexture} catches the
     * decode error, maps the id to its shared missing texture and returns false, and that id is still registered, so
     * the model publishes and shows a missing-texture patch - which is what {@code dev} did too. The return value is
     * therefore not "were they all decodable" but "did none of them fail abnormally", and only an abnormal failure -
     * a {@code Throwable} escaping the registration, which would otherwise take the client tick down - makes the
     * caller refuse the model.
     *
     * @param decoded images already decoded on the loader thread, keyed like {@code mapData}; a texture missing from
     *                here is decoded on this thread, which is what the eager path and a failed decode do.
     * @return whether every texture got as far as the texture manager.
     */
    private static boolean uploadTextures(UploadBatch bindings, ResourceLocation id, Map<String, byte[]> mapData,
        Map<String, BufferedImage> decoded, Map<String, Map<Integer, byte[]>> components,
        Map<String, Map<Integer, BufferedImage>> componentImages) {
        boolean complete = true;
        for (Map.Entry<String, byte[]> entry : mapData.entrySet()) {
            if (!uploadTexture(bindings, id, entry, decoded, components, componentImages)) {
                complete = false;
            }
        }
        ysmu.LOG.info("YSM client registered textures for {}: {}", id, MODELS.get(id));
        return complete;
    }

    /**
     * Whether {@link #uploadTexture} keeps a decoded base texture's <em>compressed</em> PBR components attached
     * ({@code componentData}) instead of registering a plain texture.
     * <p>
     * That is the route when {@code buildModel} skipped the component decode - no shader pack, no host, or the eager
     * default path - so the texture must keep the compressed bytes rather than fall through to
     * {@link #registerTexture}. Keeping them matters twice: {@link OuterFileTexture#uploadImage} skips the
     * {@code TEXTURE_TARGET_SIZE} downscale while either component map is non-empty, and
     * {@link OuterFileTexture#preparePbr} can decode them on demand if a shader pack is enabled later.
     * <p>
     * Pure and package-visible so the headless fixture can pin the route without constructing a texture or touching GL.
     *
     * @param hasDecodedBase     whether the loader thread already decoded the base image
     * @param hasComponentImages whether decoded PBR component images are present
     * @param hasComponents      whether compressed PBR component bytes are present
     */
    static boolean pbrComponentDataRoute(boolean hasDecodedBase, boolean hasComponentImages, boolean hasComponents) {
        return hasDecodedBase && !hasComponentImages && hasComponents;
    }

    /** One texture of {@link #uploadTextures}; split out so the tick-budgeted queue uses the same rules. */
    private static boolean uploadTexture(UploadBatch bindings, ResourceLocation id, Map.Entry<String, byte[]> entry,
        Map<String, BufferedImage> decoded, Map<String, Map<Integer, byte[]>> components,
        Map<String, Map<Integer, BufferedImage>> componentImages) {
        TextureUploadProbe probe = textureUploadProbeForTest;
        if (probe != null) {
            try {
                return probe.upload(id, entry.getKey());
            } catch (Throwable failure) {
                ysmu.LOG.warn("Fixture texture upload probe failed for {} of {}", entry.getKey(), id, failure);
                return false;
            }
        }
        ResourceLocation textureId = ModelIdUtil.getSubModelId(id, entry.getKey());
        try {
            BufferedImage base = decoded.get(entry.getKey());
            if (base != null && componentImages.containsKey(entry.getKey())) {
                bindings.register(textureId, new OuterFileTexture(base, componentImages.get(entry.getKey())));
            } else if (pbrComponentDataRoute(
                base != null,
                componentImages.containsKey(entry.getKey()),
                components.containsKey(entry.getKey()))) {
                    // A decoded base with only compressed PBR components: the no-shader/no-host case, where buildModel
                    // deliberately skipped the component decode. Hand the texture its base image so it is
                    // not decoded a second time, and keep the compressed bytes so the texture stays PBR-classified -
                    // OuterFileTexture.uploadImage does not downscale while either component map is non-empty, and
                    // preparePbr can still decode them if a host asks.
                    OuterFileTexture texture = new OuterFileTexture(base);
                    texture.setComponentData(components.get(entry.getKey()));
                    bindings.register(textureId, texture);
                } else if (components.containsKey(entry.getKey())) {
                    bindings
                        .register(textureId, new OuterFileTexture(entry.getValue(), components.get(entry.getKey())));
                } else registerTexture(bindings, textureId, entry.getValue(), base);
            return true;
        } catch (Throwable failure) {
            // Throwable, like the other publish steps: an Error escaping into the client tick would take the tick
            // down, and there is nothing to do with this texture either way.
            ysmu.LOG.warn("Failed to register texture {} for model {}", textureId, id, failure);
            return false;
        }
    }

    /**
     * Registers one texture, uploading the image the loader thread already decoded when there is one, and hands its
     * lifecycle to {@link ModelTextureRegistry}.
     * <p>
     * Texture ids this client uploaded itself used to be tracked here in {@code UPLOADED_TEXTURES}, a timestamp-free
     * id set whose only job was to decide whether a re-registration may {@code deleteTexture}. That decision now
     * belongs to the release mechanism, which owns the same question and needs the answer anyway:
     * {@code CustomTextureManager.MinecraftHost} remembers, per id, whether the platform entry is this mod's own
     * upload - the {@code loadTexture} return value is what tells the two apart - and deletes the previous GL texture
     * only when it is. The reason the old set existed is unchanged and still honoured: an id the game mapped to its
     * shared missing texture is not ours to delete, and deleting it would blank every missing texture in the game.
     * <p>
     * The set was deliberately NOT a gate on what the renderer may bind (the game's texture manager legitimately
     * holds textures this mod never uploaded - the player's own skin for the built-in {@code steve}/{@code alex}
     * models, another mod's textures), and neither is its replacement: a model texture is checked against the model's
     * own list in {@code CustomPlayerModel.textureFor}, not against this bookkeeping.
     *
     * @param decoded the image prepared off-thread, or {@code null} to decode here; see {@link #buildModel}.
     */
    private static void registerTexture(UploadBatch bindings, ResourceLocation id, byte[] data,
        @Nullable BufferedImage decoded) {
        // R-01: loadTexture only replaces the map entry, so re-registering an id twice would leak the GL texture the
        // previous OuterFileTexture uploaded. That delete, and the "is this id ours to delete at all" decision, now
        // live in the release mechanism: CustomTextureManager.MinecraftHost.register deletes the id's previous GL
        // texture when the registration before it was this mod's own upload, and never when the game mapped the id to
        // its shared missing texture - whose GL name every missing texture in the game draws with, so deleting it
        // would blank them all. That replaces the timestamp-free ClientModelManager.UPLOADED_TEXTURES id set that
        // used to answer exactly this question (see .agent/phase34-texture-release.md).
        bindings.register(id, decoded != null ? new OuterFileTexture(decoded) : new OuterFileTexture(data));
    }

    private static void registerAnimations(ResourceLocation id, AnimationPayload payload) {
        registerAnimations(id, payload, null);
    }

    /**
     * Installs one payload's animations, reusing the loader thread's {@link PreparedAnimations} when they are
     * available.
     *
     * <p>
     * Everything here writes client-thread state - the engine's animation cache, the condition tables, the controller
     * registry - so it stays on the client thread; only the pure parsing/building moved off it. A key the bundle does
     * not cover (a controller file, or a payload parked without preparation) is built inline as before.
     */
    private static void registerAnimations(ResourceLocation id, AnimationPayload payload,
        @Nullable PreparedAnimations prepared) {
        // A model's animation sets are split into *domains*, which is upstream's shape: the `fp_arm` set is the
        // first-person arm's own set and every other set belongs to the model proper
        // (DefaultAnimationKey.java:36-38 maps a `player` target's `fp_arm` set to `player/first-person` and
        // everything else to `player/main`; ModelRenderTargetLoader.java:243-253 collects the files into exactly
        // those two groups and bakes one animation store each). One store per domain instead of one file for the whole
        // payload is what stops a later set from redefining an earlier set's clip: with a single namespace, `fp_arm`'s
        // `parallel0` (arms only, 0.2 s) replaced `main`'s (the model's body bones, 1.0 s) for every pack that ships a
        // real first-person set, and the built-in default's own `parallel0`/`parallel1` were replaced by the empty
        // `parallel0..7` stubs of its `fp.arm.animation.json`.
        //
        // The store binders, one list per domain in payload order (a later file's clip of the same name wins, which is
        // the rule the old merged file applied) plus the names they declare. These are what let a store bind one clip
        // at
        // a time from the payload instead of holding a whole eagerly built file: upstream's per-animation
        // `AnimationSource`/`AnimationBinder` seam (AnimationStore.java:48-108,338-341), collapsed into one binder per
        // payload file because the port's payload carries whole files.
        Map<String, List<AnimationBinder>> bindersByDomain = new LinkedHashMap<>();
        Map<String, Set<String>> binderNamesByDomain = new LinkedHashMap<>();
        for (String domain : AnimationDomain.ALL) {
            bindersByDomain.put(domain, new ArrayList<>());
            binderNamesByDomain.put(domain, new LinkedHashSet<>());
        }
        Map<String, byte[]> controllerFiles = new LinkedHashMap<>();
        // A projectile sub-entity's animation and controller files must NOT merge into the player's single animation
        // namespace: a pack's arrow animation set and its player set both define `parallel0`, and merging them lets
        // one overwrite the other for whichever is drawn second. Each projectile therefore gets its own store under its
        // own sub-model id, which is what the projectile renderer looks up.
        ResourceLocation baseId = ModelIdUtil.getParentModelId(id);
        Map<ResourceLocation, byte[]> projectileControllerFiles = new LinkedHashMap<>();
        Map<ResourceLocation, byte[]> vehicleControllerFiles = new LinkedHashMap<>();
        // The sub-entity stores' binders, keyed by the 1.7 sub-model id, separate from the source's full domain.
        Map<ResourceLocation, List<AnimationBinder>> subModelBinders = new LinkedHashMap<>();
        Map<ResourceLocation, Set<String>> subModelNames = new LinkedHashMap<>();
        MolangParser parser = GeckoLibCache.getInstance().parser;
        for (String key : payload.keys()) {
            // The binary channel carries this file as structures; the client builds the engine objects directly
            // (RawAnimationBuilder) instead of re-emitting and re-parsing the JSON text it used to produce.
            RawYsmModel.RawAnimationFile structured = payload.structured(key);
            if (structured != null) {
                registerStructuredAnimationFile(
                    id,
                    baseId,
                    key,
                    structured,
                    bindersByDomain,
                    binderNamesByDomain,
                    subModelBinders,
                    subModelNames,
                    parser);
                continue;
            }
            byte[] entryBytes = payload.bytes(key);
            // The controller prefix is tested first: `projectile_ctrl_arrow` also starts with `projectile_`.
            if (key.startsWith(PROJECTILE_CONTROLLER_KEY_PREFIX)) {
                String matchId = key.substring(PROJECTILE_CONTROLLER_KEY_PREFIX.length());
                byte[] bytes = entryBytes;
                if (matchId.isEmpty() || bytes == null || bytes.length == 0) {
                    continue;
                }
                ResourceLocation projectileId = ModelIdUtil.getSubModelId(baseId, PROJECTILE_KEY_PREFIX + matchId);
                projectileControllerFiles.put(projectileId, bytes);
                // Give the id a store of its own even when the animation arrives in a separate entry: the renderer
                // returns early - and draws the bind pose - when this lookup misses.
                subModelBinders.computeIfAbsent(projectileId, ignored -> new ArrayList<>());
                subModelNames.computeIfAbsent(projectileId, ignored -> new LinkedHashSet<>());
                continue;
            }
            if (key.startsWith(PROJECTILE_KEY_PREFIX)) {
                String matchId = key.substring(PROJECTILE_KEY_PREFIX.length());
                byte[] bytes = entryBytes;
                if (matchId.isEmpty() || bytes == null || bytes.length == 0) {
                    continue;
                }
                ResourceLocation projectileId = ModelIdUtil.getSubModelId(baseId, PROJECTILE_KEY_PREFIX + matchId);
                addJsonSubModelBinder(
                    subModelBinders,
                    subModelNames,
                    projectileId,
                    key,
                    clipTextsFor(prepared, key, bytes, id),
                    parser);
                continue;
            }
            // The vehicle family, same two branches and same reason as the projectile ones above: a pack's boat set
            // and its player set can both define a clip name (`water`, `forward`, ...), and merging them would let one
            // overwrite the other for whichever is drawn second. Each vehicle gets its own AnimationFile under its own
            // sub-model id. The controller prefix is tested first: `vehicle_ctrl_<match>` also starts with `vehicle_`.
            if (key.startsWith(VEHICLE_CONTROLLER_KEY_PREFIX)) {
                String matchId = key.substring(VEHICLE_CONTROLLER_KEY_PREFIX.length());
                byte[] bytes = entryBytes;
                if (matchId.isEmpty() || bytes == null || bytes.length == 0) {
                    continue;
                }
                ResourceLocation vehicleId = ModelIdUtil.getSubModelId(baseId, VEHICLE_KEY_PREFIX + matchId);
                vehicleControllerFiles.put(vehicleId, bytes);
                subModelBinders.computeIfAbsent(vehicleId, ignored -> new ArrayList<>());
                subModelNames.computeIfAbsent(vehicleId, ignored -> new LinkedHashSet<>());
                continue;
            }
            if (key.startsWith(VEHICLE_KEY_PREFIX)) {
                String matchId = key.substring(VEHICLE_KEY_PREFIX.length());
                byte[] bytes = entryBytes;
                if (matchId.isEmpty() || bytes == null || bytes.length == 0) {
                    continue;
                }
                ResourceLocation vehicleId = ModelIdUtil.getSubModelId(baseId, VEHICLE_KEY_PREFIX + matchId);
                addJsonSubModelBinder(
                    subModelBinders,
                    subModelNames,
                    vehicleId,
                    key,
                    clipTextsFor(prepared, key, bytes, id),
                    parser);
                continue;
            }
            // Each file's bytes are decoded and parsed exactly once: that one tree both answers "is this a controller
            // file?" and is split into the per-clip texts the store binds from. The previous shape parsed every file
            // whose name was not a controller name twice - 28.7 MB of JSON parsed twice over the reference catalog.
            if (YsmControllerResources.isControllerResource(key)) {
                controllerFiles.put(key, entryBytes);
                continue;
            }
            byte[] bytes = entryBytes;
            if (bytes == null || bytes.length == 0) {
                continue;
            }
            if (prepared != null && prepared.isControllerFile(key)) {
                controllerFiles.put(key, bytes);
                continue;
            }
            Map<String, String> clipTexts = clipTextsFor(prepared, key, bytes, id);
            if (clipTexts == null) {
                continue;
            }
            // The store's lazy binder for this file: it holds each clip's own JSON text, so the store binds one clip
            // per name on demand (upstream's per-animation source; the text is what the mod scan below already needs).
            String domain = AnimationDomain.ofAnimationSet(key);
            JsonAnimationBinder binder = JsonAnimationBinder.fromClipTexts(key, clipTexts, parser);
            bindersByDomain.get(domain)
                .add(binder.withSource(id, key, parser));
            binderNamesByDomain.get(domain)
                .addAll(binder.names());
        }
        // The per-model stores are built from the payload's binders: a name the model does not define is answered by
        // the store's fallback pointer to the built-in default's pinned store, not by a copy.
        installAnimationStores(id, baseId, bindersByDomain, binderNamesByDomain);
        installSubModelAnimationStores(baseId, payload.replacementDomains(), subModelBinders, subModelNames);
        // The built-in default model's clips are the system's one eager, shared set: every other model's store points
        // at
        // these pinned stores instead of copying their clips (upstream's DefaultAnimationRuntime, published "only after
        // a default target has fully bound its animations"). Publishing before the condition registration below also
        // gives the default's own registration a store to read its names from - its ids resolve to the pinned stores.
        if (isDefaultModelId(id)) {
            for (String domain : AnimationDomain.ALL) {
                var warnings = new ArrayList<AnimationStore.ExpressionWarning>();
                AnimationFile file = eagerAnimationFile(
                    bindersByDomain.get(domain),
                    binderNamesByDomain.get(domain),
                    warnings);
                DefaultAnimationStores.instance()
                    .publish(domain, file, warnings);
            }
            refreshInstalledAnimationNames();
        }
        // ModelRenderTargetAssembler.java:47-54. An installation owns two fresh condition tables.
        ResourceLocation firstPersonId = AnimationDomain.animationFileId(baseId, AnimationDomain.FIRST_PERSON);
        AnimationStore mainStore = registrationStore(id);
        ConditionManager.install(id, mainStore);
        ConditionManager.install(firstPersonId, registrationStore(firstPersonId));

        // ExpressionSet.java:19-27 shares all explicit declarations. ParallelControllerDiscovery.java:66-74
        // scans only the current domain (PlayerControllerCollection.java:80-82, FPArmControllerCollection.java:37-39).
        // The registry synthesizes player.* slots only. Numeric arm slots already query the arm store at playback.
        if (!controllerFiles.isEmpty()) {
            try {
                OpenYsmAnimationControllerRegistry
                    .register(id, controllerFiles.values(), mainStore == null ? null : mainStore.names());
            } catch (Throwable failure) {
                // The animation set above is already installed, and the registry already handles a broken controller
                // file
                // per file, so this only catches something escaping that - an Error. Letting it through would make the
                // caller report the whole model as failed when its animations are in fact usable.
                ysmu.LOG.warn("Failed to register OpenYSM controllers for model {}", id, failure);
            }
        }
        // The projectile controllers live under the projectile's own sub-model id, which is also the id its geometry
        // and its AnimationFile are registered under.
        for (Map.Entry<ResourceLocation, byte[]> entry : projectileControllerFiles.entrySet()) {
            if (!ANIMATION_STORES.containsKey(entry.getKey())) continue;
            try {
                OpenYsmAnimationControllerRegistry
                    .register(entry.getKey(), Collections.singletonList(entry.getValue()));
            } catch (Throwable failure) {
                ysmu.LOG.warn("Failed to register projectile controllers for {}", entry.getKey(), failure);
            }
        }
        // The vehicle controllers live under the vehicle's own sub-model id, same rule as the projectile ones.
        for (Map.Entry<ResourceLocation, byte[]> entry : vehicleControllerFiles.entrySet()) {
            if (!ANIMATION_STORES.containsKey(entry.getKey())) continue;
            try {
                OpenYsmAnimationControllerRegistry
                    .register(entry.getKey(), Collections.singletonList(entry.getValue()));
            } catch (Throwable failure) {
                ysmu.LOG.warn("Failed to register vehicle controllers for {}", entry.getKey(), failure);
            }
        }
        ysmu.LOG.info(
            "YSM client registered animations for {}: localMain={}, localFirstPerson={}",
            id,
            binderNamesByDomain.get(AnimationDomain.MAIN)
                .size(),
            binderNamesByDomain.get(AnimationDomain.FIRST_PERSON)
                .size());
    }

    /**
     * The store a model's registration reads names from: its own store, or - for the built-in default model's ids - the
     * pinned store it was just published as. The default deliberately has no lazy store of its own (nothing would read
     * it: {@link #animationStoreFor} answers its ids from {@link DefaultAnimationStores}), so this is the one place
     * that
     * has to look at both.
     */
    @Nullable
    private static AnimationStore registrationStore(ResourceLocation animationFileId) {
        AnimationStore store = ANIMATION_STORES.get(animationFileId);
        if (store != null) {
            return store;
        }
        if (isDefaultModelId(animationFileId)) {
            // DefaultAnimationKey.java:31-44. Replacement targets have their own domains. If the matching
            // target has no store, the player's body clips cannot stand in for its animations.
            String sub = ModelIdUtil.getSubNameFromId(animationFileId);
            if (StringUtils.isNotEmpty(sub) && !"main".equals(sub) && !"arm".equals(sub)) return null;
            return DefaultAnimationStores.instance()
                .store(
                    AnimationDomain.isFirstPersonId(animationFileId) ? AnimationDomain.FIRST_PERSON
                        : AnimationDomain.MAIN);
        }
        return null;
    }

    /**
     * Builds the eager clip set for the built-in default model's pinned store.
     *
     * <p>
     * The default is the one set upstream binds up front ({@code DefaultAnimationRuntime.java:11,25-47};
     * {@code ModelRenderTargetLoader.java:370-374}); every other store holds binders and binds on demand. The binders
     * are
     * the payload's own, so this is the only place the default's clips are built - its own lazy store binds the few
     * clips it actually plays.
     */
    private static AnimationFile eagerAnimationFile(List<AnimationBinder> binders, Set<String> names,
        List<AnimationStore.ExpressionWarning> warnings) {
        AnimationFile file = new AnimationFile();
        AnimationBinder binder = AnimationBinder.composite(binders);
        for (String name : names) {
            try {
                Animation animation = binder.bind(name, warnings::add);
                if (animation != null) file.putAnimation(name, animation);
            } catch (Exception failure) {
                ysmu.LOG.warn("Failed to build built-in default animation {}", name, failure);
            }
        }
        return file;
    }

    /**
     * The per-clip JSON text of one payload file: the loader thread's prepared texts when it has them, otherwise the
     * bytes are parsed here and split into clip texts immediately. {@code null} means the file could not be parsed and
     * is skipped, which is the containment the old whole-file install gave an unbuildable file.
     */
    @Nullable
    private static Map<String, String> clipTextsFor(@Nullable PreparedAnimations prepared, String key, byte[] bytes,
        ResourceLocation id) {
        if (prepared != null) {
            Map<String, String> clips = prepared.clips(key);
            if (clips != null) {
                return clips;
            }
        }
        JsonObject tree = parseJsonObject(key, bytes, id);
        return tree == null ? null : clipTextsOf(tree);
    }

    /** Splits one parsed animation file into each clip's own JSON text, in file order. */
    private static Map<String, String> clipTextsOf(JsonObject tree) {
        Map<String, String> clips = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : JsonAnimationUtils.getAnimations(tree)) {
            JsonElement element = entry.getValue();
            if (element != null) {
                clips.put(entry.getKey(), element.toString());
            }
        }
        return clips;
    }

    /** Parses one animation file, reporting a malformed file once exactly as the old whole-file install did. */
    @Nullable
    private static JsonObject parseJsonObject(String key, byte[] bytes, ResourceLocation id) {
        try {
            return GsonHelper.fromJson(ysmu.GSON, new String(bytes, StandardCharsets.UTF_8), JsonObject.class);
        } catch (Exception e) {
            ysmu.LOG.warn(
                "Failed to parse animation file {} for model {}: {}: {}",
                key,
                id,
                e.getClass()
                    .getSimpleName(),
                Objects.requireNonNullElse(e.getMessage(), ""));
            return null;
        }
    }

    /**
     * Adds one sub-entity's lazy binder (and the names it declares) to the per-sub-model store being built; a file that
     * could not be parsed leaves the store declared-but-empty, which is the bind-pose answer the old empty file gave.
     */
    private static void addSubModelBinder(Map<ResourceLocation, List<AnimationBinder>> binders,
        Map<ResourceLocation, Set<String>> names, ResourceLocation subModelId, AnimationBinder binder,
        Set<String> declaredNames) {
        binders.computeIfAbsent(subModelId, ignored -> new ArrayList<>())
            .add(binder);
        names.computeIfAbsent(subModelId, ignored -> new LinkedHashSet<>())
            .addAll(declaredNames);
    }

    /** The JSON form of {@link #addSubModelBinder}; a file that failed to parse declares the id with no clips. */
    private static void addJsonSubModelBinder(Map<ResourceLocation, List<AnimationBinder>> binders,
        Map<ResourceLocation, Set<String>> names, ResourceLocation subModelId, String key,
        @Nullable Map<String, String> clipTexts, MolangParser parser) {
        binders.computeIfAbsent(subModelId, ignored -> new ArrayList<>());
        names.computeIfAbsent(subModelId, ignored -> new LinkedHashSet<>());
        if (clipTexts == null) {
            return;
        }
        JsonAnimationBinder binder = JsonAnimationBinder.fromClipTexts(key, clipTexts, parser);
        addSubModelBinder(binders, names, subModelId, binder.withSource(subModelId, key, parser), binder.names());
    }

    /**
     * Parses every animation set of one parked payload into per-clip JSON text on the loader thread.
     *
     * <p>
     * The optional shared cache stores only the prepared inputs. Engine objects and condition/controller
     * registration stay in {@link #registerAnimations} on the client thread. Each clip's own text is what a store's
     * {@link com.fox.ysmu.client.animation.store.JsonAnimationBinder} re-parses when it binds that one clip, so this
     * moves the expensive whole-file Gson parse off the client thread while the per-clip Molang/keyframe building stays
     * lazy. The tree itself is dropped here: keeping it would cost ~10x its text and a store must keep its source alive
     * (`.agent/verify-animation-store.md` §3.3). Structured (OpenYSM binary) payloads need no preparation: their
     * {@code RawAnimationFile} is already the raw per-clip form.
     */
    private static void prepareAnimations(ResourceLocation mainId, AnimationPayload payload) {
        try {
            if (PENDING_ANIMATIONS.get(mainId) != payload) return;
            // AnimationInputStore.java:65-98 checks the regional resident inputs before optional disk I/O.
            String sharedIdentity = payload.files()
                .isEmpty() ? null : sharedBakeIdentity(ModelIdUtil.getParentModelId(mainId), payload.identity());
            Map<String, Map<String, String>> clips = new LinkedHashMap<>();
            Set<String> controllerFiles = new LinkedHashSet<>();
            for (String key : payload.keys()) {
                // Match registerAnimations before consulting the clip cache for a sub-entity controller.
                if (YsmControllerResources.isControllerResource(key) || key.startsWith(PROJECTILE_CONTROLLER_KEY_PREFIX)
                    || key.startsWith(VEHICLE_CONTROLLER_KEY_PREFIX)) {
                    controllerFiles.add(key);
                    continue;
                }
                if (payload.structured(key) != null) continue;
                byte[] bytes = payload.bytes(key);
                if (bytes == null || bytes.length == 0) {
                    continue;
                }
                // AnimationInputStore.java:67,84 checks cancellation before lookup and again after cold preparation.
                if (PENDING_ANIMATIONS.get(mainId) != payload) return;
                AnimationInputCache cache = AnimationInputCache.open(sharedIdentity, key, bytes);
                if (cache != null) {
                    Map<String, String> cached = cache.load();
                    if (cached != null) {
                        clips.put(key, cached);
                        continue;
                    }
                }
                JsonObject jsonObject;
                try {
                    jsonObject = GsonHelper
                        .fromJson(ysmu.GSON, new String(bytes, StandardCharsets.UTF_8), JsonObject.class);
                } catch (Exception malformed) {
                    continue;
                }
                if (jsonObject == null) {
                    continue;
                }
                if (jsonObject.has("animation_controllers")) {
                    controllerFiles.add(key);
                    continue;
                }
                Map<String, String> clipTexts = new LinkedHashMap<>();
                for (Map.Entry<String, JsonElement> animationEntry : JsonAnimationUtils.getAnimations(jsonObject)) {
                    JsonElement element = animationEntry.getValue();
                    if (element == null || !element.isJsonObject()) {
                        continue;
                    }
                    String animationJson = element.toString();
                    clipTexts.put(animationEntry.getKey(), animationJson);
                }
                if (PENDING_ANIMATIONS.get(mainId) != payload) return;
                clips.put(key, cache == null ? clipTexts : cache.store(clipTexts));
            }
            PreparedAnimations prepared = new PreparedAnimations(payload, clips, controllerFiles);
            synchronized (GEOMETRY_STATE_LOCK) {
                if (PENDING_ANIMATIONS.get(mainId) == payload) PREPARED_ANIMATIONS.put(mainId, prepared);
            }
        } catch (Throwable failure) {
            // Preparation is an optimisation: the client thread still parses on demand. Record the failure so
            // ensureAnimations stops waiting for a bundle that will never arrive and installs inline.
            synchronized (GEOMETRY_STATE_LOCK) {
                if (PENDING_ANIMATIONS.get(mainId) != payload) return;
                ANIMATION_PREPARATION_FAILED.add(mainId);
            }
            ysmu.LOG.warn("YSM client could not prepare animations for {}; building them on demand", mainId, failure);
        }
    }

    /**
     * Routes one animation file that arrived as structures instead of JSON text - the OpenYSM binary channel.
     *
     * <p>
     * Same routing as the byte branch of {@link #registerAnimations}: a sub-entity's set stays under its own id (a
     * pack's arrow set and its player set both define {@code parallel0}, so merging would let one overwrite the other),
     * everything else becomes a binder of its {@link AnimationDomain}.
     */
    private static void registerStructuredAnimationFile(ResourceLocation id, ResourceLocation baseId, String key,
        RawYsmModel.RawAnimationFile file, Map<String, List<AnimationBinder>> bindersByDomain,
        Map<String, Set<String>> binderNamesByDomain, Map<ResourceLocation, List<AnimationBinder>> subModelBinders,
        Map<ResourceLocation, Set<String>> subModelNames, MolangParser parser) {
        if (key.startsWith(PROJECTILE_KEY_PREFIX)) {
            String matchId = key.substring(PROJECTILE_KEY_PREFIX.length());
            if (matchId.isEmpty()) {
                return;
            }
            ResourceLocation projectileId = ModelIdUtil.getSubModelId(baseId, PROJECTILE_KEY_PREFIX + matchId);
            StructuredAnimationBinder binder = new StructuredAnimationBinder(key, file, parser);
            addSubModelBinder(
                subModelBinders,
                subModelNames,
                projectileId,
                binder.withSource(projectileId, key, parser),
                binder.names());
            return;
        }
        if (key.startsWith(VEHICLE_KEY_PREFIX)) {
            String matchId = key.substring(VEHICLE_KEY_PREFIX.length());
            if (matchId.isEmpty()) {
                return;
            }
            ResourceLocation vehicleId = ModelIdUtil.getSubModelId(baseId, VEHICLE_KEY_PREFIX + matchId);
            StructuredAnimationBinder binder = new StructuredAnimationBinder(key, file, parser);
            addSubModelBinder(
                subModelBinders,
                subModelNames,
                vehicleId,
                binder.withSource(vehicleId, key, parser),
                binder.names());
            return;
        }
        // The store's lazy binder for this file: the structures are the payload's own form, so binding one clip on
        // demand is a direct RawAnimationBuilder call and the store never has to hold a whole built file.
        String domain = AnimationDomain.ofAnimationSet(key);
        StructuredAnimationBinder binder = new StructuredAnimationBinder(key, file, parser);
        bindersByDomain.get(domain)
            .add(binder.withSource(id, key, parser));
        binderNamesByDomain.get(domain)
            .addAll(binder.names());
    }

    /**
     * YSMU: 把模型动画 JSON 的 {@code anim_speed}（逐动画播放倍率，数字或 MoLang 表达式）与
     * {@code anim_time_update}（自定义时间推进）挂到引擎 {@link Animation#animSpeed} /
     * {@link Animation#animTimeUpdate}。这是全仓对这两个字段的唯一写入点：前者由
     * {@code MovementSpeedMatcher.animSpeedFor} 消费，后者由 {@code AnimationController} 的时钟推进消费。
     * <p>
     * 形状照参考分支 {@code ClientModelManager.java:1275-1279}（它的 {@code getAnimationFile}），
     * 但参考只写了 {@code anim_speed}。
     * <p>
     * <b>两条通道都读得到</b>：legacy 通道上散件模型的动画 JSON 是原样透传的
     * （{@code FolderFormat}/{@code YsmFormat} 直接读文件字节；{@code RawYsmModelAdapter.putAnimationFile}
     * 优先使用 {@code RawAnimationFile.sourceJson}），JSON 里的两个字段一直都在；OpenYSM 二进制通道上
     * {@code sourceJson} 不存在，所以 JSON 是 {@code RawYsmModelAdapter.createAnimationJson} 从结构重新生成的，
     * 而那两个字段现在既在 {@code RawYsmModel.RawAnimation} 里、也被二进制序列化器写出并被
     * {@code createAnimationJson} 回写（{@code YSMBinarySerializer.writeAnimationFileContent} 尾部的两个
     * {@code writeOptionalString}）。在此之前它们只在 legacy 通道存活，而默认通道是二进制通道。
     */
    private static void attachAnimSpeed(Animation animation, Map.Entry<String, JsonElement> animEntry) {
        if (animEntry == null || !animEntry.getValue()
            .isJsonObject()) {
            return;
        }
        JsonObject animObject = animEntry.getValue()
            .getAsJsonObject();
        JsonElement speed = animObject.get("anim_speed");
        if (speed != null && speed.isJsonPrimitive()) {
            animation.animSpeed = speed.getAsString();
        }
        JsonElement weight = animObject.get("blend_weight");
        if (weight != null && weight.isJsonPrimitive()) {
            animation.blendWeight = weight.getAsString();
        }
        JsonElement timeUpdate = animObject.get("anim_time_update");
        if (timeUpdate != null && timeUpdate.isJsonPrimitive()) {
            animation.animTimeUpdate = timeUpdate.getAsString();
        }
    }

    public static void loadDefaultModel() {
        // 评审 14：资源拼接下来时只投递一次后台解析；几何/贴图上传、动画安装和失败回滚由客户端 tick 完成。
        // 同一轮重复调用（资源重载/初始化各一次）合并，下一次 tick 拿到结果后 pending 自动清空。
        if (!DEFAULT_PREPARE_IN_FLIGHT.compareAndSet(false, true)) {
            ysmu.LOG.info("Default model preparation already in flight; reusing its result");
            return;
        }
        ThreadTools.THREAD_POOL.submit(() -> {
            try {
                pendingDefaultData = loadDefaultModelData();
                ysmu.LOG.info("Default model prepared off-thread; waiting for the client tick to install it");
            } catch (Throwable failure) {
                ysmu.LOG.warn("Failed to prepare the default model off-thread", failure);
            } finally {
                DEFAULT_PREPARE_IN_FLIGHT.set(false);
            }
        });
    }

    /** Read the same mod-file resource as the negotiated profile, without touching user-edited directories. */
    private static ModelData loadDefaultModelData() throws IOException {
        DEFAULT_PARSE_COUNT.incrementAndGet();
        ModelData cached = cachedBuiltinDefault;
        if (cached != null) {
            DEFAULT_CACHE_REUSE_COUNT.incrementAndGet();
            return cached;
        }
        var manifest = ClientModelManager.class.getResource("/assets/ysmu/builtin/default/ysm.json");
        var data = readBuiltinDefault(manifest);
        cachedBuiltinDefault = data;
        return data;
    }

    // BuiltinModelCatalog.java:57-70. Forge 1.7 provides a classpath URL instead of a mod-file Path.
    // Open a private zip filesystem by Path so closing it cannot close another mod's or class loader's view.
    static ModelData readBuiltinDefault(@Nullable URL manifest) throws IOException {
        if (manifest == null) throw new IOException("Missing built-in default manifest");
        try {
            if ("file".equals(manifest.getProtocol())) {
                return readBuiltinDefaultFolder(
                    Path.of(manifest.toURI())
                        .getParent());
            }
            if ("jar".equals(manifest.getProtocol()) && manifest.openConnection() instanceof JarURLConnection entry) {
                var archive = Path.of(
                    entry.getJarFileURL()
                        .toURI());
                try (var view = FileSystems.newFileSystem(archive, (ClassLoader) null)) {
                    return readBuiltinDefaultFolder(
                        view.getPath("/", entry.getEntryName())
                            .getParent());
                }
            }
        } catch (URISyntaxException invalid) {
            throw new IOException("Invalid built-in default resource location", invalid);
        }
        throw new IOException("Unsupported built-in default resource protocol " + manifest.getProtocol());
    }

    private static ModelData readBuiltinDefaultFolder(Path folder) throws IOException {
        try (var reader = new YSMFolderDeserializer(folder)) {
            var raw = reader.deserialize();
            var reserved = BuiltinModelIndex.shipped()
                .reservedIdentities();
            // The earliest 1.7 directory indexes only supplied the folder digest.
            boolean matches = reserved.isEmpty() ? BuiltinModelIndex.sha256OfModelDir(folder)
                .equals(
                    BuiltinModelIndex.declaredModelHashes()
                        .get(BUILT_IN_DEFAULT_MODEL))
                : BUILT_IN_DEFAULT_MODEL.equals(reserved.get(ModelId.parse(raw.properties.stableModelId)));
            if (!matches) throw new IOException("Built-in default model does not match the shipped index");
            // ModelRenderTargetLoader.java:530-536. Verify current payloads before publishing either domain.
            DefaultAnimationProfile.requireCurrent(raw);
            var data = RawYsmModelAdapter.toLegacyModelData(raw, BUILT_IN_DEFAULT_MODEL);
            data.setBorrowedMainRoamingFields(RoamingFieldsClosure.borrowedMain(raw));
            return data;
        }
    }

    /**
     * 客户端 tick 的安装半边（评审 14）：把后台解析好的 default 重新登记、park，并请求一次 urgent 构建；
     * 真正的 publish 仍由同一 tick 的 {@code COMPLETED_BUILDS} 队列完成。失败由 publish/refuse 路径回滚，
     * 不会把坏 default 直接塞进引擎缓存。
     */
    private static void installPreparedDefaultModel() {
        ModelData data = pendingDefaultData;
        if (data == null) {
            return;
        }
        pendingDefaultData = null;
        ResourceLocation modelId = getModelId(data);
        // 资源重载要重新上传纹理并重建引擎几何；content signature 只用于同一连接内的去重，所以安装前显式清掉。
        REGISTERED_MODEL_CONTENT.remove(modelId);
        registerPayload(data, modelId, "b:default", false, false, CatalogLocation.BUILTIN_DEFAULT);
        // Default must install this tick, so activate its catalog entry explicitly instead of waiting for a draw.
        CATALOG_CONTENT.remove(modelId);
        parkGeometry(modelId, data);
        deferAnimations(modelId, data);
        requestBuild(data, true);
        DEFAULT_INSTALL_REQUEST_COUNT.incrementAndGet();
        ysmu.LOG.info("Queued built-in default model for client-tick installation");
    }

    /**
     * 评审 16：目录内容已经记下可从客户端缓存重读的 ID，允许把压缩载荷从内存目录里丢掉。
     * OpenYSM 缓存和 legacy 加密缓存都通过各自的 {@code remember*ModelCache} 记录文件关联；
     * 没有文件关联、无法重建的来源不调用这里，继续保留载荷。
     */
    public static void markCatalogContentReloadable(@Nullable ModelData data) {
        if (data == null) {
            return;
        }
        markCatalogContentReloadable(getModelId(data));
    }

    public static void markCatalogContentReloadable(ResourceLocation modelId) {
        if (modelId == null || isDefaultModelId(modelId)) {
            return;
        }
        CATALOG_RELOADABLE.add(modelId);
        if (!PENDING_GEOMETRY.containsKey(modelId) && !GEOMETRY_READY.contains(modelId)) {
            CATALOG_CONTENT.remove(modelId);
        }
    }

    /**
     * ClientModelRenderTargetManager.java:501-521 passes the prepared remote content directly to the loader.
     * On 1.7 the next ensureGeometry consumes the same ModelData as a successful catalog reload. The file
     * remains bound for audio and later reads. A closed preview leaves no demand for the decoded projection
     * (ModelRenderTargetCache.java:416-443).
     */
    public static void acceptDemandedCatalogContent(ResourceLocation modelId, ModelData data) {
        acceptDemandedCatalogContent(modelId, data, null);
    }

    public static void acceptDemandedCatalogContent(ResourceLocation modelId, ModelData data,
        @Nullable YSMSoundManager.TargetSounds sounds) {
        String identity = data.getBakeIdentity();
        if (identity == null || !modelId.equals(getModelId(data)) || geometryKeys(data).isEmpty()) return;
        synchronized (GEOMETRY_STATE_LOCK) {
            if (identity.equals(REGISTERED_MODEL_CONTENT.get(modelId)) && isModelRegisteredByConnection(modelId)
                && CATALOG_RELOADABLE.contains(modelId)
                && ModelTargetRetention.INSTANCE.inUse(modelId)) {
                // ModelRenderTargetLoader.java:442-446,561-564. Adopt audio only with its live target.
                // A stale transfer or a closed preview must not retain an extra set of encoded files.
                if (CATALOG_CONTENT.putIfAbsent(modelId, data) == null && sounds != null) {
                    sounds.install(ModelIdUtil.getMainId(modelId));
                }
            }
        }
    }

    private static void scheduleCatalogReload(ResourceLocation modelId) {
        if (modelId == null) {
            return;
        }
        // This is the per-frame path. A task already owns the id, so do not even resolve/stat the cache file again;
        // the loader thread captures the file identity once when it actually starts.
        if (CATALOG_RELOADING.containsKey(modelId)) {
            return;
        }
        final long generation = currentGeneration();
        ResourceLocation cacheKey = clientCacheKey(modelId);
        if (cacheKey == null) {
            return;
        }
        String cachePath = CACHED_MODEL_MD5.get(cacheKey);
        if (cachePath == null || cachePath.isEmpty()) {
            return;
        }
        final long epoch = registrationEpoch(cacheKey);
        final CatalogReloadTask task = new CatalogReloadTask(modelId, generation, epoch, cacheKey, cachePath);
        synchronized (GEOMETRY_STATE_LOCK) {
            if (generation != SYNC_GENERATION || registrationEpoch(cacheKey) != epoch
                || !CATALOG_RELOADABLE.contains(modelId)
                || CATALOG_RELOAD_FAILED.containsKey(modelId)
                || !cachePath.equals(CACHED_MODEL_MD5.get(cacheKey))) {
                return;
            }
            if (CATALOG_RELOADING.putIfAbsent(modelId, task) != null) {
                // Another task owns this id. Do not replace it: its finally block is allowed to clear only its own
                // marker, and a second concurrent read would double the parse and allocation for one model.
                return;
            }
        }
        try {
            catalogReloadExecutor().submit(() -> runCatalogReload(modelId, task));
        } catch (RuntimeException rejected) {
            boolean current;
            synchronized (GEOMETRY_STATE_LOCK) {
                current = isCurrentCatalogReload(modelId, task);
                if (current) {
                    // Submission rejection is terminal for this connection: leaving the id retryable would make the
                    // render path resubmit every frame. A new payload or a reconnect clears the failure set.
                    CATALOG_RELOAD_FAILED.put(modelId, rejected);
                }
                CATALOG_RELOADING.remove(modelId, task);
            }
            ysmu.LOG.warn(
                "YSM client could not schedule a catalog reload for {}{}",
                modelId,
                current ? "; it stays failed for this connection" : " from an ended connection",
                rejected);
        }
    }

    private static long registrationEpoch(ResourceLocation mainId) {
        Long epoch = REGISTRATION_EPOCH.get(mainId);
        return epoch == null ? 0L : epoch;
    }

    /**
     * Loader-thread half of the catalog reload. The result is published only while this task still owns the id on the
     * generation it was started with: an ended round may neither overwrite a newer round's content nor add its own
     * failure, and its cleanup must not remove the newer task's in-flight marker.
     */
    private static void runCatalogReload(ResourceLocation modelId, CatalogReloadTask task) {
        CatalogReloadProfile profile = task.profile;
        try {
            runCatalogReloadBody(modelId, task);
        } finally {
            try {
                logCatalogReloadProfile(profile);
            } finally {
                CATALOG_RELOAD_COMPLETED.incrementAndGet();
            }
        }
    }

    private static void runCatalogReloadBody(ResourceLocation modelId, CatalogReloadTask task) {
        CatalogReloadProfile profile = task.profile;
        profile.startedAt = System.nanoTime();
        CATALOG_RELOAD_PROFILE.set(profile);
        try {
            // ModelRenderTargetLoader.java:196-206. A task may have lost its owner while waiting
            // for a worker. Retire it before the first file stat, keeping the final check below too.
            synchronized (GEOMETRY_STATE_LOCK) {
                if (!isCurrentCatalogReload(modelId, task)) {
                    CATALOG_RELOADING.remove(modelId, task);
                    return;
                }
            }
            task.captureIdentity();
            ModelData loaded = null;
            Throwable failure = null;
            try {
                loaded = loadCatalogContent(modelId);
            } catch (Throwable thrown) {
                failure = thrown;
            }
            boolean current;
            boolean published = false;
            long publishStartedAt = System.nanoTime();
            synchronized (GEOMETRY_STATE_LOCK) {
                current = isCurrentCatalogReload(modelId, task);
                if (current) {
                    if (loaded != null) {
                        CATALOG_CONTENT.put(modelId, loaded);
                        CATALOG_RELOAD_FAILED.remove(modelId);
                        published = true;
                    } else {
                        CATALOG_RELOAD_FAILED.put(
                            modelId,
                            failure != null ? failure
                                : new IllegalStateException("Cannot reload catalog content for " + modelId));
                    }
                }
                // remove(key, value) keeps a newer round's marker for the same id intact.
                CATALOG_RELOADING.remove(modelId, task);
            }
            profile.publishNanos = System.nanoTime() - publishStartedAt;
            profile.published = published;
            if (!current) {
                return;
            }
            if (published) {
                return;
            }
            if (failure != null) {
                ysmu.LOG.warn("Failed to reload catalog content for {}", modelId, failure);
            } else {
                ysmu.LOG.warn("Catalog content for {} could not be re-read from the client cache", modelId);
            }
            // The sync round that delivered this id may already be complete, so no packet-04 may be sent from here.
            // Drop the unreadable cache entry instead: that is the durable signal the next round reads as a cache miss.
            // An Error (OOM, linkage) says nothing about the file's content, so a transient environment failure keeps
            // it for the next round's normal sidecar path instead of forcing a re-download.
            if (task.generation == SYNC_GENERATION && CATALOG_RELOAD_FAILED.containsKey(modelId)
                && (failure == null || !(failure instanceof Error))) {
                invalidateClientCacheFile(modelId, task);
            }
        } finally {
            CATALOG_RELOAD_PROFILE.remove();
        }
    }

    private static void logCatalogReloadProfile(CatalogReloadProfile profile) {
        CatalogReloadProfileSnapshot snapshot = new CatalogReloadProfileSnapshot(
            profile.model,
            profile.source,
            profile.queueNanos(),
            profile.identityNanos,
            profile.readNanos,
            profile.decryptNanos,
            profile.deserializeNanos,
            profile.bridgeNanos,
            profile.publishNanos,
            profile.totalNanos(),
            profile.bytes,
            profile.published ? "ok" : "fail");
        // Publish the read-only snapshot before the completion counter so a fixture that waits on the counter sees it.
        lastCatalogReloadProfile = snapshot;
        ysmu.LOG.info(
            "[YSMU-PERF] catalog reload phases model={} source={} queueMs={} identityMs={} readMs={} decryptMs={} deserializeMs={} bridgeMs={} publishMs={} totalMs={} bytes={} result={}",
            profile.model,
            profile.source,
            catalogMillis(snapshot.queueNanos()),
            catalogMillis(snapshot.identityNanos()),
            catalogMillis(snapshot.readNanos()),
            catalogMillis(snapshot.decryptNanos()),
            catalogMillis(snapshot.deserializeNanos()),
            catalogMillis(snapshot.bridgeNanos()),
            catalogMillis(snapshot.publishNanos()),
            catalogMillis(snapshot.totalNanos()),
            snapshot.bytes(),
            snapshot.result());
    }

    private static double catalogMillis(long nanos) {
        return nanos < 0L ? -1.0 : nanos / 1_000_000.0;
    }

    @Nullable
    private static ModelData loadCatalogContent(ResourceLocation modelId) {
        Function<ResourceLocation, ModelData> loader = catalogReloadLoaderForTest;
        if (loader != null) {
            return loader.apply(modelId);
        }
        return loadLegacyModelData(ModelIdUtil.getMainId(modelId));
    }

    private static ExecutorService catalogReloadExecutor() {
        ExecutorService executor = catalogReloadExecutorForTest;
        return executor != null ? executor : modelLoader();
    }

    private static boolean isCurrentCatalogReload(ResourceLocation modelId, CatalogReloadTask task) {
        return task != null && task.generation == SYNC_GENERATION
            && registrationEpoch(task.cacheKey) == task.epoch
            && CATALOG_RELOADING.get(modelId) == task;
    }

    /**
     * Forgets one cache association whose payload the task confirmed unreadable. The task captured the exact file
     * path and its size/mtime at submission, so this never re-resolves the model id to whatever file is current now:
     * a replacement binding (or a same-path rewrite with different bytes) is left alone. Mapping cleanup still runs
     * when deletion itself fails, so a locked file cannot keep the failure state and its old associations forever.
     */
    private static void invalidateClientCacheFile(ResourceLocation modelId, CatalogReloadTask task) {
        if (modelId == null || task == null || task.cachePath == null || task.cachePath.isEmpty()) {
            return;
        }
        // A local legacy binding reads the process catalog. It owns no file in cache/client and must never
        // invalidate a network cache with the same name. Only a new scan replaces a broken local bake.
        if (isLocalLegacyBinding(task.cacheKey)) return;
        Path root = ServerModelManager.CACHE_CLIENT.toAbsolutePath()
            .normalize();
        Path file = root.resolve(task.cachePath)
            .normalize();
        if (!file.startsWith(root)) {
            ysmu.LOG.warn("[YSMU-CACHE] refusing to invalidate out-of-root path {} for {}", task.cachePath, modelId);
            return;
        }
        synchronized (GEOMETRY_STATE_LOCK) {
            if (!isStillMappedToTask(modelId, task)) {
                ysmu.LOG.info("[YSMU-CACHE] {} was re-registered; skipping invalidation", modelId);
                return;
            }
        }

        Object fileLock = cacheFileLockFor(file);
        synchronized (fileLock) {
            // The writer takes this same lock around the atomic move, so the identity read, delete and any writer see
            // one stable file version. Neither the digest nor the delete runs under GEOMETRY_STATE_LOCK; only the
            // cheap mapping checks and cleanup do.
            CacheFileIdentity current = readCacheFileIdentity(task.cachePath);
            synchronized (GEOMETRY_STATE_LOCK) {
                if (!isStillMappedToTask(modelId, task)) {
                    ysmu.LOG.info("[YSMU-CACHE] {} was re-registered during invalidation; skipping", modelId);
                    return;
                }
                if (task.identity == null || task.identity == CacheFileIdentity.UNKNOWN
                    || current == CacheFileIdentity.UNKNOWN
                    || !task.identity.equals(current)) {
                    // UNKNOWN is absence of proof, not proof of the same version: never delete on two failed reads.
                    ysmu.LOG.info(
                        "[YSMU-CACHE] {} changed content (or its identity is unreadable) after the failed read; skipping invalidation",
                        task.cachePath);
                    return;
                }
            }
            boolean deleted = false;
            IOException deleteFailure = null;
            try {
                deleted = deleteCacheFile(file);
            } catch (IOException failure) {
                deleteFailure = failure;
            }
            synchronized (GEOMETRY_STATE_LOCK) {
                if (!isStillMappedToTask(modelId, task)) {
                    // A replacement binding appeared while the file lock was held. Do not remove the new path's
                    // mapping; the path-level writer will publish the new complete file.
                    ysmu.LOG.info("[YSMU-CACHE] {} was re-registered during invalidation; mappings kept", modelId);
                    return;
                }
                // The path+digest identified one file version, so every mapping to this path is the same failed copy.
                CACHED_MODEL_MD5.entrySet()
                    .removeIf(
                        entry -> task.cachePath.equals(entry.getValue()) && !isLocalLegacyBinding(entry.getKey()));
                OPENYSM_CACHE_FORMAT.removeIf(id -> !CACHED_MODEL_MD5.containsKey(id));
                CLIENT_LOCAL_CACHE_MODELS.removeIf(id -> !CACHED_MODEL_MD5.containsKey(id));
            }
            if (deleteFailure != null) {
                ysmu.LOG.warn(
                    "[YSMU-CACHE] failed to delete unreadable client cache {} for {}; old associations were dropped",
                    task.cachePath,
                    modelId,
                    deleteFailure);
            } else {
                ysmu.LOG.warn(
                    "[YSMU-CACHE] dropped unreadable client cache {} for {} (deleted={}); the next sync will request it",
                    task.cachePath,
                    modelId,
                    deleted);
            }
        }
    }

    /** Caller holds {@link #GEOMETRY_STATE_LOCK}. */
    private static boolean isStillMappedToTask(ResourceLocation modelId, CatalogReloadTask task) {
        return registrationEpoch(task.cacheKey) == task.epoch
            && task.cachePath.equals(CACHED_MODEL_MD5.get(task.cacheKey));
    }

    /** Test hook: number of off-thread default parse attempts and tick install requests. */
    static int defaultParseCount() {
        return DEFAULT_PARSE_COUNT.get();
    }

    static int defaultInstallRequestCount() {
        return DEFAULT_INSTALL_REQUEST_COUNT.get();
    }

    static int defaultCacheReuseCount() {
        return DEFAULT_CACHE_REUSE_COUNT.get();
    }

    static boolean catalogHasContentForTest(ResourceLocation id) {
        return id != null && CATALOG_CONTENT.containsKey(id);
    }

    static boolean pendingGeometryForTest(ResourceLocation id) {
        return id != null && PENDING_GEOMETRY.containsKey(id);
    }

    static boolean hasPendingDefaultModelForTest() {
        return pendingDefaultData != null;
    }

    static boolean defaultPreparationInFlightForTest() {
        return DEFAULT_PREPARE_IN_FLIGHT.get();
    }

    @Nullable
    static ModelData takePendingDefaultModelForTest() {
        ModelData data = pendingDefaultData;
        pendingDefaultData = null;
        return data;
    }

    /** Test isolation only: forget the process-wide default parse/install state. */
    static void resetDefaultModelStateForTest() {
        cachedBuiltinDefault = null;
        pendingDefaultData = null;
        DEFAULT_PARSE_COUNT.set(0);
        DEFAULT_CACHE_REUSE_COUNT.set(0);
        DEFAULT_INSTALL_REQUEST_COUNT.set(0);
    }

    /**
     * Upstream model/service/ClientSessionScope.java:223-227 reopens only an ACTIVE catalog.
     * An empty screen while the server is scanning has no publication to retry yet.
     */
    public static void sendSyncModelMessage() {
        if (ServerSwitchState.isIntrinsicDefaultOnly()) return;
        var handler = Minecraft.getMinecraft()
            .getNetHandler();
        if (handler != null) sendSyncModelMessage(handler.getNetworkManager());
    }

    public static void sendSyncModelMessage(NetworkManager connection) {
        // A retry has no server offer. Never substitute the contents of either cache directory.
        scheduleModelSync(connection, List.of(), false);
    }

    public static void sendSyncModelMessage(NetworkManager connection, List<String> candidates) {
        // RequestSyncModel.Handler carries an actual publication even when its candidate list is empty.
        scheduleModelSync(connection, candidates, true);
    }

    private static void scheduleModelSync(NetworkManager connection, List<String> candidates, boolean publication) {
        if (!ServerSwitchState.acceptsCatalog(connection) || !publication && ServerSwitchState.isIntrinsicDefaultOnly())
            return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.func_152345_ab()) {
            // Already on the client thread; func_152344_a would run this inline anyway.
            prepareModelSync(connection, candidates, publication);
            return;
        }
        mc.func_152344_a(() -> prepareModelSync(connection, candidates, publication));
    }

    private static long beginCatalogGeneration() {
        synchronized (RequestLoadModel.class) {
            long generation = ++SYNC_GENERATION;
            PASSWORD = null;
            PASSWORD_UUID = null;
            RequestLoadModel.clearPendingLoads();
            pendingModelSync = null;
            return generation;
        }
    }

    /**
     * ClientCatalogProjection.java:121-164. In 1.7 the local and remote catalogs share one set of render tables.
     * At LOCAL join reuse the startup catalog if still valid. After a remote session (or a new local publication)
     * replace the old tables on the client thread, without advertising cache files or requesting a server catalog.
     */
    public static void activateLocalCatalog() {
        activateLocalCatalog(false);
    }

    static void activateLocalCatalog(boolean newPublication) {
        if (newPublication || !MODELS.keySet()
            .stream()
            .allMatch(ClientModelManager::matchesLocalCatalog)) {
            beginCatalogGeneration();
            clearCachedModelMd5(false);
            clearCatalogPreservingDefault();
            if (!fallbackAvailable && !isFallbackInitializing()) loadDefaultModel();
        }
        long generation = currentGeneration();
        ThreadTools.THREAD_POOL.submit(() -> LocalModelLoader.registerLocalModels(generation));
    }

    static boolean matchesLocalCatalog(ResourceLocation model) {
        if (isConnectionRegistered(model) || !ClientRoamingKeys.isKnown(model)
            || ModelIdentities.identity(model) == null) return false;
        if (isDefaultModelId(model)) return true;
        String name = model.getResourcePath();
        if (!Objects.equals(ModelIdentities.location(model), ServerModelManager.registeredLocation(name))) return false;
        var info = ServerModelManager.OPEN_YSM_SYNC_INFO.get(name);
        if (info == null) {
            var legacy = ServerModelManager.CACHE_NAME_INFO.get(name);
            return legacy != null && legacy.getMd5() != null
                && ("l:" + legacy.getMd5()).equals(REGISTERED_MODEL_CONTENT.get(model));
        }
        String signature = "o:" + Long.toHexString(info.getHash1()) + ":" + Long.toHexString(info.getHash2());
        return signature.equals(REGISTERED_MODEL_CONTENT.get(model));
    }

    /** ClientSessionScope.java:200-210. Retire both catalog transports without clearing player-state authority. */
    public static void retireRemoteCatalog() {
        beginCatalogGeneration();
        OpenYsmModelSyncClient.clearConnectionState();
        withdrawCatalog();
    }

    /** ClientModelSession.java:65-71,529-539. Negotiation keeps the newly opened transport for its first packet. */
    public static void beginRemoteCatalog() {
        beginCatalogGeneration();
        withdrawCatalog();
    }

    private static void withdrawCatalog() {
        clearCachedModelMd5(false);
        ClientModelAccess.clear();
        clearCatalogPreservingDefault();
    }

    private static void clearCatalogPreservingDefault() {
        // ClientModelSession.java:532-539 restores the local intrinsic default even on a failed negotiation.
        var id = new ResourceLocation(ysmu.MODID, BUILT_IN_DEFAULT_MODEL);
        clearRuntimeModelCaches();
        var resident = cachedBuiltinDefault;
        if (fallbackAvailable && resident != null) {
            // Recreate only the 1.7 catalog metadata and condition tables. Geometry, textures and animation
            // stores still belong to the same process-stable source. No network registration is required.
            indexCatalogMember(id, resident, CatalogLocation.BUILTIN_DEFAULT);
            REGISTERED_MODEL_CONTENT.put(id, resident.getBakeIdentity());
            for (String domain : AnimationDomain.ALL) {
                var animationId = AnimationDomain.animationFileId(id, domain);
                ConditionManager.install(animationId, registrationStore(animationId));
            }
        }
    }

    /**
     * ClientModelRenderTargetManager.java:535-564 keeps the intrinsic source on the process owner.
     * On 1.7 the worker, completion and upload queues are shared with the catalog. Only when a reset
     * interrupts publication, hand the same parsed source back to the next tick. A published default
     * is already pinned and has no pending geometry. Called with GEOMETRY_STATE_LOCK held.
     */
    private static void resumeInterruptedDefault() {
        ModelData resident = cachedBuiltinDefault;
        if (resident != null && pendingDefaultData == null && PENDING_GEOMETRY.get(getModelId(resident)) == resident) {
            pendingDefaultData = resident;
        }
    }

    /** Client thread. Hand the authorized legacy offer to the verifier only after resetting the runtime state. */
    private static void prepareModelSync(NetworkManager connection, List<String> candidates, boolean publication) {
        // A request queued before disconnect must not clear the next connection's LOCAL catalog.
        if (!ServerSwitchState.acceptsCatalog(connection) || !publication && ServerSwitchState.isIntrinsicDefaultOnly())
            return;
        boolean tracing = ClientPerfTimeline.perfTraceEnabled();
        long prepareStart = tracing ? System.nanoTime() : 0L;
        final long generation = beginCatalogGeneration();
        long generationDone = tracing ? System.nanoTime() : 0L;
        ysmu.LOG.info(
            "YSM client starting model sync: currentModels={}, rememberedCachedModels={}",
            MODELS.size(),
            CACHE_MD5.size());
        clearCachedModelMd5(false);
        long md5Cleared = tracing ? System.nanoTime() : 0L;
        // SessionCollectionPublication.java:58-87. A fresh server offer replaces display entries too.
        if (publication) ClientModelAccess.clearPreviews();
        clearCatalogPreservingDefault();
        // model/session/client/ClientModelSession.java:255-280,300-312. Only a full server publication can
        // finish negotiation. A UI retry can never supply an authoritative empty directory.
        if (publication) ServerSwitchState.acceptCatalogPublication(connection);
        long cachesCleared = tracing ? System.nanoTime() : 0L;
        long deadline = System.currentTimeMillis() + SYNC_WORLD_WAIT_MILLIS;
        // RemoteCatalogActivation.java:195-221. The server offered exact names. Probe these on the worker.
        final boolean traceEnabled = tracing;
        final long generationNanos = tracing ? generationDone - prepareStart : -1L;
        final long md5Nanos = tracing ? md5Cleared - generationDone : -1L;
        final long clearNanos = tracing ? cachesCleared - md5Cleared : -1L;
        Runnable verification = () -> {
            LegacyVerificationTrace verifyTrace = traceEnabled ? new LegacyVerificationTrace() : null;
            String[] hits = verifiedLegacyCandidates(
                ServerModelManager.CACHE_CLIENT,
                candidates,
                generation,
                verifyTrace);
            if (hits != null) Minecraft.getMinecraft()
                .func_152344_a(() -> armModelSyncReply(connection, hits, generation, deadline));
            if (traceEnabled) {
                ysmu.LOG.info(
                    "[YSMU-PERF] model sync prepare generationMs={} md5ClearMs={} runtimeClearMs={} verifyMs={} candidates={} checked={} verified={} hashed={} hashMs={} aborted={}",
                    millisOf(generationNanos),
                    millisOf(md5Nanos),
                    millisOf(clearNanos),
                    millisOf(verifyTrace.verifyNanos),
                    verifyTrace.total,
                    verifyTrace.checked,
                    verifyTrace.verified,
                    verifyTrace.hashed,
                    millisOf(verifyTrace.hashNanos),
                    verifyTrace.aborted);
            }
        };
        ThreadTools.THREAD_POOL.submit(verification);
    }

    /**
     * Diagnostics for one legacy cache verification pass; only allocated when the opt-in stage trace is on, so the
     * production pass records nothing.
     */
    static final class LegacyVerificationTrace {

        private int total;
        private int checked;
        private int verified;
        private int hashed;
        private long hashNanos;
        private long verifyNanos = -1L;
        private boolean aborted;
    }

    private static double millisOf(long nanos) {
        return nanos < 0L ? -1.0D : nanos / 1_000_000.0D;
    }

    /**
     * RemoteModelStore.java:70-77,560-566. Each probe verifies the actual payload. On 1.7 this is one
     * encrypted legacy container, whose identity can change without a change in size or timestamp.
     */
    @Nullable
    static String[] verifiedLegacyCandidates(Path cache, List<String> candidates, long generation,
        @Nullable LegacyVerificationTrace trace) {
        List<String> verified = new ArrayList<>(candidates.size());
        if (trace != null) {
            trace.total = candidates.size();
        }
        long verifyStart = trace == null ? 0L : System.nanoTime();
        try {
            for (String name : candidates) {
                if (generation != SYNC_GENERATION || Thread.currentThread()
                    .isInterrupted()) {
                    if (trace != null) {
                        trace.aborted = true;
                    }
                    return null;
                }
                if (trace != null) {
                    trace.checked++;
                }
                if (!ServerModelInfo.hasWellFormedCacheFileName(name)) continue;
                Path path = cache.resolve(name);
                if (contentMatchesFileName(path, name, generation, trace)
                    || restoreLegacyCache(path, name, generation, trace)) {
                    verified.add(name);
                    if (trace != null) trace.verified++;
                }
            }
        } finally {
            if (trace != null) {
                trace.verifyNanos = System.nanoTime() - verifyStart;
            }
        }
        if (generation != SYNC_GENERATION || Thread.currentThread()
            .isInterrupted()) return null;
        return verified.toArray(new String[0]);
    }

    /** Client thread: makes this reply the current one and tries to send it. */
    private static void armModelSyncReply(NetworkManager connection, String[] md5Info, long generation, long deadline) {
        if (generation != SYNC_GENERATION) {
            return;
        }
        PendingModelSync send = new PendingModelSync(connection, md5Info, deadline);
        pendingModelSync = send;
        trySendModelSync(send);
    }

    /** Client thread: sends the reply once a world exists, or re-arms the bounded, tick-driven wait below. */
    private static void trySendModelSync(PendingModelSync send) {
        if (send == null || send != pendingModelSync) {
            return;
        }
        if (Minecraft.getMinecraft().theWorld != null) {
            pendingModelSync = null;
            if (!ServerSwitchState.acceptsCatalog(send.connection)) return;
            ysmu.LOG.info(
                "YSM client sending model sync md5 list: count={}, values={}",
                send.md5Info.length,
                Lists.newArrayList(send.md5Info));
            NetworkHandler.CHANNEL.sendToServer(new SyncModelFiles(send.md5Info));
            return;
        }
        // N-12/M-06: this used to sleep on the model pool until the world was ready. Waiting is now free instead of
        // occupying the pool: each attempt is one client tick, and it is abandoned after a deadline.
        if (Thread.currentThread()
            .isInterrupted()) {
            pendingModelSync = null;
            ysmu.LOG.warn("YSM client model sync cancelled before a client world existed");
            return;
        }
        if (System.currentTimeMillis() >= send.deadline) {
            pendingModelSync = null;
            ysmu.LOG.warn(
                "YSM client gave up sending its model sync after {} ms without a client world",
                SYNC_WORLD_WAIT_MILLIS);
            return;
        }
        scheduleModelSyncRetry();
    }

    /**
     * Re-arms {@link #trySendModelSync} once through the client task queue. {@code func_152344_a} runs its runnable
     * inline when the caller already is the client thread, so this hop goes through the model pool: the queued
     * runnable is then executed by the client thread on its next tick, which is what makes the wait tick-driven.
     */
    private static void scheduleModelSyncRetry() {
        if (!SYNC_RETRY_QUEUED.compareAndSet(false, true)) {
            return;
        }
        Runnable hop = () -> Minecraft.getMinecraft()
            .func_152344_a(() -> {
                SYNC_RETRY_QUEUED.set(false);
                // Re-read the field: a newer sync request may have replaced the reply this hop was armed for.
                PendingModelSync pending = pendingModelSync;
                if (pending != null) {
                    trySendModelSync(pending);
                }
            });
        ThreadTools.THREAD_POOL.submit(hop);
    }

    /** A model sync reply that is waiting for {@code theWorld}, with the point in time it stops being worth sending. */
    private static final class PendingModelSync {

        private final NetworkManager connection;
        private final String[] md5Info;
        private final long deadline;

        private PendingModelSync(NetworkManager connection, String[] md5Info, long deadline) {
            this.connection = connection;
            this.md5Info = md5Info;
            this.deadline = deadline;
        }
    }

    /**
     * RemoteModelStore.java:563-566,619-620. Recover an unreadable working copy from the shared pool
     * only after checking the offered identity, as in OpenYsmModelSyncClient.restoreRemoteCache.
     */
    private static boolean restoreLegacyCache(Path path, String name, long generation,
        @Nullable LegacyVerificationTrace trace) {
        if (!GlobalCache.enabled() || generation != SYNC_GENERATION
            || Thread.currentThread()
                .isInterrupted()) {
            return false;
        }
        Path staged = path.resolveSibling("ysmu-" + UUID.randomUUID() + ".tmp");
        try (var binding = StorageTrace.use(ResourceTrace.client())) {
            if (!GlobalCache.restore(
                Role.REMOTE,
                GlobalCache.LEGACY_MODEL,
                name,
                GlobalCache.FORMAT,
                staged,
                ServerModelInfo.MAX_CACHE_FILE_BYTES)) return false;
        }
        try {
            if (!contentMatchesFileName(staged, name, generation, trace)) return false;
            synchronized (cacheFileLockFor(path)) {
                if (generation != SYNC_GENERATION || Thread.currentThread()
                    .isInterrupted()) return false;
                // A concurrent transfer may already have supplied a valid copy.
                if (contentMatchesFileName(path, name, generation, trace)) return true;
                if (generation != SYNC_GENERATION || Thread.currentThread()
                    .isInterrupted()) return false;
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    return false;
                }
                // Match SendModelFile.Staging's path lock and generation gate at the final rename.
                synchronized (RequestLoadModel.class) {
                    if (generation != SYNC_GENERATION || Thread.currentThread()
                        .isInterrupted()) return false;
                    try {
                        Files.move(staged, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException unsupported) {
                        Files.move(staged, path, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
            return true;
        } catch (IOException failure) {
            ysmu.LOG.debug("Could not install shared legacy cache for {}", name, failure);
            return false;
        } finally {
            try {
                Files.deleteIfExists(staged);
            } catch (IOException failure) {
                ysmu.LOG.debug("Could not remove temporary legacy cache {}", staged, failure);
            }
        }
    }

    /** The chunked transport and the shared-cache probe verify the same legacy file in bounded memory. */
    public static boolean verifyLegacyCache(Path file, String name, long generation) {
        return ServerModelInfo.hasWellFormedCacheFileName(name) && contentMatchesFileName(file, name, generation, null);
    }

    /** Whether the file's bytes hash to the name they are stored under, which is the criterion the writer used. */
    private static boolean contentMatchesFileName(Path file, String name, long generation,
        @Nullable LegacyVerificationTrace trace) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        long hashStart = trace == null ? 0L : System.nanoTime();
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            try (var input = Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                long size = input.size();
                if (size <= 0 || size > ServerModelInfo.MAX_CACHE_FILE_BYTES) return false;
                var buffer = ByteBuffer.allocate(CACHE_HASH_BUFFER_BYTES);
                long remaining = size;
                while (remaining > 0) {
                    if (generation != SYNC_GENERATION || Thread.currentThread()
                        .isInterrupted()) return false;
                    int read = input.read(buffer);
                    if (read <= 0 || read > remaining) return false;
                    digest.update(buffer.array(), 0, read);
                    buffer.clear();
                    remaining -= read;
                }
                if (input.size() != size) return false;
            }
            return Md5Utils.toHexString(digest.digest())
                .equalsIgnoreCase(name);
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to hash YSM client model cache file " + file, e);
            return false;
        } finally {
            if (trace != null) {
                trace.hashed++;
                trace.hashNanos += System.nanoTime() - hashStart;
            }
        }
    }

    /**
     * 后台线程：从加密客户端缓存解密并反序列化模型（RawYsmModel）。
     * 供按需懒加载使用（音效首次播放）；返回 null 表示缺失/损坏。
     * legacy 格式（EncryptTools）不携带 soundFiles，返回 null。
     * <p>
     * Ported from the reference branch's {@code loadRawModelFromCache}; the only
     * difference is the deserializer's format argument, which is the same literal
     * {@code 32} ({@code OpenYsmFormat.OPEN_YSM_SYNC_FORMAT}) this port's sync path
     * already passes, because this port's {@code OpenYsmFormat} does not declare the
     * named constant.
     *
     * @param mainModelId 主模型 id（如 "ysmu:model_id/main"）
     */
    @Nullable
    public static RawYsmModel loadRawModelFromCache(ResourceLocation mainModelId) {
        // A local and a connection-owned representation may share an id within one generation. Use the
        // catalog reload's registration epoch and path as well, including for a read begun by sound prefetch.
        final long generation;
        final long epoch;
        final String path;
        final UUID remoteIdentity;
        if (!ClientModelAccess.permitsRuntimeContent(mainModelId)) return null;
        synchronized (GEOMETRY_STATE_LOCK) {
            if (!OPENYSM_CACHE_FORMAT.contains(mainModelId)) return null;
            generation = currentGeneration();
            epoch = registrationEpoch(mainModelId);
            path = CACHED_MODEL_MD5.get(mainModelId);
            ResourceLocation modelId = ModelIdUtil.getModelIdFromMainId(mainModelId);
            String signature = REGISTERED_MODEL_CONTENT.get(modelId);
            if (CONNECTION_REGISTERED_MODELS.contains(modelId) && PreviewKey.validSignature(signature)
                && signature.startsWith("o:")) {
                int separator = signature.indexOf(':', 2);
                remoteIdentity = new UUID(
                    Long.parseUnsignedLong(signature.substring(2, separator), 16),
                    Long.parseUnsignedLong(signature.substring(separator + 1), 16));
            } else {
                remoteIdentity = null;
            }
        }
        if (path == null || path.isEmpty()) return null;
        try {
            File cacheFile = ServerModelManager.CACHE_CLIENT.resolve(path)
                .toFile();
            CatalogReloadProfile profile = CATALOG_RELOAD_PROFILE.get();
            byte[] fileBytes;
            long readStartedAt = profile == null ? -1L : System.nanoTime();
            try {
                fileBytes = OpenYsmModelSyncClient.readBoundCache(
                    cacheFile,
                    remoteIdentity,
                    () -> generation == currentGeneration() && epoch == registrationEpoch(mainModelId)
                        && ClientModelAccess.permitsRuntimeContent(mainModelId));
            } finally {
                if (profile != null) {
                    profile.readNanos = System.nanoTime() - readStartedAt;
                }
            }
            if (fileBytes == null) return null;
            if (profile != null) {
                profile.bytes = fileBytes.length;
            }
            passRawCacheReadFenceForTest();
            if (generation != currentGeneration() || epoch != registrationEpoch(mainModelId)) {
                return null;
            }
            byte[] clearBytes;
            long decryptStartedAt = profile == null ? -1L : System.nanoTime();
            try {
                clearBytes = OpenYsmModelSyncClient.readClientCacheToClearBytes(fileBytes);
            } finally {
                if (profile != null) {
                    profile.decryptNanos = System.nanoTime() - decryptStartedAt;
                }
            }
            if (clearBytes == null) return null;
            long deserializeStartedAt = profile == null ? -1L : System.nanoTime();
            try (YSMBinaryDeserializer deserializer = new YSMBinaryDeserializer(clearBytes, 32)) {
                RawYsmModel raw = deserializer.deserializeKeepOpen();
                deserializer.parseYSMFooter(raw);
                raw.modelId = ModelIdUtil.getModelIdFromMainId(mainModelId)
                    .getResourcePath();
                if (!ClientModelAccess.permitsRuntimeContent(mainModelId)) return null;
                synchronized (GEOMETRY_STATE_LOCK) {
                    if (generation != currentGeneration() || epoch != registrationEpoch(mainModelId)
                        || !OPENYSM_CACHE_FORMAT.contains(mainModelId)
                        || !path.equals(CACHED_MODEL_MD5.get(mainModelId))) return null;
                    YSMSoundManager.cacheModelSounds(mainModelId, raw);
                }
                return raw;
            } finally {
                if (profile != null) {
                    profile.deserializeNanos = System.nanoTime() - deserializeStartedAt;
                }
            }
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to load raw model from cache for {}: {}", mainModelId, e.getMessage());
            return null;
        }
    }

    /**
     * 后台线程：把一个模型在加密客户端缓存里的 payload 重新解密并桥接成 legacy {@link ModelData}。
     * 不写任何缓存。
     * <p>
     * 这是参考分支 {@code loadLegacyModelData}（参考 {@code ClientModelManager.java:1484-1508}）在本仓的
     * 等价物，只是本仓只有 OpenYSM 那半边：legacy（{@code EncryptTools} + 同步密码）通道的
     * 「模型 → 缓存文件」关联记在 {@code network/message/RequestLoadModel}，而那个事实就是
     * {@link #hasReloadableClientCache} 这个采纳门所依据的东西（见它的说明）。几何与动画两个 provider 的
     * {@code load} 都走这一个桥，与参考的 {@code GeoModelProvider}/{@code AnimationProvider} 共用
     * {@code loadLegacyModelData} 是同一个形状。
     *
     * @param mainModelId 主模型 id（如 "ysmu:model_id/main"）
     * @return 桥接后的 payload；缺失、无法解密或无法桥接时返回 null
     */
    @Nullable
    public static ModelData loadLegacyModelData(ResourceLocation mainModelId) {
        if (mainModelId == null || !ClientModelAccess.permitsRuntimeContent(mainModelId)) {
            return null;
        }
        final long generation;
        final long epoch;
        final String cachePath;
        final boolean openYsmCache;
        final boolean local;
        synchronized (GEOMETRY_STATE_LOCK) {
            generation = currentGeneration();
            epoch = registrationEpoch(mainModelId);
            cachePath = CACHED_MODEL_MD5.get(mainModelId);
            openYsmCache = OPENYSM_CACHE_FORMAT.contains(mainModelId);
            local = CLIENT_LOCAL_CACHE_MODELS.contains(mainModelId);
        }
        CatalogReloadProfile profile = CATALOG_RELOAD_PROFILE.get();
        if (profile != null) {
            profile.source = cachePath != null && !openYsmCache ? "legacy" : openYsmCache ? "openysm" : "unknown";
        }
        if (cachePath == null) return null;
        if (!openYsmCache) {
            // ClientCatalogSnapshot.java:40-54. A retired legacy read cannot fall through to a newly bound
            // OpenYSM representation of the same model, or install results after a strict access change.
            ModelData legacy = loadLegacyCachedModelData(mainModelId, cachePath, local, generation);
            if (legacy == null || !ClientModelAccess.permitsRuntimeContent(mainModelId)) return null;
            synchronized (GEOMETRY_STATE_LOCK) {
                return generation == currentGeneration() && epoch == registrationEpoch(mainModelId)
                    && !OPENYSM_CACHE_FORMAT.contains(mainModelId)
                    && local == CLIENT_LOCAL_CACHE_MODELS.contains(mainModelId)
                    && cachePath.equals(CACHED_MODEL_MD5.get(mainModelId)) ? legacy : null;
            }
        }
        RawYsmModel raw = loadRawModelFromCache(mainModelId);
        if (raw == null) {
            return null;
        }
        try {
            ModelData data;
            long bridgeStartedAt = profile == null ? -1L : System.nanoTime();
            try {
                data = RawYsmModelAdapter.toLegacyModelData(raw, raw.modelId, true);
            } finally {
                if (profile != null) {
                    profile.bridgeNanos = System.nanoTime() - bridgeStartedAt;
                }
            }
            // Give the reload the same content identity the original registration used, so an evicted-then-reloaded
            // geometry can come back from the baked cache instead of being rebuilt from the payload.
            if (!ClientModelAccess.permitsRuntimeContent(mainModelId)) return null;
            synchronized (GEOMETRY_STATE_LOCK) {
                if (generation != currentGeneration() || epoch != registrationEpoch(mainModelId)
                    || !OPENYSM_CACHE_FORMAT.contains(mainModelId)
                    || !cachePath.equals(CACHED_MODEL_MD5.get(mainModelId))) return null;
                data.setBakeIdentity("l:" + cachePath);
            }
            return data;
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to bridge cached model data for {}: {}", mainModelId, e.getMessage());
            return null;
        }
    }

    /**
     * 评审 16：legacy 加密客户端缓存的按需重读。密码/UUID 由同一次连接的 SendModelPassword 提供，
     * 文件本身按 MD5 内容命名；这一条路径只运行在模型 loader 后台线程。
     */
    @Nullable
    private static ModelData loadLegacyCachedModelData(ResourceLocation mainModelId, String cachePath, boolean local,
        long generation) {
        if (local) {
            try {
                String name = ModelIdUtil.getModelIdFromMainId(mainModelId)
                    .getResourcePath();
                return LocalModelLoader.readLocalLegacy(name, cachePath);
            } catch (IOException | RuntimeException failure) {
                ysmu.LOG.warn("Failed to reload local legacy model {}: {}", mainModelId, failure.getMessage());
                return null;
            }
        }
        final byte[] password;
        final UUID passwordUuid;
        synchronized (RequestLoadModel.class) {
            if (generation != currentGeneration()) return null;
            password = PASSWORD;
            passwordUuid = PASSWORD_UUID;
        }
        if (password == null || passwordUuid == null) {
            return null;
        }
        try {
            var directory = ServerModelManager.CACHE_CLIENT;
            CatalogReloadProfile profile = CATALOG_RELOAD_PROFILE.get();
            byte[] fileBytes;
            long readStartedAt = profile == null ? -1L : System.nanoTime();
            try {
                fileBytes = RequestLoadModel.readVerified(directory, cachePath, generation);
            } catch (IOException damaged) {
                // RemoteModelStore.java:551-566,575-606. A working copy can disappear after initial
                // activation. Only a verified copy of the exact bound content may replace it.
                if (!ClientModelAccess.permitsRuntimeContent(mainModelId)
                    || !restoreLegacyCache(directory.resolve(cachePath), cachePath, generation, null)) return null;
                fileBytes = RequestLoadModel.readVerified(directory, cachePath, generation);
            } finally {
                if (profile != null) {
                    profile.readNanos = System.nanoTime() - readStartedAt;
                }
            }
            if (fileBytes == null) return null;
            if (profile != null) {
                profile.bytes = fileBytes.length;
            }
            ModelData data;
            // EncryptTools.decryptModel performs AES, inflate and the container deserialization in one call and is
            // outside this file's instrumentation scope. decryptNanos is that whole call; deserializeNanos stays -1
            // rather than being guessed.
            long decryptStartedAt = profile == null ? -1L : System.nanoTime();
            try {
                data = EncryptTools.decryptModel(UuidUtils.asBytes(passwordUuid), password, fileBytes);
            } finally {
                if (profile != null) {
                    profile.decryptNanos = System.nanoTime() - decryptStartedAt;
                }
            }
            if (data == null) {
                return null;
            }
            ResourceLocation baseId = ModelIdUtil.getModelIdFromMainId(mainModelId);
            ModelData rebound = data.withModelId(baseId.getResourcePath());
            rebound.setBakeIdentity("l:" + cachePath);
            return rebound;
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to reload legacy cached model {}: {}", mainModelId, e.getMessage());
            return null;
        }
    }

    /**
     * 后台线程：从仍在展示的子实体来源或加密客户端缓存重解析单个 sub-model 的几何。
     * 不写任何缓存；由 {@link com.fox.ysmu.client.asset.AssetManager} /
     * {@code provider.GeoModelProvider} 在主线程 apply。
     * <p>
     * Reference {@code ClientModelManager.java:1616-1637}. The main and arm payload comes from
     * {@link #loadLegacyModelData}, which is the reference's own bridge minus the legacy channel this
     * port cannot re-read (see {@link #hasReloadableClientCache}), and it is the same call
     * {@code provider/AnimationProvider} makes. The
     * sub-model lookup is the reference's own rule ({@code ModelIdUtil.getSubModelId(baseId, key)}
     * compared to {@code geoId}) and this port's {@link #buildGeo} is the same bake
     * {@code publishGeo} installs, so a reloaded geometry is byte-for-byte the object the
     * original build produced.
     *
     * @param geoId sub-model id（如 "ysmu:model_id/main"、"ysmu:model_id/arm"）
     * @return 解析出的 GeoModel；缺失/损坏/本仓无法重载时返回 null
     */
    @Nullable
    public static GeoModel parseSingleGeoFromCache(ResourceLocation geoId) {
        if (geoId == null) {
            return null;
        }
        // geoId is a sub-model id ("ysmu:model/main" or "ysmu:model/arm"). Derive the
        // base id, then the main id for the encrypted-cache lookup. Calling
        // getMainId(geoId) directly would append "/main" a second time (e.g.
        // "ysmu:model/main/main") and miss the CACHED_MODEL_MD5 entry — silently
        // failing every background reload (vanilla hand / missing model after idle).
        ResourceLocation baseId = ModelIdUtil.getParentModelId(geoId);
        ResourceLocation mainId = ModelIdUtil.getMainId(baseId);
        String part = ModelIdUtil.getSubNameFromId(geoId);
        if (AssetManager.isEnabled()
            && (part.startsWith(PROJECTILE_KEY_PREFIX) || part.startsWith(VEHICLE_KEY_PREFIX))) {
            // ModelRenderTargetLoader.java:565-567,593-601. The texture and geometry share one representation.
            // A standalone reload must use the still-published source: reopening v32 would rename the MXC
            // default texture while the textures themselves remain installed under their original names.
            ModelData source = replacementSource(baseId, mainId, part);
            if (source == null) return null;
            BuiltGeo built = buildGeometry(baseId, source, part);
            if (built == null) return null;
            // ClientModelRenderTargetManager.java:702-713. Reject a retired source or revoked access at handoff.
            if (source == replacementSource(baseId, mainId, part)) return built.model;
            releaseNativeGeometry(built.model);
            return null;
        }
        ModelData data = loadLegacyModelData(mainId);
        if (data == null) {
            return null;
        }
        Map<String, byte[]> modelBytes = data.getModel();
        if (modelBytes == null || modelBytes.isEmpty()) {
            if (data.getPreParsedGeometry()
                .isEmpty()) {
                return null;
            }
        }
        for (String key : geometryKeys(data)) {
            ResourceLocation subId = ModelIdUtil.getSubModelId(baseId, key);
            if (geoId.equals(subId)) {
                BuiltGeo built = buildGeometry(baseId, data, key);
                return built == null ? null : built.model;
            }
        }
        return null;
    }

    /**
     * Drops the runtime state of the model catalogue being replaced by a new sync round (login, or a server
     * {@code /ysm reload} on the same connection).
     *
     * <p>
     * <b>What belongs to a reload and what belongs to the connection.</b> Everything keyed by a model's <em>content
     * or id as delivered by this round</em> is dropped here: the model list, geometry/animation/texture payload state,
     * registries. The roaming variables are deliberately <b>not</b> dropped: both {@code ClientRoamingKeys} and
     * {@code ClientRoamingStore} are keyed by the model's content hash, so a round that reloads the same content still
     * names the same namespace and the server still holds its values - throwing that authority away made a plain
     * {@code /ysm reload} blank every roaming setting until the next relog (review RB-2). Only the connection boundary
     * ({@link #clearConnectionState}) drops them, because then the server that owns them is gone. Stale keys for
     * changed content are harmless: a payload with different bytes yields a different key, and the server rejects a
     * report whose model key is not its current model's.
     *
     * <p>
     * The reporter is re-baselined here: the engine scopes it samples were just cleared, so its next tick
     * re-installs {@code RemoteAnimationVariables} from the (kept) authority copy and sends a FULL for the current key.
     */
    /** Releases every finished build still waiting for its publish, including builds a sync or disconnect drops. */
    private static void releaseCompletedBuilds() {
        BuiltModel built;
        while ((built = COMPLETED_BUILDS.poll()) != null) {
            // ModelRenderTargetCache.java:504-530 disposes cancelled candidates even before publication.
            // The engine cache never owned these handles. Disconnect may leave that cache intact.
            try {
                discardBuiltGeometry(built.geometry);
            } finally {
                built.close();
            }
        }
    }

    /**
     * Releases every queued batch still waiting for its texture upload. Client thread only: the deque is not
     * concurrent, and {@link #clearConnectionState} deliberately leaves it to the next tick (see there).
     */
    private static void releasePendingTextureUploads() {
        PendingTextureUpload pending;
        while ((pending = PENDING_TEXTURE_UPLOADS.pollFirst()) != null) {
            pending.discard();
        }
    }

    private static void clearUnpinnedIds(Set<ResourceLocation> ids) {
        if (fallbackAvailable) ids.removeIf(id -> !isDefaultModelId(id));
        else ids.clear();
    }

    private static void clearRuntimeModelCaches() {
        boolean tracing = ClientPerfTimeline.perfTraceEnabled();
        long clearStart = tracing ? System.nanoTime() : 0L;
        int modelsBefore = tracing ? MODELS.size() : 0;
        ysmu.LOG.info(
            "YSM client clearing runtime model caches: models={}, scales={}, extraInfo={}, extraAnimations={}",
            MODELS.size(),
            SCALE_INFO.size(),
            EXTRA_INFO.size(),
            EXTRA_ANIMATION_NAME.size());
        MODELS.clear();
        ModelIdentities.clear();
        // The geometry state and the tables it produces are serialised against the loader thread, which can be inside
        // a refusal while this runs; a refusal landing after the clear would leave GEOMETRY_FAILED entries describing
        // a connection that has ended.
        synchronized (GEOMETRY_STATE_LOCK) {
            clearUnpinnedIds(SCALE_INFO.keySet());
            clearUnpinnedIds(RENDER_LAYERS_FIRST.keySet());
            clearUnpinnedIds(DECLARED_DEFAULT_TEXTURES.keySet());
            clearUnpinnedIds(TRANSLUCENT_TEXTURES);
            clearUnpinnedIds(EXTRA_INFO.keySet());
            clearUnpinnedIds(EXTRA_ANIMATION_NAME.keySet());
            PENDING_ANIMATIONS.clear();
            PREPARED_ANIMATIONS.clear();
            ANIMATION_PREPARATION_IN_FLIGHT.clear();
            ANIMATION_PREPARATION_FAILED.clear();
            resumeInterruptedDefault();
            PENDING_GEOMETRY.clear();
            ModelTargetRetention.INSTANCE.clear();
            CATALOG_CONTENT.clear();
            CATALOG_ANIMATIONS_ACTIVATED.clear();
            CATALOG_RELOADABLE.clear();
            CATALOG_RELOADING.clear();
            CATALOG_RELOAD_FAILED.clear();
            releaseCompletedBuilds();
            releasePendingTextureUploads();
            GEOMETRY_REQUESTED.clear();
            clearUnpinnedIds(GEOMETRY_READY);
            GEOMETRY_FAILED.clear();
        }
        // The content signatures describe exactly the models being dropped here, so they go with them; otherwise a
        // model that is still identical to the previous server's copy would be skipped into an empty cache.
        REGISTERED_MODEL_CONTENT.clear();
        CONNECTION_REGISTERED_MODELS.clear();
        // The pack table belongs to the server whose models are being dropped; keeping it would label the next
        // server's folders with the previous server's names and cover art.
        ClientPackRegistry.clear();
        ClientModelMetadataRegistry.clear();
        PackUserFunctions.clear();
        // The preview animations belong to the models being dropped; keeping them would make the selection GUI ask the
        // next server's models for animations they never declared.
        ModelPreviewRegistry.clear();
        // The declared settings panels belong to the models being dropped as well, and for the same reason.
        ModelConfigRegistry.clear();
        com.fox.ysmu.client.roaming.ModelFormExecution.clear();
        // The GUI presentation images belong to the dropped models, and their textures have to be released explicitly
        // for the reason on guiImageTextureFor.
        clearGuiImages();
        // Roaming namespaces are keyed by model content hash, so a sync round that reloads the same content names the
        // same namespaces; the client store is the server-authority copy and is therefore kept across a reload (RB-2:
        // clearing it here made `/ysm reload` blank every roaming setting until relog). Only the connection boundary
        // drops it - see clearConnectionState.
        com.fox.ysmu.client.gui.ModelPreviewAnimationState.resetAll();
        // The registered sound names are keyed by main model id and belong to the models being dropped here, so they
        // go with them; the reference branch clears the same registry at this point
        // (ClientModelManager.clearRuntimeModelCaches → YSMSoundManager.clear()).
        YSMSoundManager.clear();
        ConditionManager.clear();
        OpenYsmAnimationControllerRegistry.clear();
        MolangPhysicsRuntime.clear();
        // The engine scopes the roaming reporter samples were just cleared, so re-baseline it: its next tick
        // re-installs
        // RemoteAnimationVariables from the kept authority copy for the current key and sends a FULL (RB-2). This is
        // also the case where a server-side FULL is pushed from the resync path; both are idempotent.
        com.fox.ysmu.client.roaming.ClientRoamingSync.reset();
        MolangInstructionExecutor.clearWarnings();
        MolangInstructionExecutor.clearTimelineLog();
        // The projectile index belongs to the models being dropped, and so does the per-projectile state those models
        // were driving.
        PROJECTILE_MODEL_IDS.clear();
        PROJECTILE_TEXTURE_IDS.clear();
        // The vehicle index belongs to the models being dropped for the same reason.
        VEHICLE_MODEL_IDS.clear();
        VEHICLE_TEXTURE_IDS.clear();
        com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime.clear();
        com.fox.ysmu.client.animation.controller.ProjectileTimelineRuntime.clear();
        com.fox.ysmu.client.renderer.ArrowProjectileRenderer.clearDumpedTrees();
        // The vehicle renderer's once-per-message warnings belong to the models being dropped too, so a reload reports
        // a still-broken vehicle again instead of staying silent.
        com.fox.ysmu.client.renderer.VehicleRenderer.clearWarnings();
        // Reference wiring: the reference releases the framework's assets at this point too
        // (reference ClientModelManager.java:2036 `AssetManager.clearAll()`). No-op while the
        // switch is off, in which case the caches are empty anyway.
        AssetManager.clearAll();
        // 防滑步的每玩家平滑倍速状态与表达式解析缓存随模型清空一起丢掉，避免换世界/重同步时
        // 把上一个世界的倍速带到下一个。参考分支在同一个位置调用
        // （reference ClientModelManager.java:2040 `MovementSpeedMatcher.clearAll()`）。
        com.fox.ysmu.client.animation.MovementSpeedMatcher.clearAll();
        // The model textures belong to the models being dropped here, so their registrations are released with them:
        // this is upstream's explicit release trigger (upstream CustomTextureManager.release) driven from the port's
        // existing model-unload path, and it is what makes the holders unreachable - the reachability trigger alone
        // could never fire, because 1.7.10's texture map keeps every registered texture alive. Each release is still
        // delayed by CustomTextureManager.DEFAULT_REMOVAL_DELAY_TICKS on the client tick, like upstream's. Runs after
        // the model list was cleared above, so no render site can still resolve one of these ids
        // (CustomPlayerModel.textureFor reads MODELS). See .agent/phase34-texture-release.md.
        ModelTextureRegistry.clear();
        // What each entity is currently shown with belongs to the model list being dropped here: upstream releases the
        // applied target with the catalog content it came from (EntityModelBinding:297-302), and this port's clear is
        // the whole list, so every record goes with it and the next frames draw the built-in default exactly as
        // upstream does during session negotiation. What the *entities* are then re-drawn from is decided by
        // CustomPlayerRenderer#resolveDrawnModel.
        AppliedModelRegistry.clear();
        // R6 of .agent/perf-audit-memory.md: three static expression/script tables were keyed by the catalog being
        // dropped here and had a clear() with no caller at all. Their entries describe model text (controller
        // conditions, per-model pack scripts), so they belong to the same lifetime as the model tables above.
        OpenYsmControllerExpressionEvaluator.clearCompiledCache();
        MolangScriptRegistry.clear();
        // The engine's own version of the same table: one parsed MolangExpression per distinct anim_time_update
        // expression text, shared by every controller. It is keyed by text and written when a controller first ticks
        // an animation carrying that field, so a client that visits several servers (or reloads several catalogs)
        // accumulates one expression graph per distinct text, and its clear() had no caller at all. It belongs to the
        // animations being dropped here, exactly like the two tables above; see AnimationController:397-403.
        AnimationController.clearAnimTimeUpdateCache();
        // The engine's two caches are the last piece: they outlive every table above and are not cleared by anything
        // else in this method. See releaseEngineCaches.
        releaseEngineCaches();
        if (tracing) {
            ysmu.LOG.info(
                "[YSMU-PERF] runtime cache clear models={} ms={}",
                modelsBefore,
                millisOf(System.nanoTime() - clearStart));
        }
    }

    /**
     * Releases the animation and geometry object graphs the connection owned from the engine's caches, keeping the
     * built-in default's (the one model whose assets this client materialises for itself and must never lose).
     *
     * <p>
     * <b>Why this exists.</b> {@code GeckoLibCache} is the engine's only ownership of parsed geometry and animation
     * files, and until this method it was never emptied: not on disconnect, not on a new sync round, and not by
     * {@code clearRuntimeModelCaches} — the only removal path was {@code GeoModelProvider.release}, which is gated on
     * the off-by-default {@code Config.ENABLE_IDLE_ASSET_EVICTION}. A client that visited several servers therefore
     * kept every geometry object graph (≈ 1.6 KB per cube, .agent/perf-audit-memory.md §1.1) and every parsed
     * animation graph (≈ 56 B per keyframe component, §1.2) of every model it had ever drawn.
     *
     * <p>
     * <b>Upstream's shape.</b> Upstream owns both stores per render target and closes them when the target is
     * cleaned ({@code model/resource/client/ModelRenderTarget.java:136-143} → {@code AnimationStore.close:162-167},
     * native model destroyed); the built-in default is a required lease that survives every session
     * ({@code ClientModelRenderTargetManager.java:620-632} pins it, {@code addRequired}). This method is the same
     * boundary at this port's owner, which is {@link #clearRuntimeModelCaches}: the model list it is about to drop is
     * the content these caches were built from.
     *
     * <p>
     * <b>Order matters.</b> Animation <em>state</em> goes first: every {@code AnimationData} (the shared world
     * animatable's, the first-person arm's and the GUI previews') holds controller queues and bone snapshots that
     * reference the parsed {@code KeyFrame} graphs, so dropping only the cache entries would leave those graphs
     * reachable from live animatables. {@code AnimationData.disposeAll()} is the engine's existing hook for exactly
     * that; this method is its first caller. The tickers it stops are recreated by
     * {@code AnimatedGeoModel#setLivingAnimations} on the next draw.
     *
     * <p>
     * Client thread only — it writes the engine's plain {@code HashMap}s, which the render path reads. Its only
     * caller, {@link #clearRuntimeModelCaches}, already runs there.
     */
    private static void releaseEngineCaches() {
        AnimationData.disposeAll();
        // The model stores hold the clips the engine cache used to hold, so they close with the connection; the
        // built-in
        // default's pinned stores stay (upstream closes a target's stores when the target is cleaned and never the
        // default's, ModelRenderTarget.java:136-143).
        ANIMATION_STORES.entrySet()
            .removeIf(entry -> {
                if (isDefaultModelId(entry.getKey())) return false;
                entry.getValue()
                    .close();
                return true;
            });
        refreshInstalledAnimationNames();
        Map<ResourceLocation, GeoModel> geoModels = GeckoLibCache.getInstance()
            .getGeoModels();
        List<GeoModel> released = new ArrayList<>();
        Iterator<Map.Entry<ResourceLocation, GeoModel>> iterator = geoModels.entrySet()
            .iterator();
        while (iterator.hasNext()) {
            Map.Entry<ResourceLocation, GeoModel> entry = iterator.next();
            if (isDefaultModelId(entry.getKey())) {
                continue;
            }
            released.add(entry.getValue());
            releaseNativeGeometry(entry.getValue());
            iterator.remove();
        }
        for (GeoModel model : released) {
            // The shared model provider keeps a bone registration plus a strong currentModel reference for the
            // geometry it last drew; without this the removed GeoModel stays reachable from the renderer
            // (AnimatedGeoModel#onModelReleased, :179-187).
            CustomPlayerModel.onGeoModelReleased(model);
        }
        // NativeObject.java:11-18 and ModelRenderTargetCache.java:296-314,504-530 release only owned
        // resources. A worker or standalone preview may be sampling geometry absent from this cache.
        // The shared world animatable also accumulates one AnimationData per entity it has ever drawn (the factory is
        // keyed by the renderer's unique id, which is the entity's), and the engine never removes one. They describe
        // the models being dropped here, so the connection boundary is where the renderer lets them go.
        CustomPlayerRenderer renderer = ClientProxy.getInstance();
        if (renderer != null) {
            renderer.disposeAnimationData();
        }
    }

    /**
     * The current connection's generation; see {@link #clearConnectionState}.
     * <p>
     * Exposed so work that is prepared off the client thread can state which connection it belongs to and be dropped
     * if that connection ended meanwhile. The generation guarded finished builds; a registration that straddles a
     * server switch needs the same treatment, because by the time it lands the parked tables belong to the new
     * server and a build requested from them would be stamped with the new generation.
     */
    public static long currentGeneration() {
        return SYNC_GENERATION;
    }

    public static void rememberCachedModel(String md5) {
        synchronized (CACHE_MD5) {
            if (!CACHE_MD5.contains(md5)) {
                CACHE_MD5.add(md5);
            }
        }
    }

    /**
     * Records the cache file path (OpenYSM encrypted format) for a model so its own
     * sound bytes can be re-read and re-decrypted on demand, after the parsed payload
     * that carried them is gone. Called from the sync parse path with the relative path
     * the payload's file was written under.
     */
    /** 评审 16：legacy 加密缓存路径；与 OpenYSM 格式分开，loadLegacyModelData 才能走对应解密器。 */
    public static void rememberLegacyModelCache(ResourceLocation modelId, String cachePath) {
        rememberLegacyModelCache(modelId, cachePath, false);
    }

    private static boolean isLocalLegacyBinding(ResourceLocation mainModelId) {
        return CLIENT_LOCAL_CACHE_MODELS.contains(mainModelId) && !OPENYSM_CACHE_FORMAT.contains(mainModelId);
    }

    public static void rememberLegacyModelCache(ResourceLocation modelId, String cachePath, boolean clientLocal) {
        rememberModelCache(modelId, cachePath, clientLocal, false);
    }

    public static void rememberOpenYsmModelCache(ResourceLocation modelId, String cachePath) {
        rememberOpenYsmModelCache(modelId, cachePath, false);
    }

    /**
     * @param clientLocal whether the association was written by {@code LocalModelLoader}; a later remote payload for
     *                    the same id replaces the association and clears the mark, so a disconnect cannot keep the
     *                    server's file as if it belonged to the local model.
     */
    public static void rememberOpenYsmModelCache(ResourceLocation modelId, String cachePath, boolean clientLocal) {
        rememberModelCache(modelId, cachePath, clientLocal, true);
    }

    /**
     * A cache binding is a new registration's file identity. Bump its epoch, retire the reload task that was reading
     * the previous binding, and clear the previous failure so this binding gets exactly one fresh attempt. This runs
     * on the client thread from the registration callback, after {@code registerAll}; the retired task may still be
     * running, but its generation/epoch checks will discard its result and it will not delete the new file.
     */
    private static void rememberModelCache(ResourceLocation modelId, String cachePath, boolean clientLocal,
        boolean openYsm) {
        if (modelId == null || isDefaultModelId(modelId) || cachePath == null || cachePath.isEmpty()) return;
        ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
        synchronized (GEOMETRY_STATE_LOCK) {
            CACHED_MODEL_MD5.put(mainId, cachePath);
            if (openYsm) OPENYSM_CACHE_FORMAT.add(mainId);
            else OPENYSM_CACHE_FORMAT.remove(mainId);
            if (clientLocal) CLIENT_LOCAL_CACHE_MODELS.add(mainId);
            else CLIENT_LOCAL_CACHE_MODELS.remove(mainId);
            long nextEpoch = REGISTRATION_EPOCH.merge(mainId, 1L, Long::sum);
            CatalogReloadTask existing = CATALOG_RELOADING.get(modelId);
            if (existing != null && existing.epoch < nextEpoch) {
                CATALOG_RELOADING.remove(modelId, existing);
            }
            CATALOG_RELOAD_FAILED.remove(modelId);
        }
    }

    /** Caller holds {@link #GEOMETRY_STATE_LOCK}. */
    private static void bumpRegistrationEpochLocked(ResourceLocation modelId) {
        long nextEpoch = REGISTRATION_EPOCH.merge(ModelIdUtil.getMainId(modelId), 1L, Long::sum);
        CatalogReloadTask existing = CATALOG_RELOADING.get(modelId);
        if (existing != null && existing.epoch < nextEpoch) {
            CATALOG_RELOADING.remove(modelId, existing);
        }
        CATALOG_RELOAD_FAILED.remove(modelId);
    }

    /** Caller holds {@link #GEOMETRY_STATE_LOCK}. Drops the old payload's runtime state, not the new catalog entry. */
    private static void retireReplacedGeometryLocked(ResourceLocation modelId, @Nullable String replacement) {
        // ModelRenderTargetCache.java:220-247. The 1.7 catalog row (op:) and its full payload (o:) share
        // the advertised identity. Keep its waiting consumers as the manifest gains runtime content.
        boolean withdrawn = replacement == null || !replacement.equals(previewContentKey(modelId));
        if (withdrawn) ModelTargetRetention.INSTANCE.retire(modelId);
        ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
        for (ResourceLocation id : allIdsOf(modelId)) {
            PENDING_GEOMETRY.remove(id);
            GEOMETRY_READY.remove(id);
            GEOMETRY_FAILED.remove(id);
            GEOMETRY_REQUESTED.remove(id);
            CATALOG_ANIMATIONS_ACTIVATED.remove(id);
        }
        // EntityModelBinding.java:288-290,345-360,557-569. Other applied targets keep their leases.
        // With this exact revision withdrawn, none of its aliases still passes the 1.7 isModelReady gate.
        if (withdrawn && !isDefaultModelId(modelId) && MODELS.containsKey(modelId)) {
            retireInstalledParts(modelId);
        }
        PENDING_ANIMATIONS.remove(mainId);
        PREPARED_ANIMATIONS.remove(mainId);
        ANIMATION_PREPARATION_IN_FLIGHT.remove(mainId);
        ANIMATION_PREPARATION_FAILED.remove(mainId);
        // Texture ids are sub-ids of the model (model/skin.png), so their parent is the model id.
        TRANSLUCENT_TEXTURES.removeIf(textureId -> modelId.equals(ModelIdUtil.getParentModelId(textureId)));
        CATALOG_CONTENT.remove(modelId);
    }

    private static void retireInstalledParts(ResourceLocation modelId) {
        // ModelRenderTargetLoader.java:575-600, ModelRenderTargetCache.java:430-461. Each revision owns
        // its whole target, including an optional arm. The 1.7 engine indexes parts only by name. Retire
        // the previous source's keys before replacing the catalog row, including keys the new source omits.
        ModelData previous = CATALOG_CONTENT.get(modelId);
        if (previous != null) {
            for (String key : geometryKeys(previous)) {
                retireGeometryPart(ModelIdUtil.getSubModelId(modelId, key));
            }
            return;
        }
        // Eager installs and a remote source withdrawn on the disconnect thread leave only the client index.
        retireGeometryPart(ModelIdUtil.getMainId(modelId));
        retireGeometryPart(ModelIdUtil.getArmId(modelId));
        for (String match : PROJECTILE_MODEL_IDS.getOrDefault(modelId, Collections.emptyList())) {
            retireGeometryPart(ModelIdUtil.getSubModelId(modelId, PROJECTILE_KEY_PREFIX + match));
        }
        for (String match : VEHICLE_MODEL_IDS.getOrDefault(modelId, Collections.emptyList())) {
            retireGeometryPart(ModelIdUtil.getSubModelId(modelId, VEHICLE_KEY_PREFIX + match));
        }
    }

    /** A disk cache inventory is not a publication. Replay only this connection's bound legacy members. */
    public static void reloadBoundLegacyModels() {
        long generation = currentGeneration();
        CACHED_MODEL_MD5.forEach((mainId, fileName) -> {
            if (OPENYSM_CACHE_FORMAT.contains(mainId)) return;
            var model = ModelIdUtil.getModelIdFromMainId(mainId);
            if (CONNECTION_REGISTERED_MODELS.contains(model))
                RequestLoadModel.loadModel(fileName, ModelIdentities.location(model), generation);
        });
    }

    public static List<String> getCachedModelSnapshot() {
        synchronized (CACHE_MD5) {
            return new ArrayList<>(CACHE_MD5);
        }
    }

    /**
     * The connection boundary: everything a connection delivered stops being usable here, and everything this client
     * owns for itself keeps working.
     *
     * <p>
     * <b>Why the split exists.</b> Upstream's model content lives in a process-level local catalog that outlives
     * every connection, and a session adds a <em>remote projection</em> on top of it. A disconnect withdraws that
     * projection and immediately re-projects the latest local snapshot - "该过程不 materialize、restore 或等待共享
     * worker，也不清空已完成 resource cache" ({@code docs/architecture/model-management/catalog-and-sources.md:31},
     * {@code reload-and-publication.md:42}), and the local catalog keeps scanning and publishing while a connection is
     * open. Dropping the state of a model the client's own catalogue carries is a port-only outcome, and it breaks the
     * client for good on a peer that will never re-send that model:
     * <ul>
     * <li>{@link #ensureGeometry} distinguishes "parked, a build is coming" from "an id this manager knows nothing
     * about" by the presence of a {@link #PENDING_GEOMETRY} entry, and answers "nothing to wait for" for the second
     * ({@code :951-957}). An id that is still listed in {@link #MODELS} but has no payload anywhere therefore never
     * builds again: it is reported unpublished on every frame, so the renderer substitutes the built-in default
     * ({@code CustomPlayerRenderer#selectDrawn}) and the first-person arm stays vanilla
     * ({@code FirstPersonHandRenderer#getCustomHandRenderContext:504-509}).</li>
     * <li>{@link com.fox.ysmu.client.sync.LocalModelLoader} skips ids that are already listed, so nothing re-registers
     * it either.</li>
     * </ul>
     * A YSMU peer hides this because every new connection re-sends its catalogue, which re-creates the payload (the
     * sync's own {@link #clearRuntimeModelCaches} clears the list first, so list and payload stay consistent). A peer
     * without YSMU - but also single player, whose integrated server does the same - never does, and there the client
     * keeps only the built-in default.
     *
     * <p>
     * <b>What is kept and what is dropped.</b> The payload state of a client-local model is kept; everything the
     * connection delivered is dropped, which is what keeps a payload parked for the previous connection from being
     * built and published as the next connection's model (the generation is stamped when a build is submitted, not
     * when its payload was parked, so the generation check alone cannot cover a payload that simply stayed parked).
     * A refusal is dropped for every model: upstream re-grants a new attempt on a connection change
     * ({@code failure-and-recovery.md:13,28}). The roaming authority copy ({@code ClientRoamingKeys},
     * {@code ClientRoamingStore}, its authoritative-key marks) is connection-owned too and is dropped here only: it
     * describes save data held by the server this connection talks to, and phase78's reload path keeps it because a
     * reload does not change the server (see {@link #clearRuntimeModelCaches}, review RB-2).
     */
    public static void clearConnectionState() {
        lastCatalogReloadProfile = null;
        // ClientAssetTransfer.java:414-432. Disconnect and catalog replacement retire pending legacy transfers
        // under the same lock as the final cache rename, including a reply still waiting for a world.
        beginCatalogGeneration();
        clearCachedModelMd5(true);
        // These structures are all concurrent, so writing them from whichever thread raises the disconnect is safe.
        synchronized (GEOMETRY_STATE_LOCK) {
            // An entity request must never keep the departed client world alive. Passing null doesn't read
            // that world or dispose engine resources on the disconnect thread.
            ModelTargetRetention.INSTANCE.releaseRemovedEntities(null);
            resumeInterruptedDefault();
            dropConnectionDelivered(PENDING_GEOMETRY);
            for (ResourceLocation modelId : CONNECTION_REGISTERED_MODELS) {
                ModelTargetRetention.INSTANCE.retire(modelId);
            }
            dropConnectionDelivered(CATALOG_CONTENT);
            CATALOG_ANIMATIONS_ACTIVATED.clear();
            // A local model's payload may still be re-read from its own cache after the connection ends, while a
            // server-delivered model is re-delivered by the next sync. Keep the marker only where a file association
            // actually survived the clear above: a local id whose association belonged to the remote round has
            // nothing to reload.
            CATALOG_RELOADABLE.removeIf(ClientModelManager::isConnectionRegistered);
            CATALOG_RELOADABLE.removeIf(id -> !hasReloadableClientCache(id));
            CATALOG_RELOADING.clear();
            CATALOG_RELOAD_FAILED.clear();
            dropConnectionDelivered(PENDING_ANIMATIONS);
            dropConnectionDelivered(PREPARED_ANIMATIONS);
            ANIMATION_PREPARATION_IN_FLIGHT.removeIf(ClientModelManager::isConnectionRegistered);
            // Per-connection bookkeeping: a new connection gets a new preparation attempt, and a task still running
            // for the old payload is discarded by prepareAnimations' PENDING identity check.
            ANIMATION_PREPARATION_FAILED.clear();
            GEOMETRY_READY.removeIf(ClientModelManager::isConnectionRegistered);
            // The request marker goes for every model: a build that was in flight when the connection ended is
            // discarded by publishBuiltModelChecked's generation check, and the marker is what would stop the model
            // from ever being requested again.
            GEOMETRY_REQUESTED.clear();
            // A refusal is per connection: the same bytes get a new attempt on the next one, which is upstream's rule
            // for an eligibility change. The refusal also removed the parking entry, so the retry only happens when
            // the payload is registered again (LocalModelLoader: an explicit load, or a peer's sync).
            GEOMETRY_FAILED.clear();
            // A finished build's payload is either still parked above (and is then built again on demand) or belonged
            // to the connection, so publishing it is neither possible - the generation no longer matches - nor wanted.
            releaseCompletedBuilds();
            // PENDING_TEXTURE_UPLOADS is a client-thread ArrayDeque. This method can run on the disconnect thread, so
            // it must not clear or poll it here; the next tick's uploadPendingTextures sees the generation no longer
            // match, removes each stale entry and releases its lease. The completed queue above is a concurrent queue
            // and can be drained safely from this thread.
            // The ownership mark has done its work for this boundary; the next registration describes its own source.
            ModelIdentities.withdraw(CONNECTION_REGISTERED_MODELS);
            dropConnectionDelivered(REGISTERED_MODEL_CONTENT);
            CONNECTION_REGISTERED_MODELS.clear();
        }
        // The plain HashMaps are deliberately not touched here - MODELS, SCALE_INFO, RENDER_LAYERS_FIRST, EXTRA_INFO
        // and EXTRA_ANIMATION_NAME are read by the render thread and this method runs on the thread that raises the
        // disconnect. AUTO withdraws them on the client thread at negotiation, before its first prepareModelSync.
        // The roaming authority copy is connection-owned (content-hash keys, values are the server's save data), so it
        // ends here and not at a reload: a reload keeps it (see clearRuntimeModelCaches), a disconnect drops it.
        com.fox.ysmu.client.roaming.ClientRoamingKeys.clear();
        com.fox.ysmu.client.roaming.ClientRoamingStore.clear();
        OpenYsmModelSyncClient.clearConnectionState();
        if (Thread.currentThread() == clientThread) {
            releaseWithdrawnGuiImages();
        } else {
            var client = Minecraft.getMinecraft();
            if (client != null) client.func_152344_a(ClientModelManager::releaseWithdrawnGuiImages);
        }
    }

    /**
     * Whether {@code modelOrSubId} is a model that exists only on this client - the port-specific
     * {@code LocalModelLoader}/{@code /ysmclient load} case - rather than one the connected server can see.
     *
     * <p>
     * <b>Why this query exists.</b> phase78 moves config actions and roaming persistence to the server: the client
     * sends a typed {@code C2SConfigAction} / {@code C2SRoamingChanges} and the server validates them against
     * <em>its own</em> model declarations ({@code ServerModelManager.configDeclarationsFor}). A model only this client
     * carries has no server-side declarations, so such a message can only be dropped - for those models the port runs
     * the form program locally instead ({@code client/roaming/ConfigActionRuntime}) and never reports roaming. Upstream
     * has no client-only models at all, so this distinction is port-specific and exists only because the
     * {@code LocalModelLoader} feature it supports does not exist upstream (AGENTS.md).
     * </p>
     *
     * <p>
     * <b>How it is answered.</b> {@link #isConnectionDeliveredModel} already answers "was this payload delivered by
     * the connection" from the client's own catalogue ({@link ServerModelManager#CACHE_NAME_INFO}, the index
     * {@code LocalModelLoader} registers from). A model that is not in that catalogue came from the server, hence is
     * not
     * client-only. The built-in pack is the exception the catalogue test cannot see: the client carries its own copy of
     * {@code assets/ysmu/builtin} (so the catalogue says "local"), but every YSMU server carries the same pack and
     * serves it, so built-in models - notably the fallback {@code default}, whose own settings include the roaming
     * forms
     * acceptance uses - must keep the remote channel. Those are excluded explicitly, as is the pinned fallback id.
     * </p>
     *
     * <p>
     * <b>Integrated server (review RB-1).</b> In single player the client and the integrated server share the same
     * JVM and therefore the same static {@link ServerModelManager#OPEN_YSM_SYNC_INFO}: {@code CommonProxy.preInit}
     * runs {@code ServerModelManager.reloadPacks()} before {@code ClientProxy.init}, so the catalogue is the integrated
     * server's own scan of {@code config/ysmu/{builtin,custom,auth}}. The catalogue test would then call <em>every</em>
     * custom model client-only, which stops config actions from being broadcast and (worse) stops the roaming reporter,
     * so a custom pack's roaming settings would never persist in single player. It must therefore answer {@code false}
     * whenever an integrated server is running: that server scanned the same catalogue and can validate and persist
     * those models. Only a <em>dedicated</em> server can have a catalogue the client has and the server lacks.
     * </p>
     *
     * @param modelOrSubId a base model id, or any sub-model id such as {@code ysmu:model/main}
     */
    public static boolean isClientOnlyModel(@Nullable ResourceLocation modelOrSubId) {
        if (modelOrSubId == null) {
            return false;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.isIntegratedServerRunning()) {
            return false;
        }
        if (isConnectionDeliveredModel(modelOrSubId)) {
            return false;
        }
        ResourceLocation base = ModelIdUtil.getParentModelId(modelOrSubId);
        return !isDefaultModelId(base) && !ServerModelManager.isBuiltinModel(base);
    }

    /**
     * Whether the payload for {@code modelOrSubId} was <b>delivered by a connection</b> rather than belonging to this
     * client's own catalogue of models scanned from {@code config/ysmu/{builtin,custom,auth}}.
     *
     * <p>
     * {@link ServerModelManager#CACHE_NAME_INFO} includes both local legacy and OpenYSM members. It is the index
     * {@code ServerModelManager.reloadPacks} builds on this side too, and the one
     * {@link com.fox.ysmu.client.sync.LocalModelLoader} registers from - so this asks the structure that owns the
     * answer instead of keeping a second record of which ids were registered locally.
     *
     * @param modelOrSubId a base model id, or any sub-model id such as {@code ysmu:model/main}
     */
    private static boolean isConnectionDeliveredModel(@Nullable ResourceLocation modelOrSubId) {
        if (modelOrSubId == null) {
            return true;
        }
        // The catalogue is keyed by the model's own id, which may itself contain slashes (a model inside a pack
        // folder). Check the id itself before stripping a sub-model segment, otherwise a local pack model would be
        // mistaken for a connection payload because only its parent directory name is absent from the catalogue.
        if (ServerModelManager.CACHE_NAME_INFO.containsKey(modelOrSubId.getResourcePath())) {
            return false;
        }
        return !ServerModelManager.CACHE_NAME_INFO.containsKey(
            ModelIdUtil.getParentModelId(modelOrSubId)
                .getResourcePath());
    }

    /** Drops every entry of {@code table} whose payload the connection registered, i.e. keeps this client's own. */
    private static <T> void dropConnectionDelivered(Map<ResourceLocation, T> table) {
        table.keySet()
            .removeIf(ClientModelManager::isConnectionRegistered);
    }

    /**
     * Whether the last registration for this id came from the connected server. Accepts a base id or a sub-model id
     * because the payload tables are keyed both ways.
     */
    private static boolean isConnectionRegistered(@Nullable ResourceLocation modelOrSubId) {
        if (modelOrSubId == null) {
            return false;
        }
        return CONNECTION_REGISTERED_MODELS.contains(modelOrSubId)
            || CONNECTION_REGISTERED_MODELS.contains(ModelIdUtil.getParentModelId(modelOrSubId));
    }

    /**
     * Forgets which cache file each model was read from.
     *
     * @param keepClientLocalModels whether the entries of models the client's own catalogue carries survive: the
     *                              encrypted client cache file is still there and
     *                              {@link com.fox.ysmu.client.sync.OpenYsmModelSyncClient#readClientCacheToClearBytes}
     *                              can still open it with the local key, so those records stay valid across a
     *                              connection boundary, while a model delivered by the connection loses the only place
     *                              its bytes could be re-read from
     */
    private static void clearCachedModelMd5(boolean keepClientLocalModels) {
        synchronized (CACHE_MD5) {
            CACHE_MD5.clear();
        }
        // The "model → encrypted cache file" map describes the models of the connection that just ended (or that is
        // about to start a new sync round), and so does the format flag beside it.
        if (keepClientLocalModels) {
            // Keep only associations LocalModelLoader wrote. A local model can share its id with a model the server
            // delivered; that remote payload replaced the file association, and keeping it would make the client
            // reload the remote content as if it were the local model after the disconnect.
            CACHED_MODEL_MD5.keySet()
                .removeIf(id -> isConnectionDeliveredModel(id) || !CLIENT_LOCAL_CACHE_MODELS.contains(id));
            OPENYSM_CACHE_FORMAT.removeIf(id -> !CACHED_MODEL_MD5.containsKey(id));
            CLIENT_LOCAL_CACHE_MODELS.retainAll(CACHED_MODEL_MD5.keySet());
            return;
        }
        CACHED_MODEL_MD5.clear();
        OPENYSM_CACHE_FORMAT.clear();
        CLIENT_LOCAL_CACHE_MODELS.clear();
    }

    private static byte[] getBytes(Path root, String fileName) throws IOException {
        return FileUtils.readFileToByteArray(
            root.resolve(fileName)
                .toFile());
    }

    @Nullable
    private static List<IChatComponent> handleExtraInfo(ResourceLocation id, @Nullable ExtraInfo extraInfo) {
        if (extraInfo == null || StringUtils.isBlank(extraInfo.getName())) {
            return null;
        }
        List<IChatComponent> component = Lists.newArrayList();
        IChatComponent textComponent = new ChatComponentText(extraInfo.getName());
        textComponent.getChatStyle()
            .setColor(EnumChatFormatting.GOLD);
        component.add(textComponent);
        if (StringUtils.isNoneBlank(extraInfo.getTips())) {
            String[] split = extraInfo.getTips()
                .split("\n");
            for (String s : split) {
                IChatComponent lineComponent = new ChatComponentText(s);
                lineComponent.getChatStyle()
                    .setColor(EnumChatFormatting.GRAY);
                component.add(lineComponent);
            }
        }
        if (extraInfo.getAuthors() != null && extraInfo.getAuthors().length != 0) {
            component.add(
                new ChatComponentTranslation(
                    "gui.yes_steve_model.model.authors",
                    StringUtils.join(extraInfo.getAuthors(), "丨")));
        }
        if (StringUtils.isNoneBlank(extraInfo.getLicense())) {
            component.add(new ChatComponentTranslation("gui.yes_steve_model.model.license", extraInfo.getLicense()));
        }
        return component;
    }
}
