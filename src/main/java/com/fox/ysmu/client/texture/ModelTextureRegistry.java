package com.fox.ysmu.client.texture;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.annotation.Nullable;

import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

/**
 * The port's ownership of a model's uploaded textures: one {@link TextureHolder} per texture id, held for exactly as
 * long as the model list that owns it.
 *
 * <h3>Why this class has to exist (and why upstream does not have it)</h3>
 * <p>
 * Upstream's release trigger is reachability: its callers - the model-selection GUI's tiles
 * ({@code tmp/YesSteveModel-dev-1.20/.../gui/button/CatalogModelCardState.java:49-53}), the pack covers
 * ({@code .../gui/button/PackButton.java:35}) - hold a {@code TextureHolder} as a field and replace it when the tile
 * is paged, so the old holder simply becomes unreachable.
 *
 * <p>
 * This port's model textures have no such owner: {@code ClientModelManager.registerTexture} uploads them and
 * nothing keeps a per-texture object at all. Worse, once the texture is in the platform's texture map it is
 * <b>strongly reachable no matter what the mod does</b> - 1.7.10's {@code TextureManager.mapTextureObjects} has no
 * removal API (see {@link TextureMapAccess}). A holder kept nowhere would therefore never become unreachable, and the
 * mechanism would be inert. So this class is the missing owner, and it is deliberately the smallest one that makes
 * the port's existing model-unload path able to drop the holder:
 *
 * <ul>
 * <li>{@link #register} is called from {@code ClientModelManager.registerTexture} - the one place this port uploads
 * a model's texture. It is also the call that hands the registry's id to the platform
 * ({@code CustomTextureManager.register(texture, id)}), so the texture is published under the model's own
 * texture id - the one {@code CustomPlayerModel.textureFor} resolves and every render site binds - rather than
 * under a synthetic per-registration id. See {@code CustomTextureManager}'s "The registration id" section.</li>
 * <li>{@link #clear} is called from {@code ClientModelManager}'s {@code clearRuntimeModelCaches}, i.e. the existing
 * model-unload / reconnect path ({@code prepareModelSync}), where the whole model list those textures belong to
 * is dropped. It releases every holder of that list immediately, which is upstream's explicit trigger
 * ({@code CustomTextureManager.release}, upstream {@code :33-36}) - except the built-in default model's, which is
 * not part of that list and stays registered; see {@link #clear(boolean)}.</li>
 * <li>{@link #tick} is called from {@code ClientModelManager.tick}, the client tick, and is the same render-thread
 * step upstream drives from its client tick (upstream {@code client/event/ClientTickEvent.java:28}).</li>
 * </ul>
 *
 * <p>
 * Upstream's release is the <em>only</em> release policy here. The reference branch's idle policy
 * ({@code unloadIdleTextures}, reference {@code ClientModelManager.java:1845-1896} - a 30 s idle timestamp table plus
 * {@code Config.TEXTURE_RELEASE_BYTES_ON_IDLE}) is still <b>not</b> ported: this class adds no idle timeout and no
 * heap-byte release, and the open owner decision recorded in {@code .agent/phase32-asset-eviction-subsystem.md}
 * member 3 and {@code .agent/phase40-eviction-members.md} still stands - the release half needs a restore seam that
 * lives in {@code ClientModelManager} (see {@link #enforceVramBudget} for the exact boundary).
 *
 * <p>
 * What <em>is</em> here is the reference's <b>VRAM budget</b> ({@link Config#TEXTURE_VRAM_BUDGET_MB},
 * {@link #enforceVramBudget}): when the uploaded footprint exceeds the budget, whole models' GPU copies are freed
 * LRU-first while their registration, platform map entry and heap bytes stay put, so the next bind re-uploads
 * directly. That half is expressible entirely inside this package (the free/re-upload pair is
 * {@link OuterFileTexture#freeGlTexture()} / {@link OuterFileTexture#getGlTextureId()}), which is why it is delivered
 * and the idle-bytes half is not. With the budget at 0 - the documented "off" value - nothing is recorded and
 * nothing is evicted; see {@link #touch}.
 *
 * <h3>Safety</h3>
 * <ul>
 * <li>Until publication the candidate also owns its bindings through {@link UploadBatch}. After commit only
 * this registry holds them. Dropping a holder in {@link #clear} makes it unreachable, so
 * {@code Cleaner}'s callback fires - the mechanism's own trigger - and the explicit
 * {@link CustomTextureManager#release} in {@link #clear} is upstream's second trigger, not a replacement
 * for it.</li>
 * <li>{@link #clear} runs in the same call as the model-list clear
 * ({@code ClientModelManager.clearRuntimeModelCaches}), so no render site can still be told to bind a released
 * id: {@code CustomPlayerModel.textureFor} resolves through that same model list and falls back to the built-in
 * default while it is empty ({@code client/model/CustomPlayerModel.java:81-92}). That fallback is why the built-in
 * default's own textures are held back from the release rather than re-created on demand - nothing re-registers
 * them on this path; see {@link #clear(boolean)}.</li>
 * <li>A released texture is re-created on demand: the next model registration calls {@link #register} again, and a
 * resource reload / re-sync re-requests the model and re-uploads every texture
 * ({@code ClientModelManager.uploadTextures}). {@link #register} forgets the previous holder for that id, so a
 * re-upload can never keep an old registration alive.</li>
 * </ul>
 */
