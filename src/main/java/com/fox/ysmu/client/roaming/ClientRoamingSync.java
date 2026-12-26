package com.fox.ysmu.client.roaming;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.roaming.ModelRoamingLimits;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.C2SRoamingChanges;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;

/**
 * LocalPlayerStateReporter.java:40-56 and PlayerStateReportPlanner.java:33-44,52-98.
 * SetModelAndTexture carries the complete initial dictionary and values. Subsequent reports contain
 * changed float32 fields only. An explicit clear or a server-assigned selection replaces the baseline.
 */
public final class ClientRoamingSync {

    private static final long DELTA_INTERVAL_NANOS = 50_000_000L;
    private static World baselineWorld;
    private static ResourceLocation baselineModel;
    private static int baselineKey;
    private static long baselineIntent;
    private static Map<String, Double> lastReported = Collections.emptyMap();
    private static boolean fullPending = true;
    private static long lastDeltaNanos;

    private ClientRoamingSync() {}

    public static void tick() {
        ClientSelectionOwner owner = ClientSelectionOwner.get();
        owner.tick();
        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayer local = mc == null ? null : mc.thePlayer;
        World world = mc == null ? null : mc.theWorld;
        ExtendedModelInfo info = local == null ? null : ExtendedModelInfo.get(local);
        ResourceLocation modelId = info == null ? null : info.getModelId();
        // Wait for this installation's storage read. A server echo cannot qualify another producer's scope.
        if (world == null || modelId == null
            || !ClientRoamingKeys.isKnown(modelId)
            || !owner.ownsRoaming(local, modelId)) {
            reset();
            return;
        }

        int key = ClientRoamingKeys.keyFor(modelId);
        long intent = info.getSelectionIntent();
        if (world != baselineWorld || !modelId.equals(baselineModel)
            || key != baselineKey
            || intent != baselineIntent) {
            baselineWorld = world;
            baselineModel = modelId;
            baselineKey = key;
            baselineIntent = intent;
            forceFull();
        }
        var fields = ModelIdentities.allowedFields(modelId);
        Map<String, Double> current = currentSettings(local, modelId);
        owner.observed(modelId, current);
        // SelectionCodec.java:48-68 always transmits the initial projection. Low bandwidth suppresses later reports.
        if (ClientSelectionOwner.isLocal() || !owner.roamingReportReady(intent)
            || ClientModelManager.isClientOnlyModel(modelId)
            || !ServerSwitchState.isRoamingSyncEnabled()) return;
        long now = System.nanoTime();
        if (!fullPending && lastDeltaNanos != 0L && now - lastDeltaNanos < DELTA_INTERVAL_NANOS) return;
        var reportable = fullPending ? initial(fields, current) : wire(fields, current);
        var changes = fullPending ? reportable : delta(reportable, lastReported);
        if (!fullPending && changes.isEmpty()) return;
        try {
            NetworkHandler.CHANNEL.sendToServer(
                C2SRoamingChanges.of(key, fullPending, changes)
                    .forIntent(intent));
            if (!fullPending) lastDeltaNanos = now;
            fullPending = false;
            lastReported = reportable;
        } catch (Exception failure) {
            ysmu.LOG.warn("Failed to report YSM roaming changes, they stay pending", failure);
        }
    }

    /** PlayerStateReportPlanner.java:33-44 seeds comparisons from the transmitted selection itself. */
    public static void selectionCommitted(World world, ResourceLocation modelId, long intent,
        Map<String, Double> initial) {
        baselineWorld = world;
        baselineModel = modelId;
        baselineKey = ClientRoamingKeys.keyFor(modelId);
        baselineIntent = intent;
        lastReported = initial;
        fullPending = false;
        lastDeltaNanos = 0L;
    }

    /** RoamingProjection.java:16-31 includes a zero for every field without an explicit initial value. */
    public static Map<String, Double> initial(Set<String> fields, Map<String, Double> current) {
        Map<String, Double> values = new LinkedHashMap<>();
        for (String field : fields) {
            if (values.size() == ModelRoamingLimits.MAX_VARIABLES_PER_MODEL) break;
            values.put(field, current.getOrDefault(field, 0.0));
        }
        return values;
    }

    public static void forceFull() {
        fullPending = true;
        lastReported = Collections.emptyMap();
        lastDeltaNanos = 0L;
    }

    public static void reset() {
        baselineWorld = null;
        baselineModel = null;
        baselineKey = 0;
        baselineIntent = 0;
        forceFull();
    }

