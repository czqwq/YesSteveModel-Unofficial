package com.fox.ysmu.data.selection;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientProxy;
import com.fox.ysmu.client.ClientSelectionAccess;
import com.fox.ysmu.client.animation.controller.OpenYsmPlayerControllerRuntime;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.client.model.CustomPlayerModel;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.client.roaming.ClientRoamingKeys;
import com.fox.ysmu.client.roaming.ClientRoamingStore;
import com.fox.ysmu.client.roaming.ClientRoamingSync;
import com.fox.ysmu.data.selection.PlayerPreferenceSession.Scope;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.catalog.PublishedModelId;
import com.fox.ysmu.model.storage.PlayerPreferences;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.PlayerBinding;
import com.fox.ysmu.network.message.SetModelAndTexture;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.manager.AnimationData.PlayerSession;
import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;

/**
 * One client connection owns selection intents and local preference producers.
 *
 * Upstream model/selection/ClientSelectionOwner.java:28-58,150-191,413-499,635-735 (81509d78).
 * Minecraft 1.7.10 has EEPs and a separate build queue; the owner commits the EEP selection in its
 * tick window while the renderer keeps its existing applied target until the new target is ready.
 * Database completions are polled here and never mutate the currently connected player from an I/O thread.
 */
public final class ClientSelectionOwner {

    private static final ClientSelectionOwner INSTANCE = new ClientSelectionOwner();
    private static final long WAIT_MILLIS = 30_000L;
    private final SwitchCooldown cooldown = new SwitchCooldown();
    private final PlayerPreferenceSession roaming = new PlayerPreferenceSession();
    private final Set<String> favourites = new HashSet<>();
    private final Set<String> favouriteEdits = new HashSet<>();
    private Object connection;
    private UUID account;
    private EntityPlayer player;
    private long nextIntent;
    private long playerInstance;
    private long lastSentActiveIntent;
    private long authorityIntentFloor;
    private boolean authorityResetAfterIntent;
    private Intent pending;
    private boolean installWaiting;
    private long installationStarted;
    private ResourceLocation currentModel;
    private ResourceLocation currentTexture;
    private String currentIdentity;
    private CompletableFuture<Set<String>> favouritesRead;
    private CompletableFuture<PlayerPreferences.LocalSelection> selectionRead;
    private PlayerPreferences.LocalSelection rememberedLocal;
    private CompletableFuture<Map<String, Double>> initialRead;
    private boolean initialPersistable;
    private boolean userSelected;
    private boolean restoringLocal;

    private static final class Intent {

        long id;
        final long started;
        final ResourceLocation model;
        ResourceLocation texture;
        final SwitchCooldown.Base cooldown;
        final boolean restore;
        final boolean writeTexture;
        Set<String> layout;
        CompletableFuture<Map<String, Double>> values;
        CompletableFuture<String> rememberedTexture;
        String identity;
        boolean rememberedTextureRequested;
        boolean clear;
        boolean replacement;
        boolean timeoutReported;
        boolean denied;
        // ClientSelectionOwner.java:390-418. Non-null only for a server-directed selection.
        String directive;
        ResetSource reset;

        Intent(long id, ResourceLocation model, ResourceLocation texture, SwitchCooldown.Base cooldown, boolean restore,
            boolean writeTexture) {
            this.id = id;
            this.model = model;
            this.texture = texture;
            this.cooldown = cooldown;
            this.restore = restore;
            this.writeTexture = writeTexture;
            started = System.currentTimeMillis();
        }
    }

    private ClientSelectionOwner() {}

    public static ClientSelectionOwner get() {
        return INSTANCE;
    }

    public static boolean isLocal() {
        return ServerSwitchState.explicitLocal() || !ServerSwitchState.isRemoteChannelPresent();
    }

    // ClientSelectionOwner.java:285-304,602-628. Check both the installed animation generation
    // and the preference producer. The wheel can stay open across asynchronous catalog changes.
    public record ResetSource(EntityPlayer player, Scope operation, PlayerSession session, ResourceLocation model,
        ResourceLocation texture) {}

    public ResetSource resetSource() {
        Minecraft mc = Minecraft.getMinecraft();
        if (player == null || player != mc.thePlayer
            || connection != mc.getNetHandler()
            || currentModel == null
            || currentTexture == null
            || roaming.scope() == null) return null;
        var info = ExtendedModelInfo.get(player);
        var main = ModelIdUtil.getMainId(currentModel);
        var applied = AppliedModelRegistry.applied(player);
        var renderer = ClientProxy.getInstance();
        if (info == null || applied == null
            || renderer == null
            || !main.equals(applied.mainModelId())
            || !matchesInstalledTexture(currentModel, currentTexture, applied.textureId())
            || !currentModel.equals(info.getModelId())
            || !currentTexture.equals(info.getSelectTexture())
            || !Objects.equals(currentIdentity, ModelIdentities.identity(currentModel))) return null;
        var session = renderer.installedSession(player, main);
        return session == null ? null : new ResetSource(player, roaming.scope(), session, currentModel, currentTexture);
    }

