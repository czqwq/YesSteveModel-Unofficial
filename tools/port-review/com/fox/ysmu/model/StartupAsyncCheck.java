package com.fox.ysmu.model;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.ServerModelManager.ReplayPhase;
import com.fox.ysmu.model.ServerModelManager.ReplayStep;
import com.fox.ysmu.model.ServerModelManager.StartupPendingWork;
import com.fox.ysmu.model.ServerModelManager.StartupWork;
import com.fox.ysmu.model.format.ModelCacheWriter;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.RequestSyncModel;
import com.fox.ysmu.network.message.S2CVersionCheck17;
import com.fox.ysmu.util.DeferredWork;

import cpw.mods.fml.common.network.simpleimpl.IMessage;

/**
 * 评审 13：专服启动异步化夹具。目录/密钥同步准备好后，普通目录扫描必须立刻返回并在后台完成；
 * 回调通过 DeferredWork.server 回到服务端 tick，完成后模型表非空、冷烘焙计数非零。
 * <p>
 * 另外覆盖 13 P1/P2 的纯调度部分：连接身份键、扫描期间追踪/选模去重、同连接重生与退出后重连、
 * 两个入口去重、发布后补发顺序。真实 {@code EntityPlayerMP}/{@code MinecraftServer} 无法在 JavaExec 里构造，
 * 这些用例用假连接驱动 {@link ServerModelManager.StartupPendingWork} 与 {@code replayStartupWork}；
 * 实体的在线解析本身未在夹具中覆盖，见报告。
 */
public final class StartupAsyncCheck {

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("STARTUP_ASYNC_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        deleteTree(Path.of("config"));
        Path repoRoot = Path.of(System.getProperty("ysmu.repoRoot", "."))
            .toAbsolutePath()
            .normalize();
        Path source = repoRoot.resolve("src/main/resources/assets/ysmu/builtin/default");
        if (!Files.isDirectory(source)) {
            throw new AssertionError("missing fixture source " + source);
        }
        copyTree(source, Path.of("config", "ysmu", "custom", "startup_model"));

        NativeLoader.ensureLoaded();
        check(NativeLoader.status() != null, "13 native preload has a status before scanning");

        CyclicBarrier beforeScan = new CyclicBarrier(2);
        CyclicBarrier beforePublish = new CyclicBarrier(2);
        ServerModelManager.setStartupBarriersForTest(beforeScan, beforePublish);
        long started = System.nanoTime();
        ServerModelManager.startDedicatedReload();
        long returnedMs = (System.nanoTime() - started) / 1_000_000L;
        check(ServerModelManager.isStartupReloadingForTest(), "13 dedicated reload returns while scanning");
        check(returnedMs < 5000L, "13 dedicated preInit does not wait for the full scan (" + returnedMs + " ms)");
        AtomicBoolean deferredRan = new AtomicBoolean();
        ServerModelManager.afterStartupReload(() -> deferredRan.set(true));
        check(beforeScan.await(10, TimeUnit.SECONDS) >= 0, "13 scan fence is reached");
        check(!deferredRan.get(), "13 login work waits before the catalog is published");
        // This barrier includes the complete cold bake. Only the return of startDedicatedReload is time-critical.
        check(beforePublish.await(2, TimeUnit.MINUTES) >= 0, "13 pre-publish fence is reached");
        check(!deferredRan.get(), "13 login work still waits at the pre-publish fence");
        awaitStartup();
        check(deferredRan.get(), "13 deferred login work runs after publication");
        check(!ServerModelManager.CACHE_NAME_INFO.isEmpty(), "13 async reload publishes the model catalog");
        check(ServerModelManager.CACHE_NAME_INFO.containsKey("default")
            && !ServerModelManager.CACHE_NAME_INFO.containsKey("startup_model")
            && ServerModelManager.modelConflictCount() == 1, "built-in wins the exact copy in custom");
        check(
            ModelCacheWriter.legacyWrites() + ModelCacheWriter.openYsmWrites() > 0,
            "13 async reload still performs the cold bake");
        check(ServerModelManager.pendingStartupWorkForTest() == 0, "13 publication leaves no queued connections");
        checkStartupTrackingQueue();
        checkStartupSelection();
        checkSelectionPropagationGate();
        checkStartupConnectionIdentity();
        checkStartupReplay();
        checkCatalogOffers();
        checkGlobalStartupReplay();
        checkGlobalReplayFailureIsolation();
        System.out.println(
            "[YSMU-PERF] startup async returnedMs=" + returnedMs
                + " models=" + ServerModelManager.CACHE_NAME_INFO.size()
                + " elapsedMs=" + ServerModelManager.LAST_LOAD_TIME_MS);

        ServerModelManager.setStartupBarriersForTest(null, null);
        ServerModelManager.startDedicatedReload();
        awaitStartup();
        long hotWrites = ModelCacheWriter.legacyWrites() + ModelCacheWriter.openYsmWrites();
        int hotReused = ServerModelManager.reloadProgress()
            .reused();
        check(hotWrites == 0, "13 second dedicated startup reuses the source index/cache (" + hotWrites + ")");
        check(hotReused > 0, "13 second startup actually restores from the source index (" + hotReused + ")");
        check(ServerModelManager.CACHE_NAME_INFO.size() == 26
            && !ServerModelManager.CACHE_NAME_INFO.containsKey("startup_model")
            && ServerModelManager.modelConflictCount() == 1, "13 index replay repeats the same identity decision");

        Path manifest = Path.of("config", "ysmu", "custom", "startup_model", "ysm.json");
        Files.writeString(manifest, Files.readString(manifest) + "\n");
        ServerModelManager.startDedicatedReload();
        awaitStartup();
        long changedWrites = ModelCacheWriter.legacyWrites() + ModelCacheWriter.openYsmWrites();
        check(changedWrites > 0 && changedWrites <= 2,
            "13 changed source re-bakes only the affected model (" + changedWrites + ")");
        check(ServerModelManager.CACHE_NAME_INFO.size() == 27
            && ServerModelManager.CACHE_NAME_INFO.containsKey("startup_model")
            && ServerModelManager.modelConflictCount() == 0, "13 changed identity is published on the next scan");
        System.out.println(
            "[YSMU-PERF] startup async hotWrites=" + hotWrites
                + " changedWrites=" + changedWrites
                + " models=" + ServerModelManager.CACHE_NAME_INFO.size());
    }

