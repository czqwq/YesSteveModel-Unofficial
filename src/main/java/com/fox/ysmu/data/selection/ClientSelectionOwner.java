package com.fox.ysmu.data.selection;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.client.roaming.ClientRoamingKeys;
import com.fox.ysmu.client.roaming.ClientRoamingStore;
import com.fox.ysmu.client.roaming.ClientRoamingSync;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.storage.PlayerPreferences;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.SetModelAndTexture;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;
import software.bernie.geckolib3.core.molang.RemoteAnimationVariables;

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
    private long authorityIntentFloor;
    private boolean authorityResetAfterIntent;
    private Intent pending;
    private ResourceLocation currentModel;
    private ResourceLocation currentTexture;
    private String currentIdentity;
    private CompletableFuture<Set<String>> favouritesRead;
    private CompletableFuture<PlayerPreferences.LocalSelection> selectionRead;
    private CompletableFuture<Map<String, Double>> initialRead;
    private boolean initialPersistable;
    private boolean userSelected;
    private boolean restoringLocal;

    private static final class Intent {

        final long id;
        final long started;
        final ResourceLocation model;
        ResourceLocation texture;
        final SwitchCooldown.Base cooldown;
        final boolean restore;
        final boolean writeTexture;
        CompletableFuture<Map<String, Double>> values;
        CompletableFuture<String> rememberedTexture;
        String identity;
        boolean rememberedTextureRequested;
        boolean persistable = true;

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
        return Config.SESSION_MODE == Config.SessionMode.LOCAL || !ServerSwitchState.isRemoteChannelPresent();
    }

    public boolean select(ResourceLocation model, ResourceLocation texture) {
        tick();
        if (player == null || model == null || texture == null || !isLocal() && !Config.CAN_SWITCH_MODEL) {
            return false;
        }
        if (pending != null && pending.model.equals(model) && pending.texture.equals(texture)) {
            return true;
        }
        userSelected = true;
        selectionRead = null;
        long committedIntent = intentId();
        long selectionIntent = pending != null && pending.model.equals(model) ? pending.id
            : model.equals(currentModel) && committedIntent > 0L ? committedIntent : 0L;
        if (selectionIntent == 0L) {
            selectionIntent = allocateIntent();
        }
        if (selectionIntent == 0L) {
            ysmu.LOG.warn("YSM selection intent identifiers exhausted; refusing another local selection");
            return false;
        }
        pending = new Intent(
            selectionIntent,
            model,
            texture,
            cooldown.request(System.currentTimeMillis()),
            false,
            true);
        prepare(pending);
        return true;
    }

    /** A card can restore its remembered texture; explicit texture-page choices use select instead. */
    public boolean selectCard(ResourceLocation model, ResourceLocation fallbackTexture) {
        if (!select(model, fallbackTexture)) {
            return false;
        }
        if (pending != null) {
            pending.rememberedTextureRequested = true;
            String identity = ModelIdentities.identity(model);
            if (identity != null) {
                pending.rememberedTexture = PlayerPreferences.get()
                    .readTexture(account, identity);
            }
        }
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

    /** Called from the existing client roaming tick, also while no GUI is open. */
    public void tick() {
        PendingRemoteReplay.tick();
        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayer local = mc == null ? null : mc.thePlayer;
        Object authority = mc == null ? null : mc.getNetHandler();
        UUID uuid = local == null ? null : local.getUniqueID();
        if (local == null || authority == null) {
            retire();
            return;
        }
        if (connection != authority || !Objects.equals(account, uuid)) {
            retire();
            connection = authority;
            account = uuid;
            favouritesRead = PlayerPreferences.get()
                .readFavourites(uuid);
            if (isLocal()) {
                selectionRead = PlayerPreferences.get()
                    .readSelection(uuid);
            }
        }
        if (player != local) {
            player = local;
            roaming.retire();
            currentModel = null;
            currentIdentity = null;
            initialRead = null;
            cooldown.reset();
        }
        adoptFavourites();
        adoptLocalSelection();
        ExtendedModelInfo info = ExtendedModelInfo.get(local);
        if (info == null) {
            return;
        }
        ResourceLocation selected = info.getModelId();
        String identity = selected == null ? null : ModelIdentities.identity(selected);
        if (!Objects.equals(selected, currentModel) || !Objects.equals(identity, currentIdentity)) {
            roaming.retire();
            currentModel = selected;
            currentTexture = info.getSelectTexture();
            currentIdentity = identity;
            initialRead = null;
            initialPersistable = true;
            // Upstream ClientSelectionOwner.advance waits for model fields before opening a preference scope
            // (ClientSelectionOwner.java:489-490); our content identity is likewise unavailable until its payload
            // is registered, so do not issue a read under a null identity.
            if (selected != null && identity != null && ClientRoamingKeys.isKnown(selected)) {
                initialRead = PlayerPreferences.get()
                    .restoreRoaming(account, identity, ModelIdentities.allowedFields(selected));
            }
        }
        // Texture-only selections retain their producer id, but the current target still advances independently.
        // Upstream ClientSelectionOwner.java:313-317, 535-560 keeps that same current target while a texture delta is
        // prepared; the client must not let an older NBT snapshot roll its texture back.
        currentTexture = info.getSelectTexture();
        if (initialRead == null && roaming.scope() == null
            && selected != null
            && identity != null
            && ClientRoamingKeys.isKnown(selected)) {
            initialRead = PlayerPreferences.get()
                .restoreRoaming(account, identity, ModelIdentities.allowedFields(selected));
        }
        adoptInitial();
        if (pending != null) {
            progress(pending);
        }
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

    private void adoptLocalSelection() {
        if (selectionRead == null || !selectionRead.isDone() || userSelected || !isLocal()) {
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
        ResourceLocation model = ModelIdentities.resolve(remembered.identity());
        if (model == null && remembered.model() != null
            && !remembered.model()
                .isEmpty()) {
            model = new ResourceLocation(remembered.model());
        }
        // The catalog may still be arriving. A failed lookup does not rewrite the remembered address.
        if (model == null || !ClientModelManager.hasModelContent(model)) {
            return;
        }
        selectionRead = null;
        restoringLocal = true;
        long intent = allocateIntent();
        if (intent == 0L) {
            selectionRead = null;
            ysmu.LOG.warn("YSM selection intent identifiers exhausted; cannot restore the local selection");
            return;
        }
        ResourceLocation texture;
        try {
            texture = new ResourceLocation(remembered.texture());
        } catch (RuntimeException invalid) {
            selectionRead = null;
            ysmu.LOG.warn("Ignoring an invalid stored YSM texture preference", invalid);
            return;
        }
        pending = new Intent(intent, model, texture, cooldown.request(System.currentTimeMillis()), true, false);
        prepare(pending);
    }

    private void prepare(Intent intent) {
        if (!ClientModelManager.hasModelContent(intent.model) || !ClientRoamingKeys.isKnown(intent.model)) {
            return;
        }
        String identity = ModelIdentities.identity(intent.model);
        // Upstream ClientSelectionOwner.advance waits for model fields before opening a preference scope
        // (ClientSelectionOwner.java:489-490). Do not query storage or later select a roaming scope until the
        // decoded payload has supplied its stable identity.
        if (identity == null) {
            return;
        }
        intent.identity = identity;
        intent.values = PlayerPreferences.get()
            .restoreRoaming(account, intent.identity, ModelIdentities.allowedFields(intent.model));
        if (intent.rememberedTextureRequested) {
            intent.rememberedTexture = PlayerPreferences.get()
                .readTexture(account, intent.identity);
        }
    }

    private void progress(Intent intent) {
        long now = System.currentTimeMillis();
        if (now - intent.started >= WAIT_MILLIS) {
            ysmu.LOG.warn("YSM model selection timed out: {}", intent.model);
            pending = null;
            restoringLocal = false;
            return;
        }
        if (!isLocal() && !Config.CAN_SWITCH_MODEL) {
            pending = null;
            return;
        }
        if (intent.values == null) {
            prepare(intent);
            return;
        }
        if (!intent.values.isDone() || intent.rememberedTexture != null && !intent.rememberedTexture.isDone()) {
            return;
        }
        if (!Objects.equals(intent.identity, ModelIdentities.identity(intent.model))) {
            intent.values = null;
            return;
        }
        if (!ClientModelManager.isModelReady(ModelIdUtil.getMainId(intent.model))
            && intent.cooldown.waiting(now, isLocal() || ClientModelManager.isClientOnlyModel(intent.model))) {
            return;
        }
        Map<String, Double> initial;
        try {
            initial = intent.values.join();
        } catch (RuntimeException failure) {
            ysmu.LOG.warn("Failed to restore YSM roaming for {}; using temporary zero values", intent.model, failure);
            initial = Collections.emptyMap();
            intent.persistable = false;
        }
        if (intent.rememberedTexture != null) {
            try {
                String remembered = intent.rememberedTexture.join();
                if (remembered != null) {
                    ResourceLocation texture = new ResourceLocation(remembered);
                    if (ClientModelManager.MODELS.getOrDefault(intent.model, Collections.emptyList())
                        .contains(texture)) {
                        intent.texture = texture;
                    }
                }
            } catch (RuntimeException failure) {
                ysmu.LOG.warn("Failed to restore a YSM texture preference", failure);
            }
        }
        ExtendedModelInfo info = ExtendedModelInfo.get(player);
        if (info == null || !ClientModelManager.hasModelContent(intent.model)
            || !ClientModelManager.MODELS.getOrDefault(intent.model, Collections.emptyList())
                .contains(intent.texture)) {
            pending = null;
            return;
        }
        ResourceLocation previous = info.getModelId();
        info.setModelAndTexture(intent.model, intent.texture);
        info.setSelectionIntent(intent.id);
        if (!intent.model.equals(previous)) {
            info.stopAnimation();
        }
        installInitial(intent.model, intent.identity, intent.id, initial, intent.persistable);
        currentModel = intent.model;
        currentTexture = intent.texture;
        currentIdentity = intent.identity;
        initialRead = null;
        cooldown.admit(now);
        if (!isLocal()) {
            NetworkHandler.CHANNEL.sendToServer(new SetModelAndTexture(intent.model, intent.texture, intent.id));
        } else if (!intent.restore) {
            PlayerPreferenceSession.observe(
                PlayerPreferences.get()
                    .writeSelection(
                        account,
                        new PlayerPreferences.LocalSelection(
                            intent.identity,
                            intent.model.toString(),
                            intent.texture.toString(),
                            intent.model.toString())));
        }
        if (intent.writeTexture) {
            PlayerPreferenceSession.observe(
                PlayerPreferences.get()
                    .writeTexture(account, intent.identity, intent.texture.toString()));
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
        Map<String, Double> values = new HashMap<>();
        suffixValues.forEach((name, value) -> values.put("v.roaming." + name, value));
        int key = ClientRoamingKeys.keyFor(model);
        ClientRoamingStore.acceptState(account, key, values, true);
        MolangPhysicsRuntime.clearRoamingVariables(player, ModelIdUtil.getMainId(model));
        RemoteAnimationVariables.apply(player, values, true);
        roaming.select(account, connection, identity, intent, suffixValues, persistable);
        ClientRoamingSync.forceFull();
    }

    public void observed(ResourceLocation model, Map<String, Double> values) {
        if (Objects.equals(model, currentModel)) {
            roaming.observed(roaming.scope(), values);
        }
    }

    public boolean ownsRoaming(EntityPlayer subject, ResourceLocation model) {
        return subject == player && Objects.equals(model, currentModel) && roaming.scope() != null;
    }

    /** Upstream ClientSelectionOwner accepts an assignment after checking its relation to the latest intent. */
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
        if (pending != null && pendingIsSuperseded(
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
        connection = null;
        account = null;
        player = null;
        nextIntent = 0L;
        authorityIntentFloor = 0L;
        authorityResetAfterIntent = false;
        pending = null;
        initialRead = null;
        selectionRead = null;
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