    static boolean matchesReset(ResetSource source, ResetSource current) {
        return source != null && current != null
            && source.player == current.player
            && source.operation == current.operation
            && source.session == current.session
            && source.model.equals(current.model)
            && source.texture.equals(current.texture)
            && source.session.resetRequested();
    }

    public boolean resetRequested(ResetSource source) {
        return source != null && source.session.resetRequested() && matchesReset(source, resetSource());
    }

    public boolean confirmReset(ResetSource source) {
        if (pending != null || installWaiting
            || !resetRequested(source)
            || !permitsSelection(currentModel)
            || !ClientModelManager.hasModelContent(currentModel)
            || !hasTexture(currentModel, currentTexture)) {
            return false;
        }
        long id = allocateIntent();
        if (id == 0L) return false;
        userSelected = true;
        selectionRead = null;
        pending = new Intent(id, currentModel, currentTexture, cooldownFor(currentModel), false, true);
        pending.reset = source;
        pending.identity = currentIdentity;
        prepare(pending);
        return true;
    }

    private void restartAnimation(ResourceLocation model) {
        UUID id = player.getUniqueID();
        ClientProxy.getInstance()
            .retirePlayerAnimation(player, model);
        OpenYsmPlayerControllerRuntime.clearPlayer(id);
        MolangPhysicsRuntime.clearPlayer(id);
        PackUserFunctions.retirePlayer(id.toString(), ModelIdUtil.getMainId(model));
    }

    // Upstream ClientSelectionOwner.java:242-245,443-460. A failed or timed-out installation must
    // release texture navigation. YSMU publishes geometry and then its animation store on the client tick.
    private void beginInstallation() {
        installWaiting = currentModel != null && currentIdentity != null;
        installationStarted = System.currentTimeMillis();
    }

    private void pollInstallation() {
        if (installWaiting
            && (currentModel == null || ClientModelManager.isModelReady(ModelIdUtil.getMainId(currentModel))
                || ClientModelManager.isGeometryFailed(currentModel)
                || System.currentTimeMillis() - installationStarted >= WAIT_MILLIS))
            installWaiting = false;
    }

    public boolean isWaitingForSelectionOrInstall() {
        return pending != null || installWaiting;
    }

    // ClientSelectionOwner.java:235-239,346,641 and MinecraftSelectionHost.java:97-116.
    // The intrinsic target has no switch gate or cooldown. Other members must still belong to this player.
    private static boolean permitsSelection(ResourceLocation model) {
        return ExtendedModelInfo.intrinsicDefaultModelId()
            .equals(model)
            || !ServerSwitchState.isIntrinsicDefaultOnly() && (isLocal() || ServerSwitchState.canSwitchModel())
                && !ClientSelectionAccess.needsAuth(model);
    }

    static boolean hasTexture(ResourceLocation model, ResourceLocation texture) {
        return ModelIdUtil.getSubModelId(model, "")
            .equals(texture)
            || ClientModelManager.MODELS.getOrDefault(model, Collections.emptyList())
                .contains(texture);
    }

    /** The 1.7 registry stores the resolved texture, while a recovered selection can carry an empty override. */
    static boolean matchesInstalledTexture(ResourceLocation model, ResourceLocation requested,
        ResourceLocation applied) {
        return requested.equals(applied) || ModelIdUtil.getSubModelId(model, "")
            .equals(requested) && applied != null
            && applied.equals(resolveStoredTexture(model, "", false));
    }

    private SwitchCooldown.Base cooldownFor(ResourceLocation model) {
        return ExtendedModelInfo.intrinsicDefaultModelId()
            .equals(model) ? null : cooldown.request(System.currentTimeMillis());
    }

    public boolean select(ResourceLocation model, ResourceLocation texture) {
        return beginSelection(model, texture, false);
    }

    /** A card's remembered texture can turn the request into a delta (ClientSelectionOwner.java:316-355). */
    public boolean selectCard(ResourceLocation model, ResourceLocation fallbackTexture) {
        return beginSelection(model, fallbackTexture, true);
    }

    private boolean beginSelection(ResourceLocation model, ResourceLocation texture, boolean card) {
        if (!bind() || model == null
            || texture == null
            || !permitsSelection(model)
            || !isLocal() && playerInstance <= 0L) {
            return false;
        }
        if (pending != null && pending.reset == null
            && !pending.clear
            && pending.directive == null
            && !pending.restore
            && pending.rememberedTextureRequested == card
            && pending.model.equals(model)
            && pending.texture.equals(texture)) {
            return true;
        }
        long committedIntent = intentId();
        var scope = roaming.scope();
        boolean delta = sameMember(scope, currentModel, model, ModelIdentities.identity(model))
            && !texture.equals(currentTexture)
            && scope.intentId() == committedIntent;
        long selectionIntent = card ? 0L : delta ? committedIntent : allocateIntent();
        if (!card && selectionIntent == 0L) {
            ysmu.LOG.warn("YSM selection intent identifiers exhausted; refusing another local selection");
            return false;
        }
        userSelected = true;
        selectionRead = null;
        pending = new Intent(selectionIntent, model, texture, cooldownFor(model), false, !card);
        pending.rememberedTextureRequested = card;
        prepare(pending);
        return true;
    }