    /** Login, reload and /ysm sync must all reach the same 1.7 publication boundary. */
    private static void checkCatalogOffers() {
        boolean enabled = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL;
        var recipient = UUID.randomUUID();
        var sent = new ArrayList<IMessage>();
        try {
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = false;
            var legacy = RequestSyncModel.forPlayer(null);
            ServerModelManager.sendCatalogOffers(recipient, legacy, sent::add);
            check(sent.equals(List.of(legacy)), "legacy-only server publishes the authorized offer");
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = true;
            for (int attempt = 0; attempt < 2; attempt++) {
                sent.clear();
                var empty = new RequestSyncModel();
                ServerModelManager.sendCatalogOffers(recipient, empty, sent::add);
                check(sent.size() == 2 && sent.get(0) instanceof S2CVersionCheck17 version
                    && NetworkHandler.PROTOCOL_VERSION.equals(version.getVersion()) && sent.get(1) == empty,
                    "each retry resets OpenYSM before the mandatory empty legacy publication");
            }
        } finally {
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = enabled;
        }
    }

    private static void awaitStartup() throws Exception {
        long deadline = System.nanoTime() + 120_000_000_000L;
        while (ServerModelManager.isStartupReloadingForTest() && System.nanoTime() < deadline) {
            DeferredWork.drainServer();
            Thread.sleep(10L);
        }
        check(!ServerModelManager.isStartupReloadingForTest(), "13 async startup window closes");
    }

