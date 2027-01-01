package com.fox.ysmu.client.roaming;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.diagnostics.ResourceTraceCheck;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.model.storage.PlayerPreferences;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.network.message.C2SRoamingChanges;
import com.fox.ysmu.network.message.RoamingPacketCheck;
import com.fox.ysmu.network.message.S2CRoamingState;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.util.ModelIdUtil;

import io.netty.buffer.Unpooled;
import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;
import software.bernie.geckolib3.resource.GeckoLibCache;

/** Selection snapshots are wider than their wire projection. */
public final class RoamingSyncCheck {

    private static int checks;

    private RoamingSyncCheck() {}

    public static void run() throws Exception {
        TreeSet<String> fields = new TreeSet<>();
        for (int i = 0; i < 300; i++) fields.add("field_" + (i + 100));
        Map<String, Double> all = new LinkedHashMap<>();
        for (String field : fields) all.put(field, (double) all.size());
        var id = UUID.randomUUID();
        try {
            var stored = ClientRoamingStore.installLocal(id, 1, all);
            check(stored.size() == 300, "local fields exceed the wire dictionary");
            var sample = ClientRoamingSync.sample(fields, stored, Map.of(
                "v.roaming.field_100", 3.125, "v.roaming.field_101", Double.MAX_VALUE,
                "v.roaming.field_399", 2.5, "v.roaming.undeclared", 5.0, "v.normal", 6.0));
            check(sample.size() == 300 && sample.get("field_100") == 3.125 && sample.get("field_101") == 1.0
                && sample.get("field_399") == 2.5, "runtime sample filters to layout and preserves finite values");
            var wire = ClientRoamingSync.wire(fields, sample);
            check(wire.size() == 128 && wire.containsKey("field_227") && !wire.containsKey("field_228"),
                "first 128 declared fields synchronize");
            check(ClientRoamingSync.wire(fields, Map.of("field_399", 4.0)).isEmpty(),
                "unset earlier fields retain their dictionary positions");
            var initial = ClientRoamingSync.initial(fields, Map.of("field_101", 1.0));
            check(initial.size() == 128 && initial.get("field_100") == 0.0 && initial.get("field_101") == 1.0,
                "selection projection includes unset fields as zero");
            RoamingPacketCheck.run(initial);
            var remote = ClientRoamingSync.mapRemote(fields, Map.of("v.roaming.field_100", 8.0,
                "v.roaming.field_399", 4.0, "v.roaming.extra", 7.0));
            check(remote.size() == 2 && remote.get("v.roaming.field_100") == 8.0
                && remote.get("v.roaming.field_399") == 4.0 && !remote.containsKey("v.roaming.field_101"),
                "remote mapping honors the sender's dictionary and preserves unsynchronized names");
            var delta = ClientRoamingSync.delta(Map.of("a", 0.0, "b", -0.0, "c", 1.00000000001, "d", 0.0),
                Map.of("c", 1.0, "d", 3.0));
            check(delta.equals(Map.of("b", -0.0, "d", 0.0)), "float32 signed zero and unchanged rounding");
            ClientRoamingStore.acceptState(id, 2, Map.of("v.roaming.a", 1.0), false);
            check(!ClientRoamingStore.isAuthoritative(id, 2), "unqualified delta cannot create a baseline");
            ClientRoamingStore.acceptState(id, 2, Map.of(), true);
            check(ClientRoamingStore.isAuthoritative(id, 2), "empty full is a valid baseline");
            ClientRoamingStore.acceptState(id, 2, Map.of("v.roaming.a", 3.0), false);
            var prior = ClientRoamingStore.valuesFor(id, 2);
            ClientRoamingStore.acceptState(id, 2, Map.of("v.roaming.a", 4.0), false);
            check(prior.get("v.roaming.a") == 3.0 && ClientRoamingStore.valuesFor(id, 2).get("v.roaming.a") == 4.0,
                "published snapshots remain stable after a patch");
            ClientRoamingStore.acceptState(id, 2, Map.of(), true);
            check(ClientRoamingStore.valuesFor(id, 2).isEmpty(), "empty full clears prior names");
            for (int key = 3; key <= 65; key++) ClientRoamingStore.acceptState(id, key, Map.of(), true);
            check(!ClientRoamingStore.isAuthoritative(id, 1) && ClientRoamingStore.isAuthoritative(id, 65),
                "65th model replaces eldest snapshot and its authority");
            ClientRoamingStore.acceptState(id, 66, 3L, Map.of("v.roaming.a", 1.0), true);
            ClientRoamingStore.acceptState(id, 66, 4L, Map.of("v.roaming.a", 2.0), true);
            check(!ClientRoamingStore.acceptState(id, 66, 3L, Map.of("v.roaming.a", 3.0), false)
                && ClientRoamingStore.matches(id, 66, 4L) && ClientRoamingStore.valuesFor(id, 66).get("v.roaming.a") == 2.0,
                "old intent cannot patch a reselected model");
            checkScopedInstallation();
            checkLateDefault();
            checkPackets(id, wire);
            if (NativeLoader.moduleUsable("storage")) checkStorage(id, fields, all);
            else System.out.println("ROAMING_STORAGE_SKIPPED native storage is unavailable");
            System.out.println("ROAMING_SYNC_RESULT checks=" + checks + " fail=0");
        } finally {
            ClientRoamingStore.clear(id);
        }
    }