    public boolean isStarred(ResourceLocation model) {
        tick();
        if (model == null) {
            return false;
        }
        String identity = ModelIdentities.identity(model);
        return identity != null && favourites.contains(identity);
    }

    public void toggleStar(ResourceLocation model) {
        tick();
        if (account == null || model == null) {
            return;
        }
        String identity = ModelIdentities.identity(model);
        if (identity == null) {
            return;
        }
        boolean selected = !favourites.remove(identity);
        if (selected) {
            favourites.add(identity);
        }
        favouriteEdits.add(identity);
        PlayerPreferenceSession.observe(
            PlayerPreferences.get()
                .writeFavourite(account, identity, selected));
    }

    /** ClientSelectionOwner.java:369-382,755-780. Bind without advancing a pending selection or its read. */
    public void clear(PublishedModelId selected) {
        if (!bind()) return;
        // The 1.7 EEP stores the default selection as an ordinary ResourceLocation. Use the same preference
        // key as its installed producer, and never infer an identity from the path or its 32-bit wire key.
        String identity = selected.isIntrinsicDefault()
            ? ModelIdentities.identity(ExtendedModelInfo.intrinsicDefaultModelId())
            : selected.toString();
        if (identity == null) return;
        if (!identity.equals(currentIdentity)) {
            clearStored(identity);
            return;
        }
        if (currentModel == null || currentTexture == null
            || !permitsSelection(currentModel)
            || !ClientModelManager.hasModelContent(currentModel)) return;
        long id = allocateIntent();
        if (id == 0L) return;
        pending = new Intent(id, currentModel, currentTexture, cooldownFor(currentModel), false, false);
        pending.identity = identity;
        pending.clear = true;
        prepare(pending);
    }

    private void clearStored(String identity) {
        Object authority = connection;
        UUID owner = account;
        // PlayerPreferenceSession.java:224-233. Persistence cannot retroactively change the committed producer.
        PlayerPreferences.get()
            .writeRoaming(owner, identity, Map.of())
            .whenComplete((ignored, failure) -> {
                if (failure != null) ysmu.LOG.warn("Failed to clear local YSM roaming preferences", failure);
                DeferredWork.client(() -> {
                    Minecraft mc = Minecraft.getMinecraft();
                    if (mc == null || mc.getNetHandler() != authority
                        || mc.thePlayer == null
                        || !owner.equals(mc.thePlayer.getUniqueID())) return;
                    mc.thePlayer.addChatMessage(
                        new ChatComponentTranslation(
                            failure == null ? "message.yes_steve_model.preferences.clear.saved"
                                : "message.yes_steve_model.preferences.clear.failed"));
                });
            });
    }

    private boolean bind() {
        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayer local = mc == null ? null : mc.thePlayer;
        Object authority = mc == null ? null : mc.getNetHandler();
        UUID uuid = local == null ? null : local.getUniqueID();
        if (local == null || authority == null) {
            retire();
            return false;
        }
        if (connection != authority || !Objects.equals(account, uuid)) {
            retire();
            connection = authority;
            account = uuid;
            favouritesRead = PlayerPreferences.get()
                .readFavourites(uuid);
            if (isLocal()) {
                ClientModelManager.activateLocalCatalog();
                selectionRead = PlayerPreferences.get()
                    .readSelection(uuid);
            }
        }
        long instance = isLocal() ? 0L : PlayerBinding.current(authority);
        if (player != null && player != local
            && isLocal()
            && playerInstance == instance
            && currentModel != null
            && currentTexture != null
            && roaming.scope() != null) {
            // ClientSelectionOwner.java:435-445,760-766. LOCAL has no server-directed player binding.
            // Reapply the same committed operation when vanilla replaces the client player.
            var info = ExtendedModelInfo.get(local);
            if (info == null) return false;
            if (pending != null && (pending.clear || pending.reset != null)) pending = null;
            info.setModelAndTexture(currentModel, currentTexture);
            info.setSelectionIntent(
                roaming.scope()
                    .intentId());
            player = local;
            ClientRoamingSync.reseedFromStore(local);
            if (!installWaiting) beginInstallation();
            return true;
        }
        if (player != local || playerInstance != instance) {
            // ClientSelectionOwner.java:760-775. The connection counter survives respawn. The old
            // producer and any pending selection belong to the previous vanilla player binding.
            if (!isLocal() || pending != null && pending.clear) pending = null;
            playerInstance = instance;
            lastSentActiveIntent = 0L;
            player = local;
            roaming.retire();
            currentModel = null;
            currentIdentity = null;
            initialRead = null;
            cooldown.reset();
        }
        return true;
    }