    /**
     * 扫描期间的入世界/登录/同步与追踪只按连接记一次：重复事件不能每 tick 堆积，玩家和实体目标各自去重。
     */
    private static void checkStartupTrackingQueue() {
        StartupPendingWork queue = new StartupPendingWork();
        Object connection = new Object();
        queue.queueJoinedWorld(connection);
        queue.queueJoinedWorld(connection);
        queue.queueLogin(connection);
        queue.queueLogin(connection);
        queue.queueSyncRequest(connection);
        UUID observed = UUID.fromString("00000000-0000-0000-0000-00000000000a");
        queue.queueTrackedPlayer(connection, observed);
        queue.queueTrackedPlayer(connection, observed);
        queue.queueTrackedEntity(connection, 42, true, false);
        queue.queueTrackedEntity(connection, 42, false, true);
        queue.queueTrackedEntity(connection, 42, true, false);
        check(queue.size() == 1, "13 two entry points collapse into one connection entry");
        StartupWork work = queue.peek(connection);
        check(work != null, "13 connection snapshot exists");
        check(work.joinedWorld && work.loggedIn && work.syncRequested, "13 join/login/sync flags are kept once");
        check(
            work.trackedPlayers.size() == 1 && observed.equals(
                work.trackedPlayers.get(0).playerId),
            "13 repeated tracking of the same player is deduplicated");
        check(work.trackedEntities.size() == 1, "13 repeated tracking of the same entity is deduplicated");
        StartupWork.TrackedEntity trackedEntity = work.trackedEntities.get(0);
        check(trackedEntity.npc && trackedEntity.vehicle, "13 NPC and vehicle resends merge on one target");
    }

    /** 扫描期间的选模只保留最新 intent：旧包不能覆盖新包，同 intent 只允许换贴图。 */
    private static void checkStartupSelection() {
        StartupPendingWork queue = new StartupPendingWork();
        Object connection = new Object();
        queue.queueSelection(connection, 0L, "ysmu:a", "ysmu:a/one");
        queue.queueSelection(connection, 0L, "ysmu:b", "ysmu:b/one");
        check(
            "ysmu:b".equals(
                selectionOf(queue, connection).modelId),
            "13 tokenless selection keeps the last packet");
        queue.queueSelection(connection, 5L, "ysmu:c", "ysmu:c/one", Map.of("setting", 1.0));
        queue.queueSelection(connection, 4L, "ysmu:old", "ysmu:old/one");
        check(selectionOf(queue, connection).intentId == 5L, "13 stale intent cannot replace a newer pending intent");
        check(selectionOf(queue, connection).initialRoaming.equals(Map.of("setting", 1.0)),
            "17 stale startup intent cannot erase the selected roaming snapshot");
        queue.queueSelection(connection, 5L, "ysmu:c", "ysmu:c/two", Map.of("setting", 2.0));
        check(selectionOf(queue, connection).initialRoaming.equals(Map.of("setting", 2.0)),
            "17 coalesced startup texture carries its complete producer baseline");
        check(
            "ysmu:c/two".equals(
                selectionOf(queue, connection).textureId),
            "13 equal intent updates the texture only");
        queue.queueSelection(connection, 5L, "ysmu:other", "ysmu:other/one");
        check(
            "ysmu:c".equals(
                selectionOf(queue, connection).modelId),
            "13 equal intent cannot switch the model");
        queue.queueSelection(connection, 6L, "ysmu:other", "ysmu:other/one");
        check(
            "ysmu:other".equals(
                selectionOf(queue, connection).modelId),
            "13 newer intent wins");
    }

    /**
     * P2-05: only a real selection or authorization reset may publish the NPC/vehicle removal side effect. A plain
     * login or a rejected selection must leave an existing NPC override in place.
     */
    private static void checkSelectionPropagationGate() {
        StartupPendingWork loginQueue = new StartupPendingWork();
        Object loginConnection = new Object();
        loginQueue.queueLogin(loginConnection);
        StartupWork loginWork = loginQueue.peek(loginConnection);
        check(
            loginWork != null && !ServerModelManager.selectionPropagationApplies(loginWork),
            "13 ordinary login keeps an existing NPC override");

        StartupPendingWork rejectedQueue = new StartupPendingWork();
        Object rejectedConnection = new Object();
        rejectedQueue.queueLogin(rejectedConnection);
        rejectedQueue.queueSelection(rejectedConnection, 9L, "ysmu:rejected", "ysmu:rejected/skin");
        StartupWork rejectedWork = rejectedQueue.peek(rejectedConnection);
        check(
            rejectedWork != null && !ServerModelManager.selectionPropagationApplies(rejectedWork),
            "13 a rejected switch keeps an existing NPC override");

        StartupPendingWork appliedQueue = new StartupPendingWork();
        Object appliedConnection = new Object();
        appliedQueue.queueLogin(appliedConnection);
        appliedQueue.queueSelection(appliedConnection, 9L, "ysmu:applied", "ysmu:applied/skin");
        StartupWork appliedWork = appliedQueue.peek(appliedConnection);
        appliedWork.selectionApplied = true;
        check(
            ServerModelManager.selectionPropagationApplies(appliedWork),
            "13 an applied selection publishes the NPC/vehicle side effect");

        StartupPendingWork resetQueue = new StartupPendingWork();
        Object resetConnection = new Object();
        resetQueue.queueLogin(resetConnection);
        StartupWork resetWork = resetQueue.peek(resetConnection);
        resetWork.selectionApplied = true;
        check(
            ServerModelManager.selectionPropagationApplies(resetWork),
            "13 an authorization reset publishes the NPC/vehicle side effect");
    }

