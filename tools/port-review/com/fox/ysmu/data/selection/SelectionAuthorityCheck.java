package com.fox.ysmu.data.selection;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.AnimationRegister;
import com.fox.ysmu.client.animation.molang.YsmRequireResetFunction;
import com.fox.ysmu.client.roaming.ClientRoamingSync;
import com.fox.ysmu.client.roaming.RoamingSyncCheck;
import com.fox.ysmu.data.selection.ClientSelectionOwner.ResetSource;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.storage.PlayerPreferences;

import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.molang.MolangActionPermission;
import software.bernie.geckolib3.core.molang.MolangParser;

/** Offline regression checks for same-producer texture authority and pending-intent retirement. */
public final class SelectionAuthorityCheck {

    private static int checks;

    /** Inspect the same pending/ready layout as the preference reader during the intrinsic client-tick test. */
    public static List<String> selectionFields(ResourceLocation model) {
        var fields = ClientSelectionOwner.selectionFields(model);
        return fields == null ? null : List.copyOf(fields);
    }

    public static void main(String[] args) throws Exception {
        ResourceLocation model = new ResourceLocation("ysmu", "rabbit");
        ResourceLocation first = new ResourceLocation("ysmu", "rabbit/first.png");
        ResourceLocation second = new ResourceLocation("ysmu", "rabbit/second.png");
        checkLocalPreferences(model, first, second);
        require(ClientSelectionOwner.acceptsDirective(1L, 1L, 0L, 0L), "fresh login accepts its first directive");
        require(!ClientSelectionOwner.acceptsDirective(0L, 0L, 0L, 0L), "no directive before a vanilla binding");
        require(!ClientSelectionOwner.acceptsDirective(1L, 2L, 9L, 0L), "respawn retires the previous instance");
        require(!ClientSelectionOwner.acceptsDirective(2L, 2L, 8L, 9L), "newer active selection wins");
        require(ClientSelectionOwner.acceptsDirective(2L, 2L, 9L, 9L), "observed active selection may be replaced");
        require(
            ClientSelectionOwner.isStaleTextureAuthority(7, model, first, 7, model, second),
            "older same-token texture response is rejected after the newer choice committed");
        require(
            !ClientSelectionOwner.isStaleTextureAuthority(7, model, second, 7, model, second),
            "matching authority response is accepted");
        require(
            !ClientSelectionOwner.isStaleTextureAuthority(0, model, first, 7, model, second),
            "zero-token authority reset remains accepted");
        require(
            !ClientSelectionOwner.isStaleTextureAuthority(7, model, first, 6, model, second),
            "different producer token remains governed by the ordinary intent floor");
        require(
            !ClientSelectionOwner.pendingIsSuperseded(7, model, first, 7, model, second),
            "an older reply does not retire a newer pending texture for the same producer");
        require(
            ClientSelectionOwner.pendingIsSuperseded(7, model, second, 7, model, second),
            "the matching response retires its pending intent");
        require(
            ClientSelectionOwner.pendingIsSuperseded(8, model, second, 7, model, second),
            "a later producer response retires an older pending intent");
        AnimationRegister.registerMolangHooks();
        var expression = new MolangParser().parseExpression("ysm.require_reset();");
        var data = new AnimationData();
        var session = data.bindPlayerSession(model);
        var prefs = new PlayerPreferenceSession();
        Object connection = new Object();
        UUID player = UUID.randomUUID();
        var operation = prefs.select(player, connection, "rabbit", 7, Map.of("setting", 3.0), true);
        var source = new ResetSource(null, operation, session, model, first);
        expression.get();
        require(!session.resetRequested(), "preview or remote context cannot request reset");
        var previous = YsmRequireResetFunction.bind(session);
        try {
            try (var ignored = MolangActionPermission.push(false)) {
                expression.get();
                require(!session.resetRequested(), "read-only evaluation cannot request reset");
            }
            expression.get();
            expression.get();
            require(ClientSelectionOwner.matchesReset(source, source), "live reset request is idempotent");
        } finally {
            YsmRequireResetFunction.bind(previous);
        }
        var texture = new ResetSource(null, operation, data.bindPlayerSession(model), model, second);
        require(!ClientSelectionOwner.matchesReset(source, texture), "previous texture cannot commit a reset");
        require(ClientSelectionOwner.matchesReset(texture, texture), "new texture retains the timeline request");
        var replacement = prefs.select(player, connection, "rabbit", 8, Map.of(), false);
        require(!prefs.persistable(operation) && !prefs.persistable(replacement), "retired or transient producer");
        require(!ClientSelectionOwner.matchesReset(source, new ResetSource(null, replacement, session, model, first)),
            "old wheel cannot reset replacement producer");
        prefs.observed(operation, Map.of("retired", 1.0));
        prefs.observed(replacement, Map.of("temporary", 2.0));
        require(prefs.snapshot(operation) == null && prefs.snapshot(replacement).equals(Map.of("temporary", 2.0)),
            "temporary scope adopts edits and retired scope cannot write");
        checkPreferencePatches(player, connection);
        checkAliasSelection(player, connection);
        var replay = new PendingRemoteReplay.Queue(null, 1, model);
        List<String> order = new ArrayList<>();
        BiConsumer<Map<String, Double>, Boolean> apply = (values, full) -> order.add(full + "/" + values);
        replay.sync(() -> order.add("first"));
        replay.state(Map.of("a", 1.0), false, apply);
        replay.state(Map.of("a", 2.0), false, apply);
        replay.sync(() -> order.add("second"));
        replay.state(Map.of("stale", 8.0), false, apply);
        replay.state(Map.of(), true, apply);
        replay.state(Map.of("b", 3.0), false, apply);
        require(replay.syncs == 2 && replay.events.size() == 4, "only sync events count against replay budget");
        replay.events.forEach(Runnable::run);
        require(order.equals(List.of("first", "false/{a=2.0}", "second", "true/{b=3.0}")),
            "adjacent states coalesce without crossing script events or full resets");
        RoamingSyncCheck.run();
        data.dispose();
        require(data.playerSession(model) == null, "dispose retires reset request");
        var next = data.bindPlayerSession(model);
        require(next != session && !next.resetRequested(), "new installation starts without a request");
        require(!ClientSelectionOwner.matchesReset(source, new ResetSource(null, operation, next, model, first)),
            "stale animation generation rejected");
        require(data.bindPlayerSession(second) != next, "model change retires timeline");
        System.out.println("SELECTION_AUTHORITY_RESULT checks=" + checks + " fail=0");
    }