    /** Called from the existing client roaming tick, also while no GUI is open. */
    public void tick() {
        PendingRemoteReplay.tick();
        if (!bind()) return;
        EntityPlayer local = player;
        adoptFavourites();
        adoptLocalSelection();
        ExtendedModelInfo info = ExtendedModelInfo.get(local);
        if (info == null) {
            return;
        }
        if (pending != null && pending.directive != null) {
            progress(pending);
            return;
        }
        ResourceLocation selected = info.getModelId();
        String identity = selected == null ? null : ModelIdentities.identity(selected);
        if (!Objects.equals(selected, currentModel) || !Objects.equals(identity, currentIdentity)) {
            roaming.retire();
            currentModel = selected;
            currentTexture = info.getSelectTexture();
            currentIdentity = identity;
            beginInstallation();
            initialRead = null;
            initialPersistable = true;
        }
        // Texture-only selections retain their producer id, but the current target still advances independently.
        // Upstream ClientSelectionOwner.java:313-317, 535-560 keeps that same current target while a texture delta is
        // prepared; the client must not let an older NBT snapshot roll its texture back.
        currentTexture = info.getSelectTexture();
        if (initialRead == null && roaming.scope() == null && selected != null && identity != null) {
            var fields = selectionFields(selected);
            if (fields != null) initialRead = PlayerPreferences.get()
                .restoreRoaming(account, identity, fields);
        }
        adoptInitial();
        if (pending != null) {
            progress(pending);
        }
        pollInstallation();
    }

    private void adoptFavourites() {
        if (favouritesRead == null || !favouritesRead.isDone()) {
            return;
        }
        try {
            Set<String> loaded = favouritesRead.join();
            for (String identity : loaded) {
                if (!favouriteEdits.contains(identity)) {
                    favourites.add(identity);
                }
            }
        } catch (RuntimeException failure) {
            ysmu.LOG.warn("Failed to restore local YSM favourites", failure);
        }
        favouritesRead = null;
    }

    /** ClientSelectionOwner.java:459-485,660-664. Re-evaluate the in-memory choice on catalog publication. */
    public void catalogReplaced() {
        if (connection == null || !isLocal() || pending != null && !pending.restore) return;
        pending = null;
        userSelected = false;
        if (rememberedLocal != null) selectionRead = CompletableFuture.completedFuture(rememberedLocal);
        else if (selectionRead == null) selectionRead = PlayerPreferences.get()
            .readSelection(account);
    }

    private void adoptLocalSelection() {
        if (selectionRead == null || !selectionRead.isDone()
            || userSelected
            || !isLocal()
            || pending != null && !pending.restore) {
            return;
        }
        PlayerPreferences.LocalSelection remembered;
        try {
            remembered = selectionRead.join();
        } catch (RuntimeException failure) {
            ysmu.LOG.warn("Failed to restore the local YSM selection", failure);
            selectionRead = null;
            return;
        }
        if (remembered == null) {
            selectionRead = null;
            return;
        }
        rememberedLocal = remembered;
        // ClientSelectionOwner.java:466-513. The disk catalog is already published while individual
        // payloads are still registering. A moved identity must win over an early occupant of its old address.
        ResourceLocation model = "default".equals(remembered.identity()) ? ExtendedModelInfo.intrinsicDefaultModelId()
            : ModelIdentities.resolve(remembered.identity());
        boolean replacement = false;
        if (model == null) {
            if (ServerModelManager.isStartupReloading()) return;
            var catalog = ServerModelManager.selectors();
            model = catalog.resolveModel("id:" + remembered.identity());
            if (model != null && !ClientSelectionAccess.needsAuth(model)) return;
            String saved = remembered.location();
            if (model == null && saved != null && !saved.isEmpty()) {
                try {
                    var exact = catalog.resolveModel(
                        CatalogLocation.parse(saved)
                            .value());
                    if (exact != null) {
                        if (!ClientSelectionAccess.needsAuth(exact) && !exact.equals(ModelIdentities.atLocation(saved)))
                            return;
                        model = exact;
                        replacement = true;
                    }
                } catch (IllegalArgumentException invalid) {
                    // Legacy 1.7 preferences may contain an internal resource id instead of an address.
                }
            }
        }
        if (model == null && !ServerModelManager.confirmsAbsence()) return;
        if (model != null && ClientSelectionAccess.needsAuth(model)) model = null;
        if (model != null && !ClientModelManager.hasModelContent(model)) return;
        var texture = model == null ? null : resolveStoredTexture(model, remembered.texture(), replacement);
        if (texture == null) {
            // RESTORE_UNAVAILABLE displays the intrinsic target but keeps the saved selection for future catalogs.
            model = ExtendedModelInfo.intrinsicDefaultModelId();
            replacement = false;
            texture = resolveStoredTexture(model, "", false);
            if (texture == null) return;
        }
        selectionRead = null;
        restoringLocal = true;
        long intent = allocateIntent();
        if (intent == 0L) {
            selectionRead = null;
            ysmu.LOG.warn("YSM selection intent identifiers exhausted; cannot restore the local selection");
            return;
        }
        pending = new Intent(intent, model, texture, cooldownFor(model), true, false);
        pending.replacement = replacement;
        prepare(pending);
    }