    private static StartupWork.Selection selectionOf(StartupPendingWork queue, Object connection) {
        StartupWork work = queue.peek(connection);
        if (work == null || work.selection == null) {
            throw new AssertionError("missing pending selection for connection");
        }
        return work.selection;
    }

    /**
     * 连接身份：同连接重生（同一 handler、新实例）解析到新实例；退出后同 UUID 的新连接是另一条记录，
     * 既不能继承旧回调，也不会丢掉重生前积压的登录任务（它仍属于原 handler）。
     */
    private static void checkStartupConnectionIdentity() {
        Object connection = new Object();
        Object otherConnection = new Object();
        FakePlayer respawned = new FakePlayer(connection, "respawned");
        FakePlayer reconnect = new FakePlayer(otherConnection, "reconnect");
        List<FakePlayer> online = List.of(respawned, reconnect);
        check(
            ServerModelManager.resolveByConnection(online, connection, player -> player.connection) == respawned,
            "13 same handler resolves to the respawned instance");
        check(
            ServerModelManager.resolveByConnection(online, new Object(), player -> player.connection) == null,
            "13 a connection that is gone does not resolve");
        check(
            ServerModelManager.resolveByConnection(List.of(respawned), otherConnection, player -> player.connection)
                == null,
            "13 the same UUID on a new connection does not inherit the old handler");

        StartupPendingWork queue = new StartupPendingWork();
        UUID observed = UUID.fromString("00000000-0000-0000-0000-00000000000b");
        queue.queueLogin(connection);
        queue.queueLogin(otherConnection);
        check(queue.size() == 2, "13 a reconnect with the same UUID is a separate connection record");
        queue.queueTrackedPlayer(connection, observed);
        queue.remove(connection);
        queue.queueLogin(otherConnection);
        List<StartupWork> works = queue.drain();
        check(
            works.size() == 1 && works.get(0).connection == otherConnection,
            "13 logout drops the old connection and the same UUID reconnect starts clean");
        check(works.get(0).trackedPlayers.isEmpty(), "13 the reconnect cannot inherit the old tracking queue");
    }

    /**
     * 发布后补发：选择先于模型信息/授权/同步；已退出（解析不到）的连接不消费；一个连接抛错不阻断其它连接。
     */
    private static void checkStartupReplay() {
        StartupPendingWork queue = new StartupPendingWork();
        Object live = new Object();
        Object gone = new Object();
        queue.queueJoinedWorld(live);
        queue.queueLogin(live);
        queue.queueSelection(live, 9L, "ysmu:settled", "ysmu:settled/skin");
        queue.queueTrackedPlayer(live, UUID.fromString("00000000-0000-0000-0000-00000000000c"));
        queue.queueTrackedEntity(live, 7, true, true);
        queue.queueLogin(gone);
        FakePlayer online = new FakePlayer(live, "online");

        List<String> log = new ArrayList<>();
        int replayed = ServerModelManager.replayStartupWork(queue.drain(), connection -> connection == live ? online : null,
            (player, work) -> log.add("selection@" + player.name + ":" + work.selection.modelId), (player, work) -> {
                for (ReplayStep step : work.replayPlan()) {
                    log.add(step.name() + "@" + player.name);
                }
            });
        check(replayed == 1, "13 only connections that still resolve are replayed");
        List<String> expected = List.of(
            "selection@online:ysmu:settled",
            "GRANTS@online",
            "NPC_DATA@online",
            "SYNC_REQUEST@online",
            "JOIN_WORLD@online",
            "TRACKED_MODEL_INFO@online",
            "TRACKED_ENTITIES@online",
            "ROAMING_FULL@online",
            "CLEAR_DIRTY@online");
        check(log.equals(expected), "grant and catalog precede self selection and roaming (" + log + ")");

        StartupPendingWork failing = new StartupPendingWork();
        Object first = new Object();
        Object second = new Object();
        failing.queueLogin(first);
        failing.queueLogin(second);
        AtomicBoolean secondRan = new AtomicBoolean();
        int continued = ServerModelManager.replayStartupWork(
            failing.drain(),
            connection -> connection,
            (player, work) -> {},
            (player, work) -> {
                if (player == first) {
                    throw new IllegalStateException("boom");
                }
                secondRan.set(true);
            });
        check(continued == 1 && secondRan.get(), "13 one failing connection does not stop the others");

        StartupPendingWork badSelection = new StartupPendingWork();
        Object bad = new Object();
        badSelection.queueSelection(bad, 1L, "ysmu:bad", "ysmu:bad/one");
        AtomicBoolean replayAfterBadSelection = new AtomicBoolean();
        int badReplayed = ServerModelManager.replayStartupWork(
            badSelection.drain(),
            connection -> connection,
            (player, work) -> {
                throw new IllegalArgumentException("malformed model id");
            },
            (player, work) -> replayAfterBadSelection.set(true));
        check(
            badReplayed == 1 && replayAfterBadSelection.get(),
            "13 a rejected queued selection does not skip the connection replay");
    }