    private static void checkLateDefault() {
        var player = UUID.randomUUID();
        var model = new ResourceLocation("ysmu", "early_remote");
        var main = ModelIdUtil.getMainId(model);
        var source = ExtendedModelInfo.intrinsicDefaultModelId();
        var target = new ModelData(model.getResourcePath(), Type.FOLDER, Map.of(), Map.of(), Map.of());
        var builtin = new ModelData(source.getResourcePath(), Type.FOLDER, Map.of(), Map.of(), Map.of());
        var own = new WheelDeclarations.Values();
        own.stableModelId = "author/early";
        own.hasRoamingDeclaration = true;
        own.roamingFields = List.of("own", "shared");
        var defaults = new WheelDeclarations.Values();
        defaults.stableModelId = "builtin/default";
        defaults.hasRoamingDeclaration = true;
        defaults.roamingFields = List.of("extra_self", "inherited", "shared");
        builtin.setBorrowedMainRoamingFields(List.of("inherited", "shared"));
        try {
            check(ModelIdentities.publish(model, own, target, null).isEmpty(), "ordinary target adds no default slots");
            ClientRoamingKeys.accept(model, "1".repeat(64));
            int key = ClientRoamingKeys.keyFor(model);
            var before = Map.of("v.roaming.own", 1.0, "v.roaming.shared", 2.0, "v.roaming.inherited", 3.0,
                "v.roaming.extra_self", 4.0);
            ClientRoamingStore.acceptState(player, key, 9L, before, true);
            ClientRoamingSync.applyRemote(null, model, before, true);
            check(MolangPhysicsRuntime.snapshotVariables(null, main).equals(Map.of(
                "v.roaming.own", 1.0, "v.roaming.shared", 2.0)), "only already declared fields install before default");
            var patch = Map.of("v.roaming.inherited", 5.0);
            ClientRoamingStore.acceptState(player, key, 9L, patch, false);
            ClientRoamingSync.applyRemote(null, model, patch, false);
            MolangPhysicsRuntime.applyRoaming(null, main, Map.of("v.roaming.shared", 6.0, "v.roaming.own", 7.0), false);
            var added = ModelIdentities.publish(source, defaults, builtin, null);
            ClientRoamingKeys.accept(source, "2".repeat(64), added);
            check(added.equals(Set.of("shared", "inherited"))
                && !ClientRoamingStore.containsModel(ClientRoamingKeys.keyFor(source)),
                "the default expands other installations without a default player snapshot");
            var restored = ClientRoamingSync.borrowedValues(player, model, 9L, added);
            check(restored.equals(patch), "late binding uses the latest retained value only for new MAIN fields");
            MolangPhysicsRuntime.applyRoaming(null, main, restored, false);
            check(MolangPhysicsRuntime.snapshotVariables(null, main).equals(Map.of(
                "v.roaming.own", 7.0, "v.roaming.shared", 6.0, "v.roaming.inherited", 5.0)),
                "a late default never replaces script edits or injects default-only settings");
            var repeated = ModelIdentities.publish(source, defaults, builtin, null);
            check(repeated.isEmpty() && ClientRoamingSync.borrowedValues(player, model, 9L, repeated).isEmpty(),
                "reloading identical default declarations cannot replay a snapshot");
            check(ClientRoamingSync.borrowedValues(player, model, 10L, added).isEmpty(),
                "a later selection cannot inherit an old intent");
            ClientRoamingKeys.accept(model, "3".repeat(64));
            check(ClientRoamingSync.borrowedValues(player, model, 9L, added).isEmpty(),
                "replacement content cannot inherit the old content snapshot");
            ClientRoamingKeys.accept(model, "1".repeat(64));
            ModelIdentities.clear();
            check(ClientRoamingSync.borrowedValues(player, model, 9L, added).isEmpty(),
                "retired catalog members cannot be restored by a delayed publication");
        } finally {
            ClientRoamingStore.clear(player);
            ClientRoamingKeys.clear();
            ModelIdentities.clear();
            MolangPhysicsRuntime.retireScope(null, main);
            DeferredWork.drainClient();
        }
    }