    // SelectionTarget.java:18-27. Only a replacement may discard a missing explicit override.
    static ResourceLocation resolveStoredTexture(ResourceLocation model, String saved, boolean replacement) {
        var textures = ClientModelManager.MODELS.get(model);
        if (textures == null || textures.isEmpty()) return null;
        if (saved != null && !saved.isEmpty()) {
            String name = saved;
            if (saved.startsWith(ysmu.MODID + ":")) {
                // Older 1.7 preferences stored a full texture id under the previous encoded model path.
                int slash = saved.indexOf('/');
                if (slash < 0) return null;
                name = saved.substring(slash + 1);
            }
            var texture = ModelIdUtil.getSubModelId(model, name);
            if (textures.contains(texture)) return texture;
            if (!replacement) return null;
        }
        return CustomPlayerModel
            .resolveTexture(model, textures, null, ClientModelManager.DECLARED_DEFAULT_TEXTURES.get(model));
    }

    static PlayerPreferences.LocalSelection localSelection(ResourceLocation model, String identity,
        ResourceLocation texture) {
        if (ExtendedModelInfo.intrinsicDefaultModelId()
            .equals(model)) {
            return new PlayerPreferences.LocalSelection("default", "", "", "");
        }
        var location = ModelIdentities.location(model);
        return new PlayerPreferences.LocalSelection(
            identity,
            model.toString(),
            textureName(model, texture),
            location == null ? "" : location.value());
    }

    private static String textureName(ResourceLocation model, ResourceLocation texture) {
        String path = texture.getResourcePath();
        String prefix = model.getResourcePath() + "/";
        return path.startsWith(prefix) ? path.substring(prefix.length()) : path;
    }

    // ClientModelService.java:264-283 completes default initialization before publishing the service.
    // The 1.7 client loads it asynchronously. Wait for its MAIN declaration before opening a preference
    // scope, but allow own fields if the load failed. Geometry publication is independent of this layout.
    @Nullable
    static Set<String> selectionFields(ResourceLocation model) {
        if (!ClientRoamingKeys.isKnown(model)) return null;
        if (ClientModelManager.isFallbackInitializing()
            && ModelIdentities.identity(ExtendedModelInfo.intrinsicDefaultModelId()) == null) return null;
        return ModelIdentities.allowedFields(model);
    }

    private void prepare(Intent intent) {
        if (!ClientModelManager.hasModelContent(intent.model)) return;
        String identity = ModelIdentities.identity(intent.model);
        // Upstream ClientSelectionOwner.advance waits for model fields before opening a preference scope
        // (ClientSelectionOwner.java:489-490). Do not query storage or later select a roaming scope until the
        // decoded payload has supplied its stable identity.
        if (identity == null) {
            return;
        }
        if (intent.directive != null && !intent.directive.isEmpty()
            && !"default".equals(intent.directive)
            && !intent.directive.equals(identity)) return;
        // ClientSelectionOwner.java:534-546 retries a missing layout without committing an empty dictionary.
        var fields = selectionFields(intent.model);
        if (fields == null) return;
        if ((intent.clear || intent.reset != null) && !identity.equals(intent.identity)) {
            pending = null;
            return;
        }
        intent.identity = identity;
        intent.layout = fields;
        prepareRoamingRead(intent);
        if (intent.rememberedTextureRequested) {
            intent.rememberedTexture = PlayerPreferences.get()
                .readTexture(account, intent.identity);
        }
    }

    // ClientSelectionOwner.java:358-366. On 1.7 two catalog paths can resolve to the same stable identity.
    // Only the current member can reuse the committed texture operation.
    static boolean sameMember(@Nullable Scope scope, ResourceLocation current, ResourceLocation target,
        String identity) {
        return target.equals(current) && scope != null
            && scope.identity()
                .equals(identity);
    }

    // ClientSelectionOwner.java:563-577. A live scope owns the identity across catalog aliases.
    static boolean needsRoamingRead(@Nullable Scope scope, String identity, boolean clear) {
        return !clear && (scope == null || !scope.identity()
            .equals(identity));
    }

    private boolean prepareRoamingRead(Intent intent) {
        if (!needsRoamingRead(roaming.scope(), intent.identity, intent.clear)) return true;
        if (intent.values == null) intent.values = PlayerPreferences.get()
            .restoreRoaming(account, intent.identity, intent.layout);
        return intent.values.isDone();
    }

    record RoamingBaseline(Map<String, Double> values, boolean persistable) {}

    // ClientSelectionOwner.java:617-627 and NamedRoamingSnapshot.java:32-49. Read memory at commit,
    // after observing the outgoing model, even if an earlier database lookup has already completed.
    static RoamingBaseline baseline(PlayerPreferenceSession session, String identity, Set<String> layout, boolean clear,
        @Nullable CompletableFuture<Map<String, Double>> query) {
        if (clear) return new RoamingBaseline(clearedBaseline(layout), true);
        var scope = session.scope();
        if (needsRoamingRead(scope, identity, false)) {
            Objects.requireNonNull(query, "Missing roaming read");
            try {
                return new RoamingBaseline(query.join(), true);
            } catch (RuntimeException failure) {
                ysmu.LOG.warn("Failed to restore YSM roaming for {}; using temporary zero values", identity, failure);
                return new RoamingBaseline(Collections.emptyMap(), false);
            }
        }
        var memory = session.snapshot(scope);
        if (!layout.containsAll(memory.keySet())) {
            var retained = new LinkedHashMap<>(memory);
            retained.keySet()
                .retainAll(layout);
            memory = Map.copyOf(retained);
        }
        return new RoamingBaseline(memory, session.persistable(scope));
    }