public final class ModelTextureRegistry {

    /** Live model textures, in registration order (diagnostics only; nothing iterates it per frame). */
    private static final Map<ResourceLocation, Holder> TEXTURES = new LinkedHashMap<>();

    /**
     * Last bind time (ms) per texture id, the reference's {@code TEXTURE_LAST_USED} (reference
     * {@code ClientModelManager.java:223}). Only written while {@link Config#TEXTURE_VRAM_BUDGET_MB} is on, and only
     * from {@link #touch}, which every bind reaches through {@link OuterFileTexture#getGlTextureId()}.
     */
    private static final Map<ResourceLocation, Long> TEXTURE_LAST_USED = new HashMap<>();

    /**
     * How long (ms) a texture's last bind keeps it out of budget eviction. The reference's own anti-thrash window
     * (reference {@code ClientModelManager.java:233}, {@code TEXTURE_PROTECT_MS = 5_000}): freeing a texture that is
     * about to be bound again would upload → evict → re-upload every frame.
     */
    private static final long TEXTURE_PROTECT_MS = 5_000L;

    /**
     * Total VRAM footprint (bytes) of uploaded textures this registry owns. Maintained by
     * {@link OuterFileTexture} upload/free callbacks through {@link #onTextureGpuBytesChanged}, so
     * {@link #enforceVramBudget} is one comparison away from a no-op (the reference keeps the same counter, reference
     * {@code ClientModelManager.java:240}).
     */
    private static long textureGpuBytes;

    private ModelTextureRegistry() {}

    /**
     * ModelRenderTargetLoader.java:691-745 and HostTexturePublisher.java:27-54. A candidate owns the
     * bindings until the target adopts them. The 1.7 uploader may span several ticks and reuses model ids,
     * so retire only the exact registrations still owned by this candidate, including an unpublished default.
     */
    public static final class UploadBatch implements AutoCloseable {

        private final List<TextureHolder> bindings;

        public UploadBatch(int count) {
            bindings = new ArrayList<>(count);
        }

        public void register(ResourceLocation id, OuterFileTexture texture) {
            TextureHolder binding = ModelTextureRegistry.register(id, texture);
            if (binding == null) throw new IllegalArgumentException("Invalid model texture binding");
            bindings.add(binding);
        }

        /** The published target now owns the registrations through TEXTURES. */
        public void commit() {
            bindings.clear();
        }

        @Override
        public void close() {
            if (bindings.isEmpty()) return;
            for (TextureHolder binding : bindings) {
                Holder current = TEXTURES.get(binding.id());
                if (current != null && current.holder == binding) release(binding.id(), current);
            }
            bindings.clear();
        }
    }