    /**
     * P1-06: with two or more connections observing each other, the global replay must settle every selection and
     * authorization result before any model info is published. Each phase runs once for every applicable connection;
     * CLEANUP is last and only covers connections whose own state was published.
     */
    private static void checkGlobalStartupReplay() {
        check(
            ServerModelManager.phaseOf(ReplayStep.JOIN_WORLD) == ReplayPhase.SELF_STATE
                && ServerModelManager.phaseOf(ReplayStep.TRACKED_MODEL_INFO) == ReplayPhase.TRACKED_STATE,
            "13 self info runs before tracked model info");
        check(
            ServerModelManager.phaseOf(ReplayStep.TRACKED_ENTITIES) == ReplayPhase.WORLD_STATE
                && ServerModelManager.phaseOf(ReplayStep.ROAMING_FULL) == ReplayPhase.WORLD_STATE,
            "13 NPC/vehicle and roaming FULL share the world-state phase");
        check(
            ServerModelManager.phaseOf(ReplayStep.GRANTS) == ReplayPhase.AUTHORITY
                && ServerModelManager.phaseOf(ReplayStep.NPC_DATA) == ReplayPhase.AUTHORITY
                && ServerModelManager.phaseOf(ReplayStep.SYNC_REQUEST) == ReplayPhase.AUTHORITY,
            "13 grants and the sync request share the authority phase");
        check(
            ServerModelManager.phaseOf(ReplayStep.CLEAR_DIRTY) == ReplayPhase.CLEANUP
                && ReplayPhase.CLEANUP.ordinal() == ReplayPhase.values().length - 1,
            "13 CLEAR_DIRTY is the final global phase");

        StartupPendingWork queue = new StartupPendingWork();
        Object connectionA = new Object();
        Object connectionB = new Object();
        Object connectionC = new Object();
        Object loggedOut = new Object();
        UUID idA = new UUID(0, 0xA);
        UUID idB = new UUID(0, 0xB);
        UUID idC = new UUID(0, 0xC);
        FakePlayer a = new FakePlayer(connectionA, "a", idA);
        FakePlayer b = new FakePlayer(connectionB, "b", idB);
        FakePlayer c = new FakePlayer(connectionC, "c", idC);
        queue.queueJoinedWorld(connectionA);
        queue.queueLogin(connectionA);
        queue.queueSelection(connectionA, 9L, "ysmu:settled", "ysmu:settled/skin");
        queue.queueTrackedPlayer(connectionA, idB);
        queue.queueTrackedEntity(connectionA, 42, true, true);
        queue.queueJoinedWorld(connectionB);
        queue.queueLogin(connectionB);
        queue.queueSelection(connectionB, 9L, "ysmu:settled", "ysmu:settled/skin");
        queue.queueTrackedPlayer(connectionB, idA);
        queue.queueLogin(connectionC);
        queue.queueSyncRequest(connectionC);
        queue.queueLogin(loggedOut);

        Map<Object, FakePlayer> online = new IdentityHashMap<>();
        online.put(connectionA, a);
        online.put(connectionB, b);
        online.put(connectionC, c);

        Set<UUID> applied = new HashSet<>();
        List<String> log = new ArrayList<>();
        List<Integer> appliedAtPrepare = new ArrayList<>();
        Map<String, Boolean> peerAppliedAtTracking = new LinkedHashMap<>();
        int completed = ServerModelManager.replayStartupWorkStaged(queue.drain(), online::get, (player, work) -> {
            applied.add(player.id);
            log.add("SELECT@" + player.name);
        }, (phase, player, work) -> {
            if (phase == ReplayPhase.PREPARE) {
                appliedAtPrepare.add(applied.size());
            }
            if (phase == ReplayPhase.TRACKED_STATE) {
                for (StartupWork.TrackedPlayer tracked : work.trackedPlayers) {
                    peerAppliedAtTracking.put(
                        player.name + "->" + tracked.playerId,
                        applied.contains(tracked.playerId));
                }
            }
            log.add(phase.name() + "@" + player.name);
        });

        check(completed == 3, "13 the global replay completes every resolved connection");
        check(
            appliedAtPrepare.size() == 3 && appliedAtPrepare.stream()
                .allMatch(size -> size == 2),
            "13 every peer selection is applied before the first PREPARE (" + appliedAtPrepare + ")");
        check(
            peerAppliedAtTracking.size() == 2 && peerAppliedAtTracking.values()
                .stream()
                .allMatch(Boolean::booleanValue),
            "13 TRACKED_MODEL_INFO sees the tracked peer's selection applied (" + peerAppliedAtTracking + ")");
        check(firstPhaseIndex(log) == 2, "13 both queued selections precede every replay phase");
        check(log.stream().noneMatch(entry -> entry.endsWith("@loggedOut")), "13 a logged-out connection is not replayed");
        checkPhaseOrder(log);
        check(countPrefix(log, "PREPARE@") == 3, "13 PREPARE runs once per resolved connection");
        check(countPrefix(log, "SELF_STATE@") == 3, "admission also covers login without a queued join");
        check(log.indexOf("AUTHORITY@a") < log.indexOf("SELF_STATE@a"), "owner state follows grants and catalog");
        check(countPrefix(log, "TRACKED_STATE@") == 2, "13 TRACKED_STATE runs once per tracking connection");
        check(countPrefix(log, "WORLD_STATE@") == 3, "13 WORLD_STATE covers roaming and tracked entities");
        check(countPrefix(log, "AUTHORITY@") == 3, "13 AUTHORITY covers every logged-in or sync-requested connection");
        Set<String> cleanup = new HashSet<>();
        for (String entry : log) {
            if (entry.startsWith("CLEANUP@")) {
                cleanup.add(entry);
            }
        }
        check(
            cleanup.equals(Set.of("CLEANUP@a", "CLEANUP@b", "CLEANUP@c")),
            "13 CLEANUP only clears connections whose own state was published (" + cleanup + ")");
    }