    /** ClientSelectionOwner.java:617-634. The local selection receives the complete layout, not the wire prefix. */
    static Map<String, Double> clearedBaseline(Set<String> fields) {
        Map<String, Double> initial = new LinkedHashMap<>();
        for (String name : fields) initial.put(name, 0.0);
        return initial;
    }

    private void progress(Intent intent) {
        long now = System.currentTimeMillis();
        boolean response = intent.directive != null;
        // ClientSelectionOwner.java:726-743 and MinecraftSelectionHost.java:120-133. A denial
        // invalidates preparation, but a later grant can resume the same directed selection.
        if (response && !ExtendedModelInfo.intrinsicDefaultModelId()
            .equals(intent.model)
            && (ServerSwitchState.isIntrinsicDefaultOnly() || ClientSelectionAccess.needsAuth(intent.model))) {
            if (!intent.denied) {
                intent.denied = true;
                intent.identity = null;
                intent.layout = null;
                intent.values = null;
                var info = ExtendedModelInfo.get(player);
                if (info != null) {
                    var fallback = ExtendedModelInfo.intrinsicDefaultModelId();
                    info.setModelAndTexture(fallback, ModelIdUtil.getSubModelId(fallback, ""));
                    info.stopAnimation();
                    AppliedModelRegistry.forget(player.getEntityId());
                }
                ysmu.LOG.warn("YSM publication currently denies use of assigned model {}", intent.model);
            }
            return;
        }
        intent.denied = false;
        if (!intent.timeoutReported && now - intent.started >= WAIT_MILLIS) {
            ysmu.LOG.warn("YSM model selection timed out: {}", intent.model);
            intent.timeoutReported = true;
            // ClientSelectionOwner.java:514-531. Authority remains valid when preparation is slow.
            if (!response) {
                pending = null;
                restoringLocal = false;
                return;
            }
        }
        if (!response && !permitsSelection(intent.model) || intent.restore && !isLocal()) {
            pending = null;
            if (intent.restore && isLocal()) catalogReplaced();
            return;
        }
        if (intent.layout == null) {
            prepare(intent);
            return;
        }
        if (!Objects.equals(intent.identity, ModelIdentities.identity(intent.model))) {
            // ClientSelectionOwner.java:746-753. A reused 1.7 path is not a continuation of an
            // already prepared user request. Directives wait only for their exact publication.
            if (!response) {
                pending = null;
                if (intent.restore && isLocal()) catalogReplaced();
                return;
            }
            intent.layout = null;
            intent.values = null;
            return;
        }
        if (!prepareRoamingRead(intent) || intent.rememberedTexture != null && !intent.rememberedTexture.isDone()) {
            return;
        }
        if (intent.cooldown != null && !ClientModelManager.isModelReady(ModelIdUtil.getMainId(intent.model))
            && intent.cooldown.waiting(now, isLocal() || ClientModelManager.isClientOnlyModel(intent.model))) {
            return;
        }
        if (intent.rememberedTexture != null) {
            try {
                String remembered = intent.rememberedTexture.join();
                if (remembered != null) {
                    ResourceLocation texture = resolveStoredTexture(intent.model, remembered, false);
                    if (texture != null) {
                        intent.texture = texture;
                    }
                }
            } catch (RuntimeException failure) {
                ysmu.LOG.warn("Failed to restore a YSM texture preference", failure);
            }
            // ClientSelectionOwner.java:680-706. A stale card default is an empty override.
            if (!hasTexture(intent.model, intent.texture)) intent.texture = ModelIdUtil.getSubModelId(intent.model, "");
        }
        ExtendedModelInfo info = ExtendedModelInfo.get(player);
        // ClientSelectionOwner.java:534-543. A directive's dictionary is for the model even if the
        // local textures have not caught up with the override accepted by the server.
        if (info == null || !ClientModelManager.hasModelContent(intent.model)
            || !response && !hasTexture(intent.model, intent.texture)) {
            pending = null;
            return;
        }
        if (intent.clear && (!intent.model.equals(info.getModelId()) || !intent.identity.equals(currentIdentity)
            || !intent.texture.equals(info.getSelectTexture()))) {
            pending = null;
            return;
        }
        if (intent.reset != null && !resetRequested(intent.reset)) {
            pending = null;
            return;
        }
        ResourceLocation previous = info.getModelId();
        var scope = roaming.scope();
        boolean sameCatalogMember = intent.model.equals(previous)
            && sameMember(scope, currentModel, intent.model, intent.identity);
        if (intent.rememberedTextureRequested) {
            long committed = info.getSelectionIntent();
            intent.id = sameCatalogMember && !intent.texture.equals(currentTexture)
                && committed > 0L
                && scope.intentId() == committed ? committed : allocateIntent();
            if (intent.id == 0L) {
                ysmu.LOG.warn("YSM selection intent identifiers exhausted; refusing model card");
                pending = null;
                return;
            }
        }
        boolean textureOnly = sameCatalogMember && intent.reset == null
            && !intent.clear
            && !intent.texture.equals(currentTexture)
            && scope.intentId() == intent.id;
        if (!textureOnly && !intent.clear && previous != null && ownsRoaming(player, previous)) {
            observed(previous, ClientRoamingSync.currentSettings(player, previous));
        }
        if (intent.clear) clearStored(intent.identity);
        var initial = textureOnly ? null
            : baseline(roaming, intent.identity, intent.layout, intent.clear, intent.values);
        // EntityModelBinding.java:491-495. A new selection operation cannot reuse the old expression session.
        if (intent.reset != null || intent.clear) restartAnimation(intent.model);
        else if (!sameCatalogMember) MolangPhysicsRuntime.retireScope(player, ModelIdUtil.getMainId(intent.model));
        info.setModelAndTexture(intent.model, intent.texture);
        info.setSelectionIntent(intent.id);
        if (intent.reset != null || !intent.model.equals(previous)) {
            info.stopAnimation();
        }
        if (!textureOnly)
            installInitial(intent.model, intent.identity, intent.id, initial.values(), initial.persistable());
        currentModel = intent.model;
        currentTexture = intent.texture;
        currentIdentity = intent.identity;
        beginInstallation();
        initialRead = null;
        if (intent.cooldown != null) cooldown.admit(now);
        if (!isLocal()) {
            // The startup queue may collapse a pending selection and a same-token texture change into one.
            var settings = textureOnly ? ClientRoamingSync.currentSettings(player, intent.model) : initial.values();
            var projection = ClientRoamingSync.initial(intent.layout, settings);
            String reference = response ? intent.directive
                : intent.model.equals(ExtendedModelInfo.intrinsicDefaultModelId()) ? "default" : intent.identity;
            NetworkHandler.CHANNEL.sendToServer(
                new SetModelAndTexture(
                    intent.model,
                    intent.texture,
                    intent.id,
                    projection,
                    new SetModelAndTexture.Request(reference, playerInstance, response)));
            if (!response && !textureOnly) lastSentActiveIntent = intent.id;
            if (!textureOnly)
                ClientRoamingSync.selectionCommitted(player.worldObj, intent.model, intent.id, projection);
        } else if ((!intent.restore || intent.replacement) && !intent.clear) {
            rememberedLocal = localSelection(intent.model, intent.identity, intent.texture);
            PlayerPreferenceSession.observeWrite(
                () -> PlayerPreferences.get()
                    .writeSelection(account, rememberedLocal));
        }
        if (intent.writeTexture && !ExtendedModelInfo.intrinsicDefaultModelId()
            .equals(intent.model) && !textureName(intent.model, intent.texture).isEmpty()) {
            PlayerPreferenceSession.observeWrite(
                () -> PlayerPreferences.get()
                    .writeTexture(account, intent.identity, textureName(intent.model, intent.texture)));
        }
        pending = null;
        restoringLocal = false;
    }