    private static void checkScopedInstallation() {
        ResourceLocation main = new ResourceLocation("ysmu", "sync_check/main");
        ResourceLocation other = new ResourceLocation("ysmu", "sync_other/main");
        MolangPhysicsRuntime.applyRoaming(null, main, Map.of("v.roaming.test", 1.0), true);
        try (var ignored = MolangPhysicsRuntime.pushScope(null, main)) {
            check(MolangPhysicsRuntime.getVariable("r.test", -1.0) == 1.0, "restored value is visible");
            MolangPhysicsRuntime.setVariable("r.test", 9.0);
            MolangPhysicsRuntime.setVariable("v.session", 7.0);
        }
        try (var ignored = MolangPhysicsRuntime.pushScope(null, main)) {
            check(MolangPhysicsRuntime.getVariable("r.test", -1.0) == 9.0, "later scope keeps script edits");
        }
        var base = new ResourceLocation("ysmu", "sync_check");
        PackUserFunctions.installResolver(GeckoLibCache.getInstance().parser);
        PackUserFunctions.register(base, Map.of(
            "sync_value.molang", new RawDataFile("", "return 4;".getBytes(StandardCharsets.UTF_8)),
            "save@sync.molang", new RawDataFile("", "v.roaming.test=fn.sync_value()+args[0];"
                .getBytes(StandardCharsets.UTF_8))));
        PackUserFunctions.begin(main);
        try (var ignored = MolangPhysicsRuntime.pushScope(null, main)) {
            PackUserFunctions.fireHook("sync", main, 6.0);
            check(MolangPhysicsRuntime.getVariable("r.test", -1.0) == 10.0,
                "remote script sees arguments, nested model functions and its own variable scope");
        } finally {
            PackUserFunctions.end();
            PackUserFunctions.register(base, Map.of());
        }
        MolangPhysicsRuntime.applyRoaming(null, main, Map.of("v.roaming.extra", 3.0), false);
        check(MolangPhysicsRuntime.snapshotVariables(null, main).size() == 3, "patch retains other values");
        check(MolangPhysicsRuntime.snapshotVariables(null, other).isEmpty(), "different model stays isolated");
        MolangPhysicsRuntime.applyRoaming(null, main, Map.of(), true);
        check(MolangPhysicsRuntime.snapshotVariables(null, main).equals(Map.of("v.session", 7.0)),
            "full preserves unrelated script memory");
        MolangPhysicsRuntime.retireScope(null, main);
        check(MolangPhysicsRuntime.snapshotVariables(null, main).isEmpty(), "replacement retires old scope");
    }