    private static void checkAliasSelection(UUID player, Object connection) {
        var a = new ResourceLocation("ysmu", "a");
        var b = new ResourceLocation("ysmu", "b");
        String identity = "author/shared";
        var session = new PlayerPreferenceSession();
        var first = session.select(player, connection, identity, 11L, Map.of("x", 1.0, "a_only", 3.0), false);
        require(ClientSelectionOwner.sameMember(first, a, a, identity)
            && !ClientSelectionOwner.sameMember(first, a, b, identity)
            && !ClientSelectionOwner.sameMember(first, a, a, "author/other"),
            "only a matching path and stable identity can reuse a texture operation");
        require(!ClientSelectionOwner.needsRoamingRead(first, identity, false)
            && ClientSelectionOwner.needsRoamingRead(first, "author/other", false)
            && ClientSelectionOwner.needsRoamingRead(null, identity, false)
            && !ClientSelectionOwner.needsRoamingRead(null, identity, true),
            "a live alias or explicit clear skips the database lookup");
        var stale = CompletableFuture.completedFuture(Map.of("x", 1.0));
        var layout = Set.of("x", "b_only");
        session.observed(first, Map.of("x", 2.0));
        var retained = ClientSelectionOwner.baseline(session, identity, layout, false, stale);
        require(retained.values().equals(Map.of("x", 2.0)) && !retained.persistable()
            && session.snapshot(first).containsKey("a_only"),
            "commit takes the latest temporary memory and filters it to the new member's fields");
        require(ClientRoamingSync.initial(layout, retained.values()).equals(Map.of("x", 2.0, "b_only", 0.0)),
            "alias selection sends the new value and a dense target dictionary");
        var cleared = ClientSelectionOwner.baseline(session, identity, layout, true, stale);
        require(cleared.values().equals(Map.of("x", 0.0, "b_only", 0.0)) && cleared.persistable(),
            "clear resets the target layout and bypasses both snapshots");
        var other = ClientSelectionOwner.baseline(session, "author/other", layout, false, stale);
        require(other.values().equals(Map.of("x", 1.0)) && other.persistable(),
            "a different identity restores its own stored snapshot");
        session.select(player, connection, identity, 12L, retained.values(), true);
        var live = ClientSelectionOwner.baseline(session, identity, layout, false, null);
        require(live.persistable() && live.values().equals(retained.values()),
            "a persistable scope remains persistable when no storage read was started");
    }