    private void adoptInitial() {
        if (initialRead == null || !initialRead.isDone() || currentModel == null || currentIdentity == null) {
            return;
        }
        Map<String, Double> values;
        try {
            values = initialRead.join();
        } catch (RuntimeException failure) {
            ysmu.LOG.warn("Failed to restore local YSM roaming", failure);
            values = Collections.emptyMap();
            initialPersistable = false;
        }
        long intent = intentId();
        if (intent <= 0L) {
            intent = allocateIntent();
        }
        if (intent == 0L) {
            initialRead = null;
            ysmu.LOG.warn("YSM selection intent identifiers exhausted; cannot restore local roaming");
            return;
        }
        installInitial(currentModel, currentIdentity, intent, values, initialPersistable);
        initialRead = null;
    }

    private long allocateIntent() {
        if (nextIntent == Long.MAX_VALUE) {
            return 0L;
        }
        return ++nextIntent;
    }

    private void installInitial(ResourceLocation model, String identity, long intent, Map<String, Double> suffixValues,
        boolean persistable) {
        var values = ClientRoamingStore.installLocal(account, ClientRoamingKeys.keyFor(model), suffixValues);
        MolangPhysicsRuntime.applyRoaming(player, ModelIdUtil.getMainId(model), values, true);
        roaming.select(account, connection, identity, intent, suffixValues, persistable);
        ClientRoamingSync.forceFull();
    }

    public void observed(ResourceLocation model, Map<String, Double> values) {
        if (Objects.equals(model, currentModel)) {
            var scope = roaming.scope();
            var before = roaming.snapshot(scope);
            roaming.observed(scope, values);
            var current = roaming.snapshot(scope);
            if (current != null && current != before)
                ClientRoamingStore.installLocal(account, ClientRoamingKeys.keyFor(model), current);
        }
    }

    /**
     * During a startup scan the server defers the selection and its baseline until the catalog
     * is published. Only the matching SyncModelInfo commits a positive intent on the server
     * (PlayerStateHandler:137-145).
     * An assignment has no producer until its directed selection commits.
     */
    public boolean roamingReportReady(long intent) {
        return intent > 0L && intent == authorityIntentFloor && !authorityResetAfterIntent;
    }

    public boolean ownsRoaming(EntityPlayer subject, ResourceLocation model) {
        return subject == player && Objects.equals(model, currentModel) && roaming.scope() != null;
    }