    private static void checkPackets(UUID id, Map<String, Double> wire) {
        var bytes = Unpooled.buffer();
        try {
            C2SRoamingChanges.of(5, true, wire).forIntent(42).toBytes(bytes);
            var changes = new C2SRoamingChanges();
            changes.fromBytes(bytes);
            check(changes.isParsed() && changes.isFull() && changes.getChanges().equals(wire),
                "client full wire round trip");
            bytes.clear();
            S2CRoamingState.of(id, 5, false, wire).forIntent(42L).toBytes(bytes);
            var packet = new S2CRoamingState();
            packet.fromBytes(bytes);
            check(packet.isParsed() && packet.getIntentId() == 42L && !packet.isFull() && packet.getValues().equals(wire),
                "server delta wire round trip");
            bytes.clear();
            S2CRoamingState.of(id, 5, true, Map.of()).toBytes(bytes);
            bytes.writeByte(0);
            packet.fromBytes(bytes);
            check(!packet.isParsed(), "trailing bytes cannot turn into a clearing full");
        } finally {
            bytes.release();
        }
    }

    private static void checkStorage(UUID id, Set<String> fields, Map<String, Double> all) throws Exception {
        Path root = Path.of("tmp", "roaming-preferences-check");
        Files.createDirectories(root);
        try (var store = new PlayerPreferences(root)) {
            ResourceTraceCheck.preferences(store, id);
            store.writeRoaming(id, "author/model", Map.of("keep", 2.0, "obsolete", 3.0)).join();
            check(store.readRoaming(id, "author/model", Set.of("keep")).join().equals(Map.of("keep", 2.0)),
                "layout removes only obsolete fields");
            check(store.restoreRoaming(id, "author/model@1.0.0", Set.of("keep")).join().equals(Map.of("keep", 2.0)),
                "unversioned family seeds first version");
            store.writeRoaming(id, "author/model@1.1.0", Map.of("keep", 4.0)).join();
            check(store.restoreRoaming(id, "author/model@2.0.0", Set.of("keep")).join().equals(Map.of("keep", 4.0)),
                "newest lower donor wins");
            store.patchRoaming(id, "author/model", Map.of("keep", 8.0)).join();
            check(store.readRoaming(id, "author/model", Set.of("keep", "obsolete")).join()
                .equals(Map.of("keep", 8.0, "obsolete", 3.0)), "patch preserves fields outside active layout");
            store.writeRoaming(id, "author/model@2.0.0", Map.of()).join();
            check(store.restoreRoaming(id, "author/model@2.0.0", Set.of("keep")).join().isEmpty(),
                "explicit clear blocks donor restoration");
            var letters = Set.of("a", "b", "c");
            var first = store.patchRoaming(id, "author/window", Map.of("a", 1.0));
            var second = store.patchRoaming(id, "author/window", Map.of("b", 2.0));
            var before = store.readRoaming(id, "author/window", letters);
            var third = store.patchRoaming(id, "author/window", Map.of("a", 4.0));
            var clear = store.writeRoaming(id, "author/window", Map.of());
            store.patchRoaming(id, "author/window", Map.of("c", 3.0)).join();
            first.join();
            second.join();
            third.join();
            clear.join();
            check(before.join().equals(Map.of("a", 1.0, "b", 2.0)), "read separates queued write windows");
            check(store.readRoaming(id, "author/window", letters).join().equals(Map.of("c", 3.0)),
                "patch after clear does not resurrect older writes");
            store.writeRoaming(id, "author/wide", all).join();
            check(store.readRoaming(id, "author/wide", fields).join().equals(all),
                "wide local row preserves all 300 fields");
        }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }
}
