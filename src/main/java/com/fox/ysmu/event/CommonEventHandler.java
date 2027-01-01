package com.fox.ysmu.event;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntPredicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityTracker;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.world.WorldServer;
import net.minecraftforge.event.entity.EntityEvent;
import net.minecraftforge.event.entity.EntityJoinWorldEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.world.WorldEvent;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.ModelGuiApi;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime;
import com.fox.ysmu.client.animation.controller.ProjectileTimelineRuntime;
import com.fox.ysmu.client.animation.controller.VehicleControllerRuntime;
import com.fox.ysmu.client.audio.YSMSoundManager;
import com.fox.ysmu.client.particle.CustomParticleManager;
import com.fox.ysmu.command.CacheCommand;
import com.fox.ysmu.compat.LocalAssetProvider;
import com.fox.ysmu.data.EntityClips;
import com.fox.ysmu.data.EntityModelData;
import com.fox.ysmu.data.NPCData;
import com.fox.ysmu.data.PlayerMotionState;
import com.fox.ysmu.eep.ExtendedAuthModels;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.eep.ExtendedRoamingVariables;
import com.fox.ysmu.eep.ExtendedStarModels;
import com.fox.ysmu.model.ModelExportService;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.ServerModelManager.ReplayPhase;
import com.fox.ysmu.model.ServerModelManager.ReplayStep;
import com.fox.ysmu.model.ServerModelManager.StartupWork;
import com.fox.ysmu.model.ServerPreviews;
import com.fox.ysmu.model.ServerSelectionService;
import com.fox.ysmu.model.upload.ServerModelUploadManager;
import com.fox.ysmu.network.ModelGrantSync;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.S2CRoamingState;
import com.fox.ysmu.network.message.S2CVehicleModelState;
import com.fox.ysmu.network.message.SetModelAndTexture;
import com.fox.ysmu.network.message.SyncModelInfo;
import com.fox.ysmu.network.message.SyncNpcDataMessage;
import com.fox.ysmu.network.message.SyncPlayerMotionState;
import com.fox.ysmu.network.message.SyncStarModels;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor;
import com.fox.ysmu.network.sync.ServerMxcTransfers;
import com.fox.ysmu.util.ResourceDiagnostics;
import com.gtnewhorizon.gtnhlib.eventbus.EventBusSubscriber;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent.PlayerLoggedInEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent.PlayerLoggedOutEvent;
import cpw.mods.fml.common.gameevent.TickEvent;

@EventBusSubscriber
public class CommonEventHandler {

    /**
     * Last {@link SyncPlayerMotionState} state sent per player, so the per-tick check only broadcasts on a change.
     * <p>
     * The value packs all three synchronised facts - flags, food level and experience level - because the packet
     * carries all three: keeping only the byte flags would leave a food/experience change unsent until a movement flag
     * happened to change too. Layout of the key: bits 0-7 flags, 8-15 food level, 32-63 experience level
     * ({@link #motionStateKey(EntityPlayer)}).
     */
    private static final Map<UUID, Long> LAST_MOTION_STATES = new HashMap<>();

    @SubscribeEvent
    public static void onPlayerLoggedIn(PlayerLoggedInEvent event) {
        if (event.player == null) {
            return;
        }
        if (event.player instanceof EntityPlayerMP serverPlayer && ServerModelManager.isStartupReloading()) {
            ensureStartupReplayHook();
            // Queued by connection: a respawn before publication runs this on the new instance, a reconnect gets a
            // new connection and cannot inherit it. A false answer means publication won the race, so run now.
            if (ServerModelManager.deferStartupLogin(serverPlayer)) {
                return;
            }
        }
        finishPlayerLogin(event.player);
    }

    private static void finishPlayerLogin(EntityPlayer player) {
        // The FML login event precedes the business handshake. NPC and scan notices do not own a model session.
        syncNpcModels(player);
        sendModelLoadReadyMessage(player);
    }

    /** docs/architecture/network/player-state.md:36-44. Called on the server thread after ACTIVE admission. */
    public static void onModelSessionActivated(EntityPlayerMP player) {
        if (!ModelSession.active(player)) return;
        if (ServerModelManager.isStartupReloading()) {
            ensureStartupReplayHook();
            if (ServerModelManager.deferStartupLogin(player)) return;
        }
        ModelGrantSync.send(player);
        requestModelSync(player);
        S2CRoamingState.forgetBaseline(player.getUniqueID());
        boolean applied = SetModelAndTexture.restoreSelection(player, true);
        // FML may have fired StartTracking while the subject was still pending. Publish the settled appearance
        // to that audience as well as the owner, even when the saved choice was already valid.
        ExtendedModelInfo info = ExtendedModelInfo.get(player);
        if (info != null) info.setDirty(true);
        broadcastDirtyModelInfo(player);
        syncStarModels(player);
        if (applied) SetModelAndTexture.publishSelectionPropagation(player, true);
        else S2CRoamingState.broadcastFull(player);
        // docs/architecture/network/player-state.md:76-87. StartTracking may have fired before this
        // viewer was admitted. Ask the world's current tracker instead of remembering stale entity ids.
        if (player.worldObj instanceof WorldServer world) {
            for (Object candidate : world.playerEntities) {
                if (!(candidate instanceof EntityPlayerMP subject) || subject == player
                    || !isStillTracked(player, subject)) continue;
                syncTrackedPlayerMotionState(player, subject);
                if (!ModelSession.pending(subject)) {
                    syncTrackedPlayerModelInfo(player, subject);
                    S2CRoamingState.sendFullTo(player, subject);
                }
            }
        }
    }