    /**
     * Registers one model texture under the model's own texture {@code id}, returning its holder.
     *
     * <p>
     * Re-uploading an id that was already live replaces its holder, and the replaced holder is <b>dropped, not
     * released</b>: dropping it makes it unreachable, so the mechanism's own trigger (`Cleaner` in
     * {@link CustomTextureManager}) starts the delayed release for it, and its cleanup event carries the nonce of a
     * superseded activation - which {@link TextureRegistrationState#release} answers with {@code IGNORED}
     * ({@code TextureRegistrationState.java:47-50}). Calling {@code CustomTextureManager.release} here instead would
     * add nothing: the id has already been handed to the new registration, so the explicit release would no longer be
     * about the object it names, and the identity-checked {@code MinecraftHost.release} would decline it anyway.
     *
     * <p>
     * The id is also what the platform publishes the texture under
     * ({@link CustomTextureManager#register(AbstractTexture, ResourceLocation)}), because it is the id
     * {@code CustomPlayerModel.textureFor} resolves and every render site binds.
     */
    public static TextureHolder register(ResourceLocation id, AbstractTexture texture) {
        if (id == null || texture == null) {
            return null;
        }
        Holder previous = TEXTURES.remove(id);
        if (previous != null) {
            // Forget the old holder; the manager's weak view lets the trigger fire on the next collection.
            previous.holder = null;
            // The replaced texture keeps its GL copy until the platform re-registration deletes it
            // (CustomTextureManager.MinecraftHost.register), but it can never be bound again, so its accounting must
            // leave the budget counter now or the counter would grow by one model per re-sync. The reference never
            // needs this step because it skips a re-registration whose bytes are unchanged (its TEXTURE_CONTENT_HASH,
            // reference ClientModelManager.java:1172-1189); this port re-registers every id on every publish.
            forgetGpuAccounting(previous.owner);
        }
        // Before the platform registration: that call runs loadTexture -> uploadImage, and the upload already reports
        // to the budget counter, so the object must know which id it belongs to by then.
        if (texture instanceof OuterFileTexture outer) {
            outer.setRegistryId(id);
        }
        // The id goes with the texture: the platform must publish this texture under the id every bind site uses
        // (the model's own texture id), not under a synthetic per-registration one - see CustomTextureManager's
        // "The registration id" section.
        try {
            TextureHolder holder = CustomTextureManager.register(texture, id);
            TEXTURES.put(id, new Holder(texture, holder));
            return holder;
        } catch (RuntimeException | Error failure) {
            // HostTexturePublisher.java:82-102. TextureManager.java:87-114 may throw after allocating a
            // GL name but before installing a mapping. The batch cannot close a binding it never received.
            try {
                if (texture instanceof OuterFileTexture outer) {
                    outer.forgetGpuAccounting();
                    outer.deleteGlTexture();
                }
                CustomTextureManager.release(texture);
            } catch (RuntimeException | Error cleanupFailure) {
                if (cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    /**
     * Releases every holder that belongs to the connection-scoped model list - i.e. every model this client was
     * synced - and forgets the holders. Called from the existing model-unload / reconnect path; see the class
     * javadoc. Never touches a texture outside this registry.
     *
     * <p>
     * The built-in default model's own textures are <b>kept</b>: it is not part of that list, its resources are
     * initialized once per client session and upstream requires them to stay available for the whole session
     * ({@code ClientModelRenderTargetManager}'s {@code defaultInitialization}/{@code requireAvailable}). The reason it
     * cannot simply be released and re-uploaded like the other models is on {@link #clear(boolean)}.
     *
     * <p>
     * Both of upstream's triggers are used here, in the order that matters: the strong holder is dropped first, so
     * the reachability trigger is armed; then the explicit release is upstream's second, immediate trigger
     * ({@code CustomTextureManager.release}, upstream {@code :33-36}), which is what actually starts the delayed
     * release on this tick instead of waiting for a collection. A texture a {@link #register} already replaced has no
     * holder left to drop and is skipped - its registration is already unreachable, and releasing it here would key
     * the manager's id-based release onto whatever now owns that id.
     */
    public static void clear() {
        clear(true);
    }

    /**
     * {@link #clear()} with the pin on the built-in default model's textures switchable, so a test can also reach the
     * "nothing survives" state. Production always passes {@code true}.
     *
     * <h4>Why the built-in default model's textures are pinned</h4>
     * <p>
     * {@code CustomPlayerModel.textureFor} answers {@code CustomPlayerModel.DEFAULT_TEXTURE} - that model's own
     * texture id - for every entity whose real model this connection has not published yet, and the renderer draws the
     * built-in default's geometry in exactly that state
     * ({@code CustomPlayerRenderer#doRenderModel}, {@code CustomPlayerModel#getModel}). An id bound while the platform
     * has no entry for it is answered by {@code TextureManager.bindTexture} with a fresh {@code SimpleTexture}, which
     * looks the id up in the resource packs, cannot succeed and leaves the id pointing at the game's shared missing
     * texture for the rest of the session - together with one {@code Failed to load texture} + {@code
     * FileNotFoundException} log line. So the fallback's texture is not an ordinary model texture: it has to be
     * registered for as long as anything may ask for it.
     *
     * <p>
     * Releasing it here was a real defect: this method ran at every model sync while nothing re-registers the
     * default model except {@code loadDefaultModel()} (a resource reload) or the server syncing it again, so the
     * client could end up with a fallback whose texture no longer exists. The lazy asset eviction already pins this
     * same model, and for the same reason ({@code AssetManager#tick}: "the built-in fallback model must stay
     * resident" - it has no encrypted client cache to be restored from), which is where
     * {@link ClientModelManager#isDefaultModelId} comes from.
     */
    static void clear(boolean keepBuiltInFallback) {
        // Each released id loses its LRU entry together with its registration - including a timestamp written after
        // an earlier clear by a bind of the released id, whose object stays reachable from the platform's texture
        // map until the delayed release runs - so no stale timestamp can outlive the registration it describes. A
        // pinned id keeps its own: it is still bindable, so its timestamp is still true.
        List<Map.Entry<ResourceLocation, Holder>> owned = new ArrayList<>(TEXTURES.entrySet());
        int count = 0;
        for (Map.Entry<ResourceLocation, Holder> entry : owned) {
            Holder holderEntry = entry.getValue();
            if (keepBuiltInFallback && ClientModelManager.isDefaultModelId(entry.getKey())) {
                // Pinned; see this method's javadoc. Not removed from TEXTURES, not forgotten from the budget and no
                // release started, so it stays bindable for the session.
                continue;
            }
            if (release(entry.getKey(), holderEntry)) count++;
        }
        // Defensive: the counter is rebuilt from the entries that survived, so nothing this registry no longer owns
        // can keep the footprint above the budget - the guarantee the old unconditional reset provided. Rebuilding
        // rather than dropping to zero is what keeps a pinned fallback's bytes visible to the budget; the released
        // entries above already gave theirs back. The GL names they still hold are freed by their delayed release,
        // not here.
        if (!keepBuiltInFallback) {
            TEXTURE_LAST_USED.clear();
        }
        textureGpuBytes = 0L;
        for (Holder survivor : TEXTURES.values()) {
            if (survivor.owner instanceof OuterFileTexture outer) {
                textureGpuBytes += outer.getGpuBytes();
            }
        }
        if (count > 0) {
            ysmu.LOG.info("YSM client released {} model texture(s) for a delayed free", count);
        }
    }

    /** Drop this target's holder. A later registration of the same id owns a separate texture. */
    public static void releaseTexture(ResourceLocation id) {
        if (ClientModelManager.isDefaultModelId(id)) return;
        Holder holder = TEXTURES.get(id);
        if (holder != null) release(id, holder);
    }

    private static boolean release(ResourceLocation id, Holder holderEntry) {
        if (!TEXTURES.remove(id, holderEntry)) return false;
        TEXTURE_LAST_USED.remove(id);
        // Before the release starts, and for every entry including an already-replaced one: this drops the
        // texture's VRAM contribution and its ownership marker, and the marker is what stops the platform's
        // old-entry lookup from re-uploading a texture that is on its way out (see
        // OuterFileTexture#forgetGpuAccounting).
        forgetGpuAccounting(holderEntry.owner);
        if (holderEntry.holder == null) {
            // Already replaced before this release: its registration has no strong holder left, so the reachability
            // trigger will start its delayed release on the next collection. An explicit release here would name
            // an id that now belongs to the newer registration - the identity-checked Host#release declines it, so
            // it would only add a no-op slot.
            return false;
        }
        holderEntry.holder = null;
        CustomTextureManager.release(holderEntry.owner);
        return true;
    }

    /**
     * The render-thread step of the mechanism: drains cleanup events, performs due releases, and enforces the VRAM
     * budget.
     *
     * <p>
     * The budget check is the port's addition to this hook. The reference enforces it right after each upload
     * (reference {@code ClientModelManager.enforceVramBudget}, called from {@code OuterFileTexture.upload},
     * reference {@code :135}) and that call is kept here too; the tick check covers the one gap the eager port has -
     * this port's upload happens inside the platform registration, before {@link #register} has put the new entry in
     * {@link #TEXTURES}, so a sweep fired from the upload cannot see (and therefore cannot free) the texture that
     * just pushed the footprint over the budget. One tick later it can. When the footprint is under budget - the
     * normal case - this is a single comparison.
     */
    public static void tick() {
        CustomTextureManager.tick();
        enforceVramBudget();
    }

    /**
     * Records that {@code id} was bound just now.
     *
     * <p>
     * This is the port's placement of the reference's {@code touchTextureUsed} (reference
     * {@code ClientModelManager.java:1906-1908}). The reference calls it from {@code OuterFileTexture.upload},
     * because its upload is deferred to the first bind; this port's upload is eager (it happens while the model is
     * published), so a timestamp written there would mean "registered", not "used", and every freshly synced model
     * would be protected from eviction for {@link #TEXTURE_PROTECT_MS} before it was ever drawn. {@link
     * OuterFileTexture#getGlTextureId()} is the same "this texture is in use" signal and is reached from every bind
     * on 1.7.10, including the per-bone TextureManager bypass in {@code IGeoRenderer}.
     *
     * <p>
     * No-op while {@link Config#TEXTURE_VRAM_BUDGET_MB} is 0, so the documented "off" value costs nothing and
     * changes no behaviour - not even a map write.
     */
    public static void touch(@Nullable ResourceLocation id) {
        if (id == null || Config.TEXTURE_VRAM_BUDGET_MB <= 0) {
            return;
        }
        TEXTURE_LAST_USED.put(id, System.currentTimeMillis());
    }

    /**
     * Adjusts the running VRAM footprint counter by {@code delta} bytes; called by {@link OuterFileTexture} on
     * upload (positive) and on a GPU free (negative). Same shape and same clamp as the reference's
     * {@code onTextureGpuBytesChanged} (reference {@code ClientModelManager.java:1915-1920}).
     */
    /** Approximate resident VRAM of the textures this registry owns, for diagnostics/tests. */
    public static long residentGpuBytes() {
        return textureGpuBytes;
    }

    public static void onTextureGpuBytesChanged(long delta) {
        textureGpuBytes += delta;
        if (textureGpuBytes < 0L) {
            textureGpuBytes = 0L;
        }
    }

    /**
     * Frees the GPU copy of whole models, least-recently-used first, until the uploaded footprint is back under the
     * budget; see {@link Config#TEXTURE_VRAM_BUDGET_MB}. 0 disables the check entirely.
     *
     * <p>
     * Every step is the reference's {@code enforceVramBudget} (reference {@code ClientModelManager.java:1939-2001})
     * with the reference's thresholds, read line by line:
     * <ul>
     * <li>the budget is {@code MB * 1024 * 1024} and the eviction target is 75% of it - hysteresis, so the next
     * upload does not immediately re-trigger a sweep;</li>
     * <li>a model whose newest bind is within {@link #TEXTURE_PROTECT_MS} is not a candidate; a model never bound
     * ({@code lastUsed == 0}) always is, which is what makes "uploaded but never drawn" collectable;</li>
     * <li>only the <b>GPU copy</b> is freed ({@link OuterFileTexture#freeGlTexture()}). The registration, the
     * platform's map entry and the heap bytes all stay, so the next bind re-uploads directly - the reference's
     * own reason for keeping eviction away from the byte release (reference {@code :1929-1932}).</li>
     * </ul>
     *
     * <p>
     * Deliberately absent: the reference also frees heap bytes here when
     * {@link Config#TEXTURE_RELEASE_BYTES_ON_IDLE} is on. That half is not ported - see the class javadoc and
     * {@code .agent/phase40-eviction-members.md} member 4.
     *
     * <p>
     * One cost this port pays that the reference does not, stated plainly: this port uploads eagerly at publish
     * time, so a texture that was just registered and has not been drawn yet is a candidate (never bound = least
     * recently used). A large library therefore uploads, evicts and - for the models actually drawn - re-uploads
     * once. That is the intended shape of "bound the VRAM peak": the alternative, protecting never-drawn textures,
     * would leave exactly the library's bulk in VRAM and make the budget unreachable. The second upload is a plain
     * {@code TextureUtil} upload from the retained image, not a decode or a decrypt.
     */
    public static void enforceVramBudget() {
        enforceVramBudget(System.currentTimeMillis());
    }

    /**
     * {@link #enforceVramBudget()} with the clock handed in, so a unit test can place a bind outside the
     * {@link #TEXTURE_PROTECT_MS} window deterministically instead of sleeping. Production always goes through the
     * no-argument form; the decision logic is unchanged (the clock is only read for the protect-window comparison).
     */
    static void enforceVramBudget(long now) {
        long budget = (long) Config.TEXTURE_VRAM_BUDGET_MB * 1024L * 1024L;
        if (budget <= 0L || textureGpuBytes <= budget) {
            return;
        }
        long target = budget * 3L / 4L; // hysteresis floor (reference :1944)

        // 1. Candidate models: at least one uploaded texture, and not bound within the protect window.
        Map<ResourceLocation, List<ResourceLocation>> texturesByModel = new LinkedHashMap<>();
        for (Map.Entry<ResourceLocation, Holder> entry : TEXTURES.entrySet()) {
            if (!isUploaded(entry.getValue())) {
                continue;
            }
            texturesByModel.computeIfAbsent(ModelIdUtil.getParentModelId(entry.getKey()), key -> new ArrayList<>())
                .add(entry.getKey());
        }
        List<EvictionCandidate> candidates = new ArrayList<>(texturesByModel.size());
        for (Map.Entry<ResourceLocation, List<ResourceLocation>> entry : texturesByModel.entrySet()) {
            long lastUsed = lastUsed(entry.getValue());
            if (lastUsed != 0L && now - lastUsed < TEXTURE_PROTECT_MS) {
                continue; // still in use - protected from thrash (reference :1968-1970)
            }
            candidates.add(new EvictionCandidate(entry.getKey(), lastUsed));
        }
        // 2. Least-recently-used first; never-bound (0) sorts first, which is the reference's own order (:1974-1979).
        candidates.sort((a, b) -> Long.compare(a.lastUsed(), b.lastUsed()));

        for (EvictionCandidate candidate : candidates) {
            if (textureGpuBytes <= target) {
                break;
            }
            long freed = 0L;
            List<ResourceLocation> textureIds = texturesByModel.get(candidate.modelId());
            if (textureIds == null) {
                continue;
            }
            for (ResourceLocation textureId : textureIds) {
                Holder holder = TEXTURES.get(textureId);
                if (holder != null && holder.owner instanceof OuterFileTexture outer && outer.isUploaded()) {
                    freed += outer.getGpuBytes();
                    outer.freeGlTexture();
                }
            }
            if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_PARSE) {
                ysmu.LOG.info(
                    "[YSMU-TEX] VRAM budget: evicted GPU textures for {} ({} MB, last used {} ms ago); now {} MB / {} MB budget",
                    candidate.modelId(),
                    freed / 1048576L,
                    now - candidate.lastUsed(),
                    textureGpuBytes / 1048576L,
                    Config.TEXTURE_VRAM_BUDGET_MB);
            }
        }
    }

    /** Whether {@code holder}'s texture currently has a GPU copy. */
    private static boolean isUploaded(@Nullable Holder holder) {
        return holder != null && holder.owner instanceof OuterFileTexture outer && outer.isUploaded();
    }

    /** The newest bind time among {@code textureIds}; 0 when none of them was ever bound. */
    private static long lastUsed(List<ResourceLocation> textureIds) {
        long newest = 0L;
        for (ResourceLocation textureId : textureIds) {
            Long used = TEXTURE_LAST_USED.get(textureId);
            if (used != null && used > newest) {
                newest = used;
            }
        }
        return newest;
    }

    /**
     * Drops {@code texture}'s contribution to the budget counter, for a texture {@link #register} replaced. The GL
     * name it still holds is deleted by the platform re-registration that follows, so only the accounting moves here.
     */
    private static void forgetGpuAccounting(AbstractTexture texture) {
        if (texture instanceof OuterFileTexture outer) {
            outer.forgetGpuAccounting();
        }
    }

    /** Live registrations; diagnostics and tests only. */
    public static int size() {
        return TEXTURES.size();
    }

    /**
     * Whether {@code id} currently has a live registration here; tests only, so a pinned id can be told from a
     * released one ({@link #clear()}) without reaching into {@link #TEXTURES}.
     */
    static boolean isRegistered(@Nullable ResourceLocation id) {
        return id != null && TEXTURES.containsKey(id);
    }

    /** A texture and the holder keeping its registration alive. */
    private static final class Holder {

        private final AbstractTexture owner;
        /** Dropped by {@link #clear} and by a replacement; never read after being dropped. */
        private TextureHolder holder;

        private Holder(AbstractTexture owner, TextureHolder holder) {
            this.owner = owner;
            this.holder = holder;
        }
    }

    /** One model's eviction ordering key: the newest bind time among its uploaded textures (0 = never bound). */
    private record EvictionCandidate(ResourceLocation modelId, long lastUsed) {}
}