    private static void checkPreferencePatches(UUID player, Object connection) {
        var prefs = new PlayerPreferenceSession();
        var initial = new LinkedHashMap<String, Double>();
        for (int i = 0; i < 300; i++) initial.put("field" + i, (double) i);
        var scope = prefs.select(player, connection, "author/wide", 9L, initial, false);
        var first = prefs.snapshot(scope);
        initial.clear();
        prefs.observed(scope, Map.of("field299", 299.0));
        require(first == prefs.snapshot(scope) && first.size() == 300, "unchanged sample reuses immutable snapshot");
        prefs.observed(scope, Map.of("field299", -5.0));
        prefs.observed(scope, Map.of("field0", 3.0, "added", 4.0));
        var second = prefs.snapshot(scope);
        require(second.size() == 301 && second.get("field299") == -5.0 && second.get("field0") == 3.0
            && second.get("added") == 4.0 && second == prefs.snapshot(scope), "sparse edits survive until publication");
        require(first.get("field299") == 299.0 && !first.containsKey("added"), "published snapshot stays stable");
        var next = prefs.select(player, connection, "author/other", 10L, Map.of(), false);
        prefs.observed(scope, Map.of("late", 5.0));
        require(prefs.snapshot(scope) == null && prefs.snapshot(next).isEmpty(), "new producer starts independently");
        try (var store = new PlayerPreferences(Path.of("tmp", "roaming-preferences-check"))) {
            boolean rejected = false;
            try {
                store.writeTexture(player, "author/other", "   ");
            } catch (IllegalArgumentException expected) {
                rejected = true;
            }
            require(rejected, "blank explicit texture preference is rejected");
            PlayerPreferenceSession.observeWrite(() -> store.writeTexture(player, "author/other", "a".repeat(257)));
            var invalid = new PlayerPreferences.LocalSelection("author/other", "model", "", "a".repeat(1024 * 1024 + 1));
            PlayerPreferenceSession.observeWrite(() -> store.writeSelection(player, invalid));
            require(prefs.scope() == next, "invalid preferences do not interrupt a committed selection");
        }
        prefs.retire();
        require(prefs.snapshot(next) == null && second.size() == 301, "retirement leaves published snapshots intact");
    }

    private static void checkLocalPreferences(ResourceLocation model, ResourceLocation first, ResourceLocation second) {
        var fields = new LinkedHashSet<String>();
        for (int i = 0; i < 145; ++i) fields.add("field" + i);
        var cleared = ClientSelectionOwner.clearedBaseline(fields);
        require(cleared.keySet().equals(fields) && cleared.values().stream().allMatch(v -> v == 0.0),
            "clear resets the complete local layout, including fields beyond the wire prefix");
        ClientModelManager.MODELS.put(model, List.of(first, second));
        ClientModelManager.DECLARED_DEFAULT_TEXTURES.put(model, second);
        try {
            var implicit = new ResourceLocation("ysmu", "rabbit/");
            require(ClientSelectionOwner.hasTexture(model, implicit) && ClientSelectionOwner.hasTexture(model, first)
                && !ClientSelectionOwner.hasTexture(model, new ResourceLocation("ysmu", "rabbit/missing.png")),
                "an empty override is legal, an unknown explicit override is not");
            require(ClientSelectionOwner.matchesInstalledTexture(model, implicit, second)
                && !ClientSelectionOwner.matchesInstalledTexture(model, implicit, first)
                && !ClientSelectionOwner.matchesInstalledTexture(model, first, second),
                "reset binds the empty override to its resolved declared texture only");
            require(first.equals(ClientSelectionOwner.resolveStoredTexture(model, "first.png", false)),
                "model-relative selection texture");
            require(first.equals(ClientSelectionOwner.resolveStoredTexture(model, "ysmu:old/first.png", false)),
                "old absolute texture preference follows a moved model");
            require(ClientSelectionOwner.resolveStoredTexture(model, "gone.png", false) == null,
                "unavailable exact texture cannot silently change");
            require(second.equals(ClientSelectionOwner.resolveStoredTexture(model, "gone.png", true))
                && second.equals(ClientSelectionOwner.resolveStoredTexture(model, "", false)),
                "replacement and implicit textures use the declared default");
            var stored = ClientSelectionOwner.localSelection(model, "author/rabbit", first);
            require(stored.texture().equals("first.png") && stored.location().isEmpty(),
                "no catalog position is invented for an unaddressed model");
            var intrinsic = ClientSelectionOwner.localSelection(ExtendedModelInfo.intrinsicDefaultModelId(), "ignored", second);
            require(intrinsic.identity().equals("default") && intrinsic.texture().isEmpty() && intrinsic.location().isEmpty(),
                "intrinsic default is stored independently of the current file");
        } finally {
            ClientModelManager.MODELS.remove(model);
            ClientModelManager.DECLARED_DEFAULT_TEXTURES.remove(model);
        }
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }
}