    /**
     * SHOW_MODEL_LOAD_CHAT（行 46）的服务端半边：登录时报告服务端模型缓存的构建耗时。
     * <p>
     * 参考分支 event/CommonEventHandler.java:36-44 读 ServerModelManager.LAST_LOAD_TIME_MS，同一个接缝。与
     * /ysm reload 那条消息不同：这条只有耗时，没有跳过计数（参考的注释也是这么说的）。两处按本仓/1.7.10 改写：
     * 语言串只能用 %s（ChatComponentTranslation.java:121-124 对其它的格式串直接抛
     * ChatComponentTranslationFormatException），所以耗时先格式化再传；开关默认关闭，所以默认不会每个玩家登录都刷一条。
     */
    private static void sendModelLoadReadyMessage(EntityPlayer player) {
        long loadTimeMs = ServerModelManager.LAST_LOAD_TIME_MS;
        if (loadTimeMs > 0 && Config.SHOW_MODEL_LOAD_CHAT) {
            player.addChatMessage(
                new ChatComponentTranslation(
                    "message.yes_steve_model.model.reload.ready",
                    String.format(Locale.ROOT, "%.2f", (double) loadTimeMs)));
        }
    }

    @SubscribeEvent
    public static void onLivingDeath(LivingDeathEvent event) {
        if (event.entity != null && event.entity.worldObj != null && !event.entity.worldObj.isRemote) {
            NPCData.remove(event.entity);
        }
    }