    private static void checkGlobalReplayFailureIsolation() {
        StartupPendingWork queue = new StartupPendingWork();
        Object firstConnection = new Object();
        Object secondConnection = new Object();
        Object thirdConnection = new Object();
        FakePlayer first = new FakePlayer(firstConnection, "first", new UUID(0, 0x11));
        FakePlayer second = new FakePlayer(secondConnection, "second", new UUID(0, 0x12));
        FakePlayer third = new FakePlayer(thirdConnection, "third", new UUID(0, 0x13));
        queue.queueJoinedWorld(firstConnection);
        queue.queueLogin(firstConnection);
        queue.queueJoinedWorld(secondConnection);
        queue.queueLogin(secondConnection);
        queue.queueJoinedWorld(thirdConnection);
        queue.queueLogin(thirdConnection);
        Map<Object, FakePlayer> online = new IdentityHashMap<>();
        online.put(firstConnection, first);
        online.put(secondConnection, second);
        online.put(thirdConnection, third);

        List<String> log = new ArrayList<>();
        int completed = ServerModelManager.replayStartupWorkStaged(queue.drain(), online::get, (player, work) -> {},
            (phase, player, work) -> {
                log.add(phase.name() + "@" + player.name);
                if (player == first && phase == ReplayPhase.SELF_STATE) {
                    throw new IllegalStateException("boom");
                }
            });
        check(completed == 2, "13 a failed connection is not counted as completed");
        check(
            log.contains("AUTHORITY@first") && !log.contains("WORLD_STATE@first"),
            "13 a connection that fails in SELF_STATE skips its later phases");
        check(
            !log.contains("CLEANUP@first"),
            "13 a connection that never published its own state is not cleaned");
        check(
            log.contains("CLEANUP@second") && log.contains("CLEANUP@third"),
            "13 other connections still finish every phase");

        StartupPendingWork respawnQueue = new StartupPendingWork();
        Object connection = new Object();
        respawnQueue.queueLogin(connection);
        FakePlayer respawned = new FakePlayer(connection, "respawned", new UUID(0, 0x21));
        List<FakePlayer> seen = new ArrayList<>();
        int replayed = ServerModelManager.replayStartupWorkStaged(
            respawnQueue.drain(),
            key -> respawned,
            (player, work) -> seen.add(player),
            (phase, player, work) -> seen.add(player));
        check(
            replayed == 1 && !seen.isEmpty()
                && seen.stream()
                    .allMatch(player -> player == respawned),
            "13 the replay uses the instance resolved for the connection, not a captured one");

        StartupPendingWork exitedQueue = new StartupPendingWork();
        exitedQueue.queueLogin(new Object());
        AtomicBoolean exitedRan = new AtomicBoolean();
        int exited = ServerModelManager.replayStartupWorkStaged(
            exitedQueue.drain(),
            key -> null,
            (player, work) -> exitedRan.set(true),
            (phase, player, work) -> exitedRan.set(true));
        check(exited == 0 && !exitedRan.get(), "13 a connection that no longer resolves is never consumed");
    }