    /** Rejoin a retained snapshot when catalog delivery finishes after the entity selection. */
    static void modelAvailable(ResourceLocation modelId, int key, Set<String> newBorrowedMain) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null
            || !ClientRoamingKeys.isKnown(modelId)
            || ClientRoamingKeys.keyFor(modelId) != key) return;
        for (Object candidate : mc.theWorld.playerEntities) {
            if (!(candidate instanceof EntityPlayer player)) continue;
            var info = ExtendedModelInfo.get(player);
            if (info == null) continue;
            var selected = info.getModelId();
            if (modelId.equals(selected)) {
                if (ClientRoamingStore.isAuthoritative(player.getUniqueID(), key)) reseedFromStore(player);
            } else if (player != mc.thePlayer && selected != null && !newBorrowedMain.isEmpty()) {
                var patch = borrowedValues(player.getUniqueID(), selected, info.getSelectionIntent(), newBorrowedMain);
                if (!patch.isEmpty())
                    MolangPhysicsRuntime.applyRoaming(player, ModelIdUtil.getMainId(selected), patch, false);
            }
        }
    }

    // ClientRoamingSession.java:88-137,324-338 maps the retained remote snapshot at installation.
    // In 1.7 the model's own fields may already be live. Only restore the newly bound default slots.
    static Map<String, Double> borrowedValues(UUID player, ResourceLocation modelId, long intent,
        Set<String> newBorrowedMain) {
        if (!ClientRoamingKeys.isKnown(modelId)) return Map.of();
        int key = ClientRoamingKeys.keyFor(modelId);
        if (!ClientRoamingStore.matches(player, key, intent)) return Map.of();
        var fields = ModelIdentities.addedBorrowedMainFields(modelId, newBorrowedMain);
        if (fields.isEmpty()) return Map.of();
        return mapRemote(fields, ClientRoamingStore.valuesFor(player, key));
    }

    /** SyncModelInfo and the retained snapshot travel independently on 1.7.10. */
    public static void reseedFromStore(@Nullable EntityPlayer player) {
        ExtendedModelInfo info = player == null ? null : ExtendedModelInfo.get(player);
        ResourceLocation modelId = info == null ? null : info.getModelId();
        if (modelId == null || !ClientRoamingKeys.isKnown(modelId)) return;
        int key = ClientRoamingKeys.keyFor(modelId);
        Map<String, Double> values = ClientRoamingStore.valuesFor(player.getUniqueID(), key);
        if (player == Minecraft.getMinecraft().thePlayer) {
            if (ClientSelectionOwner.get()
                .ownsRoaming(player, modelId))
                MolangPhysicsRuntime.applyRoaming(player, ModelIdUtil.getMainId(modelId), values, true);
        } else if (ClientRoamingStore.matches(player.getUniqueID(), key, info.getSelectionIntent())) {
            applyRemote(player, modelId, values, true);
        }
    }

    /** RoamingDictionary.Mapping.decode:97-114 maps by field name, excluding fields unavailable locally. */
    public static void applyRemote(EntityPlayer player, ResourceLocation modelId, Map<String, Double> incoming,
        boolean full) {
        var fields = ModelIdentities.allowedFields(modelId);
        var values = mapRemote(fields, incoming);
        // ClientRoamingSession.applyRoaming:336-345 preserves the model's unsynchronized fields on overflow.
        MolangPhysicsRuntime.applyRoaming(
            player,
            ModelIdUtil.getMainId(modelId),
            values,
            full && fields.size() <= ModelRoamingLimits.MAX_VARIABLES_PER_MODEL);
    }

    static Map<String, Double> mapRemote(Set<String> fields, Map<String, Double> incoming) {
        var values = new LinkedHashMap<String, Double>();
        for (var entry : incoming.entrySet()) {
            String name = ModelRoamingLimits.suffixOf(entry.getKey());
            if (name != null && fields.contains(name)) values.put(entry.getKey(), entry.getValue());
        }
        return values;
    }

    public static Map<String, Double> currentSettings(EntityPlayer local, ResourceLocation modelId) {
        var fields = ModelIdentities.allowedFields(modelId);
        if (fields.isEmpty()) return Collections.emptyMap();
        return sample(
            fields,
            ClientRoamingStore.valuesFor(local.getUniqueID(), ClientRoamingKeys.keyFor(modelId)),
            MolangPhysicsRuntime.snapshotVariables(local, ModelIdUtil.getMainId(modelId)));
    }

    /** Use float32 before comparison or persistence. A non-finite script result cannot replace a saved value. */
    static Map<String, Double> sample(Set<String> fields, Map<String, Double> retained, Map<String, Double> runtime) {
        if (fields.isEmpty()) return Collections.emptyMap();
        Map<String, Double> values = new LinkedHashMap<>();
        for (String field : fields) {
            String name = ModelRoamingLimits.fullName(field);
            Double value = runtime.get(name);
            if (value == null || !Float.isFinite(value.floatValue())) value = retained.get(name);
            if (value != null && Float.isFinite(value.floatValue())) values.put(field, (double) value.floatValue());
        }
        return values;
    }

    /** RoamingDictionary.java:34-37,58-80. Positions come from the sorted declaration, including unset names. */
    static Map<String, Double> wire(Set<String> fields, Map<String, Double> current) {
        if (fields.size() <= ModelRoamingLimits.MAX_VARIABLES_PER_MODEL) return current;
        Map<String, Double> values = new LinkedHashMap<>();
        int index = 0;
        for (String field : fields) {
            if (index++ == ModelRoamingLimits.MAX_VARIABLES_PER_MODEL) break;
            Double value = current.get(field);
            if (value != null) values.put(field, value);
        }
        return values;
    }

    static Map<String, Double> delta(Map<String, Double> current, Map<String, Double> previous) {
        Map<String, Double> delta = new LinkedHashMap<>();
        for (var entry : current.entrySet()) {
            float old = previous.getOrDefault(entry.getKey(), 0.0)
                .floatValue();
            if (Float.floatToRawIntBits(old) != Float.floatToRawIntBits(
                entry.getValue()
                    .floatValue()))
                delta.put(entry.getKey(), entry.getValue());
        }
        return delta;
    }
}