    /** ClientSelectionOwner.java:390-418. Compare against requests actually sent by this player instance. */
    public boolean acceptDirective(ResourceLocation model, ResourceLocation texture, String identity, long instance,
        long observedIntent) {
        if (model == null || texture == null
            || isLocal()
            || !bind()
            || !acceptsDirective(instance, playerInstance, observedIntent, lastSentActiveIntent)) return false;
        if (!acceptAuthority(0L, model, texture)) return false;
        var info = ExtendedModelInfo.get(player);
        if (info != null) info.setSelectionIntent(0L);
        if ("default".equals(identity)) AppliedModelRegistry.forget(player.getEntityId());
        nextIntent = Math.max(nextIntent, observedIntent);
        long id = allocateIntent();
        if (id == 0L) return false;
        cooldown.reset();
        pending = new Intent(id, model, texture, null, false, false);
        pending.directive = identity;
        installWaiting = false;
        return true;
    }

    static boolean acceptsDirective(long instance, long currentInstance, long observedIntent, long lastSent) {
        return instance > 0 && instance == currentInstance && observedIntent >= lastSent;
    }

    /** The tracking echo is a receipt for the active 1.7 producer. */
    public boolean acceptAuthority(long observedIntent, ResourceLocation observedModel,
        ResourceLocation observedTexture) {
        if (isLocal()) {
            return false;
        }
        if (observedIntent < 0L) {
            return false;
        }
        long committed = intentId();
        long pendingUserIntent = pending != null && !pending.restore ? pending.id : 0L;
        ExtendedModelInfo currentInfo = player == null ? null : ExtendedModelInfo.get(player);
        if (currentInfo != null && isStaleTextureAuthority(
            observedIntent,
            observedModel,
            observedTexture,
            currentInfo.getSelectionIntent(),
            currentInfo.getModelId(),
            currentInfo.getSelectTexture())) {
            return false;
        }
        if (observedIntent == 0L) {
            // An explicit zero-token server assignment is the port's authority-reset signal
            // (operator/default selection). Unlike an ordinary stale positive token, it must
            // retire the local producer and any in-flight user intent.
            pending = null;
            initialRead = null;
            currentModel = null;
            currentTexture = null;
            currentIdentity = null;
            roaming.retire();
            restoringLocal = false;
            authorityResetAfterIntent |= authorityIntentFloor > 0L;
            return true;
        }
        if (observedIntent < committed || observedIntent < pendingUserIntent
            || observedIntent < authorityIntentFloor
            || authorityResetAfterIntent && observedIntent == authorityIntentFloor) {
            return false;
        }
        if (observedIntent > authorityIntentFloor) {
            authorityIntentFloor = observedIntent;
            authorityResetAfterIntent = false;
        }
        nextIntent = Math.max(nextIntent, observedIntent);
        selectionRead = null;
        userSelected = true;
        if (pending != null && pending.id > 0L
            && pendingIsSuperseded(
                observedIntent,
                observedModel,
                observedTexture,
                pending.id,
                pending.model,
                pending.texture)) {
            pending = null;
            restoringLocal = false;
        }
        return true;
    }

    static boolean pendingIsSuperseded(long observedIntent, ResourceLocation observedModel,
        ResourceLocation observedTexture, long pendingIntent, ResourceLocation pendingModel,
        ResourceLocation pendingTexture) {
        boolean newerTextureForSameProducer = pendingIntent == observedIntent
            && Objects.equals(pendingModel, observedModel)
            && !Objects.equals(pendingTexture, observedTexture);
        return pendingIntent <= observedIntent && !newerTextureForSameProducer;
    }

    static boolean isStaleTextureAuthority(long observedIntent, ResourceLocation observedModel,
        ResourceLocation observedTexture, long currentIntent, ResourceLocation currentModel,
        ResourceLocation currentTexture) {
        return observedIntent > 0L && observedIntent == currentIntent
            && Objects.equals(observedModel, currentModel)
            && !Objects.equals(observedTexture, currentTexture);
    }

    public void clearRoaming(UUID playerId, int modelKey) {
        if (Objects.equals(account, playerId) && currentModel != null
            && ClientRoamingKeys.keyFor(currentModel) == modelKey) {
            roaming.clear(roaming.scope());
        }
    }

    public long intentId() {
        ExtendedModelInfo info = player == null ? null : ExtendedModelInfo.get(player);
        return info == null ? 0L : info.getSelectionIntent();
    }

    private void retire() {
        installWaiting = false;
        connection = null;
        account = null;
        player = null;
        nextIntent = 0L;
        playerInstance = 0L;
        lastSentActiveIntent = 0L;
        authorityIntentFloor = 0L;
        authorityResetAfterIntent = false;
        pending = null;
        initialRead = null;
        selectionRead = null;
        rememberedLocal = null;
        favouritesRead = null;
        currentModel = null;
        currentTexture = null;
        currentIdentity = null;
        favourites.clear();
        favouriteEdits.clear();
        roaming.retire();
        cooldown.reset();
        userSelected = false;
        restoringLocal = false;
    }
}