    @SubscribeEvent
    public static void onWorldUnload(WorldEvent.Unload event) {
        // CU-10: 任何维度的世界卸载都清理这些按实体挂着的瞬时状态：NPC 模型覆盖、宿主推送的动画剪辑、
        // 拾取器授权。原来只处理 dimensionId == 0，于是"在下界/末地退出服务器或存档"不会清理，
        // 而 1.7.10 的 entityId 跨服务器可复现，旧条目可能套到新会话里 id 相同的实体上。
        if (event.world != null && event.world.provider != null) {
            NPCData.clear();
            EntityClips.clear();
            ModelGuiApi.clearAllSelectionGrants();
        }
        // 客户端世界卸载：上一份世界遗留的音效音源与"控制器→音效"归属表、弹射物/载具控制器状态与时间线、
        // 自定义粒子都要清掉，否则它们会跟着进下一个世界（SOURCE CommonEventHandler.java:87-93，
        // 上游按"实体离开世界"逐个 reset）。1.7.10 没有实体离开事件，世界卸载是可用边界；这些表的键都是
        // entityId，而 entityId 在下一个世界会从同一数字段重新分配，因此不清理会被无关实体读到。
        // 注意这里清的是**播放状态**，不是按模型登记的音效表：换维度在客户端就是一次世界卸载
        // （NetHandlerPlayClient.handleRespawn:988-1000 → Minecraft.loadWorld:2249-2253 post WorldEvent.Unload），
        // 而音效登记的生命周期是连接（只由模型同步写入，换维度不会再同步），在这里一并清掉会让本会话余下的
        // 模型音效永久静音，且 playSound 对无命名空间的音效名是静默返回——即"没有日志、换个维度就再也听不到"。
        // 上游同样只退役这个世界的 animatable（EntityLoadEvent.java:63-74），音效资源挂在渲染目标上不动。
        // 详见 YSMSoundManager#stopLevelPlayback。
        if (event.world != null && event.world.isRemote) {
            // ModelScreen.java:87-93. Observe unloaded levels until the final strong reference goes away.
            if (event.world.provider != null) {
                ResourceDiagnostics.track(
                    ResourceDiagnostics.Kind.CLIENT_LEVEL,
                    event.world,
                    "client level " + event.world.provider.dimensionId);
            }
            YSMSoundManager.stopLevelPlayback();
            ProjectileControllerRuntime.clear();
            ProjectileTimelineRuntime.clear();
            VehicleControllerRuntime.clear();
            CustomParticleManager.clear();
        }
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            // 高版本资源健康检查：配置了路径但加载失败时在 chat 提醒玩家（幂等，成本极低）
            LocalAssetProvider.warnIfMisconfigured();
            CustomParticleManager.tick();
            pruneDepartedClientEntityState();
        }
    }

    /**
     * D-A1: trims {@link EntityClips} the same way {@link #onServerTick} trims {@link NPCData}.
     * <p>
     * The clip table is written on the client by a host mod through {@code api/EntityAnimationApi} and is keyed by
     * tracked entity id; a clip pushed for an entity that later despawns is unreachable but its entry is never
     * removed, so a long session would keep one entry per maid/entity that ever played one. {@link EntityClips} has
     * carried {@code retainAll} for this since it was written - this is the call site that was missing. A TTL alone
     * cannot be used (a host that pushes once per clip change would lose a still-valid clip), which is why the
     * predicate is "the entity still exists in the client's current world" and the grace only protects a freshly
     * pushed entry. The table and its touch map are concurrent, so pruning from the client tick is the same kind of
     * write the host already does; a disconnect or world change clears the whole table separately
     * ({@code ClientEventHandler#clearClientRuntimeState}, {@link #onWorldUnload} client branch).
     */
    private static void pruneDepartedClientEntityState() {
        if (++clientClipPruneTicker < 1200) {
            return;
        }
        clientClipPruneTicker = 0;
        WorldClient world = Minecraft.getMinecraft().theWorld;
        if (world == null) {
            // Nothing to test against; the table belongs to the connection that owns it and that connection's end
            // clears it (see the javadoc above), so an absent world is not a reason to drop every clip.
            return;
        }
        EntityClips
            .retainAll(System.currentTimeMillis(), id -> world.getEntityByID(id) != null, ENTITY_STATE_GRACE_MILLIS);
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(PlayerLoggedOutEvent event) {
        if (event.player instanceof EntityPlayerMP) {
            LAST_MOTION_STATES.remove(event.player.getUniqueID());
            // A connection that ends must not leave startup work behind: the next connection for the same UUID has
            // its own handler and must perform login fresh (review 13 P2).
            ServerModelManager.forgetStartupWork((EntityPlayerMP) event.player);
            ServerPreviews.disconnected((EntityPlayerMP) event.player);
            ServerMxcTransfers.disconnect((EntityPlayerMP) event.player);
            ServerModelTransferExecutor.disconnect((EntityPlayerMP) event.player);
            // phase78: the roaming FULL baseline is connection-scoped (upstream ServerModelSession), so a relog must
            // not inherit the DELTA eligibility of the session that just ended.
            S2CRoamingState.forgetBaseline(event.player.getUniqueID());
            OpenYsmModelSyncServer.clear(event.player.getUniqueID());
            // phase55: the "client runs YSMU" handshake record and any half-received /ysm upload belong to the
            // session that just ended; a relog has to perform a fresh handshake before it can upload again.
            ServerModelUploadManager.forgetPlayer(event.player.getUniqueID());
            // The /ysm sync rate limit is per session, not per UUID for the lifetime of the server: the reference
            // drops a player's cooldown from this same logout handler
            // (network/sync/OpenYsmModelSyncServer.java:112-117 is the method, called from its CommonEventHandler), so
            // a relog does not inherit the cooldown of the session that ended.
            OpenYsmModelSyncServer.clearResyncCooldown(event.player.getUniqueID());
            ModelGuiApi.clearSelectionGrants(event.player);
        }
    }

    @SubscribeEvent
    public static void onEntityConstructing(EntityEvent.EntityConstructing event) {
        if (event.entity instanceof EntityPlayer player) {
            registerPlayerProperties(player);
        }
    }

    /**
     * Copies the EEP data into the clone <b>only</b> when the clone came from a death, which is exactly the case
     * 1.7.10 leaves uncopied.
     * <p>
     * Measured against the platform rather than assumed:
     * <ul>
     * <li><b>Death / respawn</b> - {@code ServerConfigurationManager.respawnPlayer} constructs a new
     * {@code EntityPlayerMP} and calls {@code EntityPlayer.clonePlayer(player, false)}
     * ({@code ServerConfigurationManager.java:482-484}); {@code clonePlayer} copies
     * {@code extendedProperties} only when its second argument is true ({@code EntityPlayer.java:2262-2277}), so the
     * new player keeps the fresh instances {@code EntityConstructing} registered and the data has to be copied
     * here. Forge posts this event with {@code wasDeath == true} at the end of that method
     * ({@code EntityPlayer.java:2300}), so this is the one branch that needs the copy.</li>
     * <li><b>Dimension travel is not a clone</b> - {@code transferPlayerToDimension} moves the <em>same</em>
     * {@code EntityPlayerMP} to the other world ({@code ServerConfigurationManager.java:533-556} calls
     * {@code transferEntityToWorld}), so the EEP instances travel with the entity and no copy is due. Copying here
     * would instead overwrite the live instances with a stale snapshot.</li>
     * <li><b>End-portal respawn</b> - {@code clonePlayer(player, true)} copies the whole
     * {@code extendedProperties} map and re-inits each instance for the new player
     * ({@code EntityPlayer.java:2274-2277}), so the data already moved and this event arrives with
     * {@code wasDeath == false}.</li>
     * </ul>
     */
    @SubscribeEvent
    public static void onPlayerClone(PlayerEvent.Clone event) {
        if (event.wasDeath) {
            copyPlayerProperties(event.original, event.entityPlayer);
        }
        // ServerConfigurationManager.respawnPlayer always joins the replacement after cloning. Only that
        // join (or its startup replay) owns publication, after the new instance's selection has settled.
        if (event.entityPlayer instanceof EntityPlayerMP serverPlayer) {
            S2CRoamingState.forgetBaseline(serverPlayer.getUniqueID());
        }
    }

    @SubscribeEvent
    public static void onStartTracking(PlayerEvent.StartTracking event) {
        EntityPlayer trackingPlayer = event.entityPlayer;
        Entity trackedTarget = event.target;
        boolean startupWaiting = trackingPlayer instanceof EntityPlayerMP && ServerModelManager.isStartupReloading();
        if (startupWaiting) {
            ensureStartupReplayHook();
        }
        if (trackedTarget instanceof EntityPlayer trackPlayer) {
            // Motion has no catalog dependency, so every tracking start keeps the ordinary synchronisation even
            // while the startup scan is running. Only the model/roaming half waits (review 13 P1).
            syncTrackedPlayerMotionState(trackingPlayer, trackPlayer);
            if (!startupWaiting || !(trackingPlayer instanceof EntityPlayerMP tracker)
                || !(trackPlayer instanceof EntityPlayerMP tracked)
                || !ServerModelManager.deferStartupPlayerTracking(tracker, tracked)) {
                syncTrackedPlayerModelInfo(trackingPlayer, trackPlayer);
                // phase78 评审 RB-4a：新观察者必须拿到被观察玩家当前模型的 roaming 全量。服务端换模型时先广播 FULL、
                // 观察端的 EEP 随后才由 dirty SyncModelInfo 更新，所以那条 FULL 在观察端会因为"key != 当前模型"被门控
                // 丢弃；新进入视野的客户端则根本没有补发点，只能等被观察玩家的 30 s 周期 FULL（对方低带宽时永远不补）。
                // 上游在开始追踪实体时补发该实体的当前状态（event/CapabilityEvent.java:144-158；服务端驱动属性 tracker
                // 也在 tracking start 推当前值），所以这里对 subject 补发一次只给 tracker 的 FULL（不动 tracker 自己的
                // DELTA baseline）。SendModelInfo 之类的模型状态先发，roaming FULL 后到，观察端按同一顺序应用。
                if (trackingPlayer instanceof EntityPlayerMP viewer && trackPlayer instanceof EntityPlayerMP subject
                    && !ModelSession.pending(subject)) {
                    S2CRoamingState.sendFullTo(viewer, subject);
                }
            }
        } else if (trackingPlayer instanceof EntityPlayerMP viewer && NPCData.contains(trackedTarget)) {
            // A player who was out of range when the override was broadcast still needs it when their client
            // starts tracking the entity, otherwise it only applies on the next login.
            if (!startupWaiting || !ServerModelManager.deferStartupEntityTracking(viewer, trackedTarget, true, false)) {
                EntityModelData data = NPCData.getData(trackedTarget);
                if (data != null) {
                    NetworkHandler
                        .sendNpcData(viewer, trackedTarget.getEntityId(), data.getModelId(), data.getTextureId());
                }
            }
        }
        // The same gap exists for vehicles, and upstream closes it on this very event
        // (event/CapabilityEvent.java:152-159): the state is broadcast when the owner mounts, which is before this
        // client could see the vehicle, so a late tracker is resent it here.
        if (trackingPlayer instanceof EntityPlayerMP vehicleViewer) {
            if (!startupWaiting
                || !ServerModelManager.deferStartupEntityTracking(vehicleViewer, trackedTarget, false, true)) {
                S2CVehicleModelState.resendTo(vehicleViewer, trackedTarget);
            }
        }
    }

    @SubscribeEvent
    public static void onEntityJoinWorld(EntityJoinWorldEvent event) {
        if (!(event.entity instanceof EntityPlayer player)) {
            return;
        }
        if (player instanceof EntityPlayerMP serverPlayer && ServerModelManager.isStartupReloading()) {
            ensureStartupReplayHook();
            if (ServerModelManager.deferStartupJoinWorld(serverPlayer)) {
                return;
            }
        }
        finishEntityJoinWorld(player);
    }

    private static void finishEntityJoinWorld(EntityPlayer player) {
        stopJoinedAnimationState(player);
        if (!(player instanceof EntityPlayerMP serverPlayer) || ModelSession.pending(serverPlayer)) return;
        // A respawn or dimension transfer retains the connection. First login is handled by the handshake.
        boolean applied = SetModelAndTexture.restoreSelection(serverPlayer, true);
        syncJoinedPlayerState(serverPlayer);
        if (applied) SetModelAndTexture.publishSelectionPropagation(serverPlayer, true);
        else if (ModelSession.active(serverPlayer)) S2CRoamingState.broadcastFull(serverPlayer);
    }

    private static int npcPruneTicker;
    /**
     * D-A1: client-side counterpart of {@link #npcPruneTicker} for the host-pushed animation clips. The server does
     * not own that table - it is written by {@code api/EntityAnimationApi} on the client - so it is pruned on the
     * client tick instead.
     */
    private static int clientClipPruneTicker;
    /** phase55: /ysm upload transfers that stopped receiving chunks are dropped after a two-minute TTL. */
    private static int uploadSweepTicker;
    /** Shared by the per-entity override tables: how long an entry survives an entity being outside every world. */
    private static final long ENTITY_STATE_GRACE_MILLIS = 10L * 60L * 1000L;

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return;
        }
        ServerModelManager.tickReloadProgress();
        ModelExportService.tick(server);
        CacheCommand.SERVER.tick();
        // phase55: every 200 ticks (10 s) drop upload accumulators whose client stopped sending; the TTL itself is
        // two minutes, so this only bounds how long a dead accumulator is held.
        if (++uploadSweepTicker >= 200) {
            uploadSweepTicker = 0;
            ServerModelUploadManager.sweepStale(System.currentTimeMillis());
            ServerPreviews.sweep();
        }
        if (++npcPruneTicker < 1200) {
            return;
        }
        npcPruneTicker = 0;
        long now = System.currentTimeMillis();
        // Entity ids are never reused, so a missing entry is only wasted memory; the grace keeps a
        // temporarily chunk-unloaded entity's override from being pruned.
        IntPredicate aliveInAnyWorld = id -> {
            WorldServer[] worlds = server.worldServers;
            if (worlds != null) {
                for (WorldServer world : worlds) {
                    if (world != null && world.getEntityByID(id) != null) {
                        return true;
                    }
                }
            }
            return false;
        };
        NPCData.retainAll(now, aliveInAnyWorld, ENTITY_STATE_GRACE_MILLIS);
    }

    @SubscribeEvent
    public static void onPlayerTick(TickEvent.PlayerTickEvent event) {
        if (shouldHandleServerEndPlayerTick(event)) {
            // Motion keeps flowing during the startup scan; it carries no catalog fact. The model-info drain waits,
            // because publishing it now would expose a selection the catalog has not re-evaluated yet - and the
            // queued per-connection replay sends the settled state instead of letting this tick clear the dirty flag.
            syncDirtyMotionState(event.player);
            if (!ServerModelManager.isStartupReloading()) {
                if (event.player instanceof EntityPlayerMP serverPlayer && !ModelSession.pending(serverPlayer)) {
                    SetModelAndTexture.restoreSelection(serverPlayer, false);
                    broadcastDirtyModelInfo(serverPlayer);
                }
            }
        }
    }

    private static void requestModelSync(EntityPlayer player) {
        ServerModelManager.sendRequestSyncModelMessage(player);
    }

    /**
     * Registers the post-publication replay with {@link ServerModelManager}, which owns the connection-keyed queue.
     * Called from every path that can queue work; the setter is a plain volatile write, so re-registering is a
     * no-op in practice. The model package cannot reference this class directly without inverting the dependency.
     */
    private static void ensureStartupReplayHook() {
        ServerModelManager.setStartupReplayHook(CommonEventHandler::replayStartupWork);
    }

    /**
     * Publishes one connection's settled state after the startup catalog is ready, in the global phase order driven by
     * {@link ServerModelManager#replayStartupWorkStaged}.
     * <p>
     * {@code player} is the instance the server currently holds for this connection, resolved by
     * {@link ServerModelManager#currentPlayerFor(Object)} - not the one captured when the events fired. The pending
     * client selection has already been applied quietly by the caller, so every phase below carries the settled
     * model. Nothing catalog-dependent is sent in {@link ReplayPhase#PREPARE}; model info/FULLs only start in
     * {@link ReplayPhase#SELF_STATE}, {@link ReplayPhase#TRACKED_STATE} and {@link ReplayPhase#WORLD_STATE}, after
     * every connection's selection and authorization result are settled.
     */
    private static void replayStartupWork(ReplayPhase phase, EntityPlayerMP player, StartupWork work) {
        switch (phase) {
            case PREPARE:
                // Quiet: this reset may call applySelection, whose NPC/vehicle/roaming propagation now runs in the
                // world-state phase instead of emitting a FULL before peer selections are settled. A reset is a real
                // selection-side effect, so record it for that phase; an ordinary login is not.
                if (SetModelAndTexture.restoreSelection(player, true)) {
                    work.selectionApplied = true;
                }
                if (work.joinedWorld) {
                    stopJoinedAnimationState(player);
                }
                break;
            case SELF_STATE:
                if ((work.joinedWorld || work.loggedIn) && !ModelSession.pending(player)) {
                    syncJoinedPlayerState(player);
                }
                break;
            case TRACKED_STATE:
                replayTrackedModelInfo(player, work);
                break;
            case WORLD_STATE:
                replayTrackedEntities(player, work);
                replayTrackedRoaming(player, work);
                boolean roamingFull = work.joinedWorld || work.loggedIn
                    || work.selectionApplied
                    || plansStep(work, ReplayStep.ROAMING_FULL);
                if (roamingFull && work.loggedIn) {
                    S2CRoamingState.forgetBaseline(player.getUniqueID());
                }
                if (ServerModelManager.selectionPropagationApplies(work)) {
                    // Only a real selection or authorization reset may remove an NPC override / rewrite the owned
                    // vehicle. An ordinary login/join keeps the existing override and only refreshes the roaming
                    // baseline below.
                    SetModelAndTexture.publishSelectionPropagation(player, true);
                } else if (roamingFull && ModelSession.active(player)) {
                    S2CRoamingState.broadcastFull(player);
                }
                break;
            case AUTHORITY:
                if (work.loggedIn) {
                    if (!ModelSession.pending(player)) ModelGrantSync.send(player);
                    syncNpcModels(player);
                    sendModelLoadReadyMessage(player);
                }
                if (work.loggedIn || work.syncRequested) {
                    requestModelSync(player);
                }
                break;
            case CLEANUP:
                // Every observer that started tracking during the wait was re-sent this player's model info in
                // SELF_STATE/TRACKED_STATE, so the per-tick dirty broadcast would only duplicate it. Only an active
                // player has received its own SyncModelInfo; a connection that failed an earlier phase never reaches
                // here.
                if ((work.joinedWorld || work.loggedIn) && ModelSession.active(player)) {
                    ExtendedModelInfo info = ExtendedModelInfo.get(player);
                    if (info != null) {
                        info.setDirty(false);
                    }
                }
                break;
            default:
                break;
        }
    }

    private static boolean plansStep(StartupWork work, ReplayStep step) {
        return work.replayPlan()
            .contains(step);
    }

    /** Re-sends the model info of every observed player this connection started tracking. */
    private static void replayTrackedModelInfo(EntityPlayerMP tracker, StartupWork work) {
        for (StartupWork.TrackedPlayer tracked : work.trackedPlayers) {
            EntityPlayerMP target = ServerModelManager.currentPlayerByUniqueId(tracked.playerId);
            if (target == null || target == tracker || !isStillTracked(tracker, target)) {
                continue;
            }
            // The original tracking event may predate admission to the model session.
            syncTrackedPlayerMotionState(tracker, target);
            syncTrackedPlayerModelInfo(tracker, target);
        }
    }

    /** Re-sends the roaming FULL of every observed player this connection started tracking (world-state phase). */
    private static void replayTrackedRoaming(EntityPlayerMP tracker, StartupWork work) {
        for (StartupWork.TrackedPlayer tracked : work.trackedPlayers) {
            EntityPlayerMP target = ServerModelManager.currentPlayerByUniqueId(tracked.playerId);
            if (target == null || target == tracker || !isStillTracked(tracker, target)) {
                continue;
            }
            if (!ModelSession.pending(target)) S2CRoamingState.sendFullTo(tracker, target);
        }
    }

    /** Re-sends NPC overrides and vehicle state for the entities this connection started tracking. */
    private static void replayTrackedEntities(EntityPlayerMP tracker, StartupWork work) {
        for (StartupWork.TrackedEntity tracked : work.trackedEntities) {
            Entity target = ServerModelManager.serverEntityById(tracked.entityId);
            if (target == null || !isStillTracked(tracker, target)) {
                continue;
            }
            if (tracked.npc) {
                EntityModelData data = NPCData.getData(target);
                if (data != null) {
                    NetworkHandler.sendNpcData(tracker, target.getEntityId(), data.getModelId(), data.getTextureId());
                }
            }
            if (tracked.vehicle) {
                S2CVehicleModelState.resendTo(tracker, target);
            }
        }
    }

    /**
     * Whether the client still tracks {@code target}. The tracker set is 1.7.10's own distance bookkeeping, so this
     * answers "would this client still accept the message" at replay time instead of assuming the relation from
     * queue time survived. The comparison is by reference because {@code Entity.equals} only compares entity ids.
     */
    private static boolean isStillTracked(EntityPlayerMP tracker, Entity target) {
        if (target.worldObj == null || !(target.worldObj instanceof WorldServer world)) {
            return false;
        }
        EntityTracker entityTracker = world.getEntityTracker();
        for (EntityPlayer candidate : entityTracker.getTrackingPlayers(target)) {
            if (candidate == tracker) {
                return true;
            }
        }
        return false;
    }

    private static void syncNpcModels(EntityPlayer player) {
        if (player instanceof EntityPlayerMP && !NPCData.isEmpty()) {
            NetworkHandler.sendToClientPlayer(new SyncNpcDataMessage(NPCData.snapshot()), player);
        }
    }

    private static void registerPlayerProperties(EntityPlayer player) {
        if (ExtendedModelInfo.get(player) == null) {
            ExtendedModelInfo.register(player);
        }
        if (ExtendedStarModels.get(player) == null) {
            ExtendedStarModels.register(player);
        }
        if (ExtendedRoamingVariables.get(player) == null) {
            ExtendedRoamingVariables.register(player);
        }
        // Forge only calls loadNBTData on an IExtendedEntityProperties that was already registered at
        // EntityConstructing, so a grant table registered lazily is an in-memory table that never persists.
        // `api/ModelAuthorization` reads this one; see `.agent/` task-9 briefing.
        if (ExtendedAuthModels.get(player) == null) {
            ExtendedAuthModels.register(player);
        }
    }

    private static void syncTrackedPlayerMotionState(EntityPlayer trackingPlayer, EntityPlayer trackedPlayer) {
        if (!trackedPlayer.worldObj.isRemote && ModelSession.active(trackingPlayer)) {
            NetworkHandler.sendToClientPlayer(createMotionStateMessage(trackedPlayer), trackingPlayer);
        }
    }

    private static void copyPlayerProperties(EntityPlayer oldPlayer, EntityPlayer newPlayer) {
        ExtendedModelInfo oldModelProps = ExtendedModelInfo.get(oldPlayer);
        ExtendedModelInfo newModelProps = ExtendedModelInfo.get(newPlayer);
        if (oldModelProps != null && newModelProps != null) {
            newModelProps.copyFrom(oldModelProps);
        }

        ExtendedStarModels oldStarProps = ExtendedStarModels.get(oldPlayer);
        ExtendedStarModels newStarProps = ExtendedStarModels.get(newPlayer);
        if (oldStarProps != null && newStarProps != null) {
            newStarProps.copyFrom(oldStarProps);
        }

        ExtendedRoamingVariables oldRoamingProps = ExtendedRoamingVariables.get(oldPlayer);
        ExtendedRoamingVariables newRoamingProps = ExtendedRoamingVariables.get(newPlayer);
        if (oldRoamingProps != null && newRoamingProps != null) {
            newRoamingProps.copyFrom(oldRoamingProps);
        }

        // Dimension travel / respawn clones the player, so the grant table has to travel with it; otherwise a
        // granted player loses their grants on every portal and falls back to the default model.
        ExtendedAuthModels oldAuthProps = ExtendedAuthModels.get(oldPlayer);
        ExtendedAuthModels newAuthProps = ExtendedAuthModels.get(newPlayer);
        if (oldAuthProps != null && newAuthProps != null) {
            newAuthProps.copyFrom(oldAuthProps);
        }
    }

    private static void syncTrackedPlayerModelInfo(EntityPlayer trackingPlayer, EntityPlayer trackedPlayer) {
        if (!ModelSession.active(trackingPlayer) || ModelSession.pending(trackedPlayer)) return;
        ExtendedModelInfo modelInfo = ExtendedModelInfo.get(trackedPlayer);
        if (ServerSelectionService.canPublish(modelInfo)) {
            SyncModelInfo syncMsg = new SyncModelInfo(trackedPlayer.getEntityId(), modelInfo);
            NetworkHandler.sendToClientPlayer(syncMsg, trackingPlayer);
        }
    }

    /**
     * Drops the persisted "play this extra animation" request before a joining player's state is published.
     * <p>
     * Upstream does the same thing on the event that corresponds to this one:
     * {@code event/CapabilityEvent.java:167-175} is its {@code EntityJoinLevelEvent} handler for a
     * {@code ServerPlayer}, and its first model-state action is {@code modelInfoCap.stopAnimation(serverPlayer)}
     * ({@code :173}) before the state is published. The animation is a transient client effect, but this port's
     * {@link ExtendedModelInfo} serialises it into the player's save data along with the selection
     * ({@code eep/ExtendedModelInfo#saveNBTData}), so without this reset a player who logged out (or travelled to
     * another dimension) while an emote was playing would come back with {@code play_animation} still true and every
     * tracking client would replay that emote from the NBT this port syncs. The stop is published by the same
     * {@code SyncModelInfo} that carries the selection, because it marks the EEP dirty and every observer is sent the
     * current state.
     * <p>
     * The reset only exists on the server half of the EEP; a client-side join (single-player client world) has no
     * animation authority and {@code ExtendedModelInfo} there is written by {@code SyncModelInfo}.
     */
    private static void stopJoinedAnimationState(EntityPlayer player) {
        if (!(player instanceof EntityPlayerMP)) {
            return;
        }
        ExtendedModelInfo joined = ExtendedModelInfo.get(player);
        if (joined != null && joined.isPlayAnimation()) {
            joined.stopAnimation();
        }
    }

    private static void syncJoinedPlayerState(EntityPlayer player) {
        if (!ModelSession.active(player)) return;
        // CU-12: 只在服务端发送同步包。客户端的 ExtendedModelInfo.dirty 只写不读
        // （唯一读取点 broadcastDirtyModelInfo 已被 event.side.isServer() 限住），因此客户端不再 markDirty。
        if (player instanceof EntityPlayerMP serverPlayer) {
            ExtendedModelInfo modelInfo = ExtendedModelInfo.get(serverPlayer);
            if (ServerSelectionService.canPublish(modelInfo)) {
                NetworkHandler.sendToClientPlayer(SyncModelInfo.forOwner(serverPlayer, modelInfo), serverPlayer);
            }
        }
        syncStarModels(player);
    }

    private static void syncStarModels(EntityPlayer player) {
        ExtendedStarModels starModels = ExtendedStarModels.get(player);
        if (starModels != null && player instanceof EntityPlayerMP serverPlayer) {
            NetworkHandler.sendToClientPlayer(new SyncStarModels(starModels.getStarModels()), serverPlayer);
        }
    }

    private static boolean shouldHandleServerEndPlayerTick(TickEvent.PlayerTickEvent event) {
        return event.player != null && event.side.isServer() && event.phase == TickEvent.Phase.END;
    }

    private static void broadcastDirtyModelInfo(EntityPlayer player) {
        ExtendedModelInfo eep = ExtendedModelInfo.get(player);
        if (eep == null) return;
        if (eep.isDirty() && !ServerSelectionService.canPublish(eep)) return;
        // CapabilityEvent.java:197-200. The 1.7 tracking snapshot already carries the flag along with the model.
        boolean flagsChanged = eep.consumeFlagsDirty();
        if (eep.isDirty()) {
            SyncModelInfo syncMsg = new SyncModelInfo(player.getEntityId(), eep);
            // ServerModelService.java:284-305,327-338. Only the subject can receive its own binding.
            if (player instanceof EntityPlayerMP serverPlayer) {
                NetworkHandler.sendTrackedState(syncMsg, player, false);
                if (ModelSession.active(serverPlayer))
                    NetworkHandler.sendToClientPlayer(SyncModelInfo.forOwner(serverPlayer, eep), serverPlayer);
            }
            eep.setDirty(false);
        } else if (flagsChanged) {
            NetworkHandler.sendTrackedState(SyncModelInfo.flags(player.getEntityId(), eep.isDisabled()), player, true);
        }
    }

    private static void syncDirtyMotionState(EntityPlayer player) {
        UUID playerId = player.getUniqueID();
        long newState = motionStateKey(player);
        Long oldState = LAST_MOTION_STATES.get(playerId);
        if (oldState == null || oldState != newState) {
            LAST_MOTION_STATES.put(playerId, newState);
            NetworkHandler.sendTrackedState(createMotionStateMessage(player), player, true);
        }
    }

    /**
     * The change-detection key for {@link #LAST_MOTION_STATES}: every fact the packet carries, so a food or
     * experience change alone also produces one update. The clamping here matches the wire encoding
     * ({@code SyncPlayerMotionState.MAX_FOOD_LEVEL}) - if the key used the unclamped value, a modded food level above
     * 255 would look like a change on every tick while the packet would carry the same saturated byte.
     */
    private static long motionStateKey(EntityPlayer player) {
        int foodLevel = Math.clamp(
            player.getFoodStats()
                .getFoodLevel(),
            0,
            SyncPlayerMotionState.MAX_FOOD_LEVEL);
        return ((long) PlayerMotionState.pack(player) & 0xFFL) | ((long) foodLevel << 8)
            | ((long) player.experienceLevel << 32);
    }

    private static SyncPlayerMotionState createMotionStateMessage(EntityPlayer player) {
        return new SyncPlayerMotionState(
            player.getUniqueID(),
            PlayerMotionState.pack(player),
            player.getFoodStats()
                .getFoodLevel(),
            player.experienceLevel);
    }
}