    /** Index of the first non-selection entry, i.e. where the global phase log starts. */
    private static int firstPhaseIndex(List<String> log) {
        for (int i = 0; i < log.size(); i++) {
            if (!log.get(i)
                .startsWith("SELECT@")) {
                return i;
            }
        }
        return -1;
    }

    private static long countPrefix(List<String> log, String prefix) {
        return log.stream()
            .filter(entry -> entry.startsWith(prefix))
            .count();
    }

    /** Phases are monotonic, never repeat after a later phase started, and CLEANUP is the suffix. */
    private static void checkPhaseOrder(List<String> log) {
        int lastOrdinal = -1;
        boolean cleanupStarted = false;
        for (String entry : log) {
            if (entry.startsWith("SELECT@")) {
                continue;
            }
            int separator = entry.indexOf('@');
            ReplayPhase phase = ReplayPhase.valueOf(entry.substring(0, separator));
            check(phase.ordinal() >= lastOrdinal, "13 global replay phase order is monotonic (" + entry + ")");
            lastOrdinal = phase.ordinal();
            if (phase == ReplayPhase.CLEANUP) {
                cleanupStarted = true;
            } else {
                check(!cleanupStarted, "13 CLEANUP is the final global phase (" + entry + ")");
            }
        }
        check(lastOrdinal == ReplayPhase.CLEANUP.ordinal(), "13 CLEANUP actually runs last");
    }

    /** Minimal stand-in for an online player: the connection helpers only read the handler identity. */
    private static final class FakePlayer {

        final Object connection;
        final String name;
        final UUID id;

        FakePlayer(Object connection, String name) {
            this(connection, name, UUID.randomUUID());
        }

        FakePlayer(Object connection, String name, UUID id) {
            this.connection = connection;
            this.name = name;
            this.id = id;
        }
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) {
            return;
        }
        List<Path> paths;
        try (Stream<Path> stream = Files.walk(root)) {
            paths = stream.sorted((a, b) -> b.getNameCount() - a.getNameCount())
                .toList();
        }
        for (Path path : paths) {
            Files.deleteIfExists(path);
        }
    }

    private static void copyTree(Path source, Path target) throws Exception {
        List<Path> paths;
        try (Stream<Path> stream = Files.walk(source)) {
            paths = stream.toList();
        }
        for (Path path : paths) {
            Path destination = target.resolve(source.relativize(path)
                .toString());
            if (Files.isDirectory(path)) {
                Files.createDirectories(destination);
            } else {
                Files.createDirectories(destination.getParent());
                Files.copy(path, destination);
            }
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
