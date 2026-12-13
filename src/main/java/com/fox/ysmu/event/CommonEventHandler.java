package com.fox.ysmu.event;

import java.util.HashMap;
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
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.WorldServer;
import net.minecraftforge.event.entity.EntityEvent;
import net.minecraftforge.event.entity.EntityJoinWorldEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.world.WorldEvent;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.ModelAuthorization;
import com.fox.ysmu.api.ModelGuiApi;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime;
import com.fox.ysmu.client.animation.controller.ProjectileTimelineRuntime;
import com.fox.ysmu.client.animation.controller.VehicleControllerRuntime;
import com.fox.ysmu.client.audio.YSMSoundManager;
import com.fox.ysmu.client.particle.CustomParticleManager;
import com.fox.ysmu.client.renderer.ArrowProjectileRenderer;
import com.fox.ysmu.compat.LocalAssetProvider;
import com.fox.ysmu.data.EntityClips;
import com.fox.ysmu.data.EntityModelData;
import com.fox.ysmu.data.NPCData;
import com.fox.ysmu.data.PlayerMotionState;
import com.fox.ysmu.data.VehicleModelStates;
import com.fox.ysmu.eep.ExtendedAuthModels;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.eep.ExtendedRoamingVariables;
import com.fox.ysmu.eep.ExtendedStarModels;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.ServerModelManager.ReplayPhase;
import com.fox.ysmu.model.ServerModelManager.ReplayStep;
import com.fox.ysmu.model.ServerModelManager.StartupWork;
import com.fox.ysmu.network.ModelGrantSync;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.S2CRoamingState;
import com.fox.ysmu.network.message.S2CVehicleModelState;
import com.fox.ysmu.network.message.SetModelAndTexture;
import com.fox.ysmu.network.message.SyncModelInfo;
import com.fox.ysmu.network.message.SyncNpcDataMessage;
import com.fox.ysmu.network.message.SyncPlayerMotionState;
import com.fox.ysmu.network.message.SyncStarModels;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;
import com.fox.ysmu.util.ModelIdUtil;
import com.gtnewhorizon.gtnhlib.eventbus.EventBusSubscriber;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.common.network.NetworkRegistry;

@EventBusSubscriber
public class CommonEventHandler {

    /**
     * CU-07: 1.7.10 对玩家实体的追踪半径固定为 512 格（EntityTracker.java:73），
     * 模型变更广播必须用同一半径，否则 64~512 格之间的观察者收不到更新。
     */
    private static final double PLAYER_TRACKING_RANGE = 512.0D;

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
    public static void onPlayerLoggedIn(cpw.mods.fml.common.gameevent.PlayerEvent.PlayerLoggedInEvent event) {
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
        // The persisted selection is re-evaluated before anything is published, so every sync below carries the
        // settled state - the same order the reload path uses (YsmCommand#republishAuthorizationAfterReload resets
        // first, then ModelGrantSync.sendAll).
        resetSelectionIfUnauthorized(player);
        requestModelSync(player);
        // The authorization facts: which models are restricted and what this player may wear. Upstream refreshes
        // them when the player joins the world (event/CapabilityEvent.java:177-178 ->
        // network/forge/SessionProtocolHandler.java:339-341); this port has no session to hold a published
        // catalog, so the packet carries the full state and login is its first sender. The EEP is already
        // attached and read by then (onEntityConstructing / onPlayerClone above), so the grants it publishes are
        // the ones the player's save data holds.
        ModelGrantSync.send(player);
        syncNpcModels(player);
        sendModelLoadReadyMessage(player);
        // phase78：登录是本连接的 roaming baseline 起点。上游在会话接受时发自身 FULL
        // （network/forge/SessionProtocolHandler.java:468-513），客户端据此建立"可以上报 DELTA"的资格；本仓没有
        // 会话层，所以在 EEP 已注册、选择已重估之后显式推一次，并先清掉该 UUID 上一连接留下的 baseline。
        if (player instanceof EntityPlayerMP serverPlayer) {
            S2CRoamingState.forgetBaseline(serverPlayer.getUniqueID());
            S2CRoamingState.broadcastFull(serverPlayer);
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
                new net.minecraft.util.ChatComponentTranslation(
                    "message.yes_steve_model.model.reload.ready",
                    String.format(java.util.Locale.ROOT, "%.2f", (double) loadTimeMs)));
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
            // The vehicle overrides are keyed by entity id for the same reason and have the same hazard the comment
            // above describes, so they go with the NPC ones. Upstream never clears its vehicle capability, but there
            // the entity itself carries it; here a stale entry could be read by an unrelated entity that happens to
            // get the same id in the next session.
            VehicleModelStates.clear();
            EntityClips.clear();
            ModelGuiApi.clearAllSelectionGrants();
        }
        // 客户端世界卸载：上一份世界遗留的音效音源与"控制器→音效"归属表、弹射物/载具控制器状态与时间线、
        // 箭矢落地计时、自定义粒子都要清掉，否则它们会跟着进下一个世界（SOURCE CommonEventHandler.java:87-93，
        // 上游按"实体离开世界"逐个 reset）。1.7.10 没有实体离开事件，世界卸载是可用边界；这些表的键都是
        // entityId，而 entityId 在下一个世界会从同一数字段重新分配，因此不清理会被无关实体读到。
        // 注意这里清的是**播放状态**，不是按模型登记的音效表：换维度在客户端就是一次世界卸载
        // （NetHandlerPlayClient.handleRespawn:988-1000 → Minecraft.loadWorld:2249-2253 post WorldEvent.Unload），
        // 而音效登记的生命周期是连接（只由模型同步写入，换维度不会再同步），在这里一并清掉会让本会话余下的
        // 模型音效永久静音，且 playSound 对无命名空间的音效名是静默返回——即"没有日志、换个维度就再也听不到"。
        // 上游同样只退役这个世界的 animatable（EntityLoadEvent.java:63-74），音效资源挂在渲染目标上不动。
        // 详见 YSMSoundManager#stopLevelPlayback。
        if (event.world != null && event.world.isRemote) {
            YSMSoundManager.stopLevelPlayback();
            ProjectileControllerRuntime.clear();
            ProjectileTimelineRuntime.clear();
            VehicleControllerRuntime.clear();
            ArrowProjectileRenderer.clearGroundTracker();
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
    public static void onPlayerLoggedOut(cpw.mods.fml.common.gameevent.PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.player instanceof EntityPlayerMP) {
            LAST_MOTION_STATES.remove(event.player.getUniqueID());
            // A connection that ends must not leave startup work behind: the next connection for the same UUID has
            // its own handler and must perform login fresh (review 13 P2).
            ServerModelManager.forgetStartupWork((EntityPlayerMP) event.player);
            // phase78: the roaming FULL baseline is connection-scoped (upstream ServerModelSession), so a relog must
            // not inherit the DELTA eligibility of the session that just ended.
            S2CRoamingState.forgetBaseline(event.player.getUniqueID());
            OpenYsmModelSyncServer.clear(event.player.getUniqueID());
            // phase55: the "client runs YSMU" handshake record and any half-received /ysm upload belong to the
            // session that just ended; a relog has to perform a fresh handshake before it can upload again.
            com.fox.ysmu.model.upload.ServerModelUploadManager.forgetPlayer(event.player.getUniqueID());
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
    public static void onPlayerClone(net.minecraftforge.event.entity.player.PlayerEvent.Clone event) {
        if (event.wasDeath) {
            copyPlayerProperties(event.original, event.entityPlayer);
        }
        // phase78: a clone (death respawn, or 1.7.10's copyPlayerProperties-on-true variant) is a new player instance
        // on the same connection. Upstream moves the capability to the clone and re-publishes a FULL state
        // (event/CapabilityEvent.java:124-142,204-229), which restarts the report lifetime; this port has no session,
        // so the same thing is expressed as "drop the old FULL baseline, push a fresh FULL from the copied save data".
        // During the startup window the clone is always followed by an EntityJoinWorldEvent for the same new instance
        // (ServerConfigurationManager.respawnPlayer -> worldserver.spawnEntityInWorld), and that join is queued with
        // the connection; publishing a FULL here would carry the not-yet-re-evaluated selection, so the queued join
        // emits the single FULL after publication instead.
        if (event.entityPlayer instanceof EntityPlayerMP serverPlayer
            && !ServerModelManager.isStartupReloading()) {
            S2CRoamingState.forgetBaseline(serverPlayer.getUniqueID());
            S2CRoamingState.broadcastFull(serverPlayer);
        }
    }

    @SubscribeEvent
    public static void onStartTracking(PlayerEvent.StartTracking event) {
        EntityPlayer trackingPlayer = event.entityPlayer;
        Entity trackedTarget = event.target;
        boolean startupWaiting = trackingPlayer instanceof EntityPlayerMP
            && ServerModelManager.isStartupReloading();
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
                if (trackingPlayer instanceof EntityPlayerMP viewer && trackPlayer instanceof EntityPlayerMP subject) {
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
        // The persisted selection is re-evaluated *here*, before it is published, because for a joining player
        // this event fires before FML's PlayerLoggedInEvent: ServerConfigurationManager reads the player's NBT at
        // :123, calls playerLoggedIn -> worldserver.spawnEntityInWorld at :170 -> :322 (which fires this event),
        // and only then fires PlayerLoggedInEvent at :189. Upstream has the same order on its side - it resets the
        // selection while it accepts the session (SessionProtocolHandler.java:407-420) and publishes the authority
        // only afterwards (:437-440) - so its client never receives a selection the server has already refused.
        // Without this call the SyncModelInfo below would carry the stale selection and the correction would only
        // arrive one player tick later, from broadcastDirtyModelInfo. Server-only by construction: the helper's
        // EntityPlayerMP guard skips the client-side player (EntityClientPlayerMP), so this is a no-op on the
        // client half of a single-player world.
        resetSelectionIfUnauthorized(player);
        stopJoinedAnimationState(player);
        syncJoinedPlayerState(player);
        // phase78: joining a world (login, dimension change, respawn) rebuilds the roaming baseline with a FULL
        // push of the current model's namespace. Upstream publishes an authoritative FULL when the player enters
        // the level and after a clone (event/CapabilityEvent.java:144-174,204-229); the EEP is already present
        // here (EntityConstructing/onPlayerClone), and broadcastFull is a no-op for a client-side player or a
        // missing model/declarations.
        if (player instanceof EntityPlayerMP serverPlayer) {
            S2CRoamingState.broadcastFull(serverPlayer);
        }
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
        // phase55: every 200 ticks (10 s) drop upload accumulators whose client stopped sending; the TTL itself is
        // two minutes, so this only bounds how long a dead accumulator is held.
        if (++uploadSweepTicker >= 200) {
            uploadSweepTicker = 0;
            com.fox.ysmu.model.upload.ServerModelUploadManager.sweepStale(System.currentTimeMillis());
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
        // The vehicle table is keyed by entity id for the same reason and needs the same bound: upstream hangs its
        // counterpart on the entity itself (VehicleModelInfoCapability), so it dies with the entity there, while this
        // port's static table would otherwise keep one entry per vehicle ever mounted for the server's whole uptime.
        // Dismount and death are deliberately not removal points - the model is meant to outlive both
        // (VehicleModelStates' javadoc) - only "no longer exists in any loaded world" is.
        VehicleModelStates.retainAll(now, aliveInAnyWorld, ENTITY_STATE_GRACE_MILLIS);
    }

    @SubscribeEvent
    public static void onPlayerTick(TickEvent.PlayerTickEvent event) {
        if (shouldHandleServerEndPlayerTick(event)) {
            // Motion keeps flowing during the startup scan; it carries no catalog fact. The model-info drain waits,
            // because publishing it now would expose a selection the catalog has not re-evaluated yet - and the
            // queued per-connection replay sends the settled state instead of letting this tick clear the dirty flag.
            syncDirtyMotionState(event.player);
            if (!ServerModelManager.isStartupReloading()) {
                broadcastDirtyModelInfo(event.player);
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
                if (resetSelectionIfUnauthorized(player, true)) {
                    work.selectionApplied = true;
                }
                if (work.joinedWorld) {
                    stopJoinedAnimationState(player);
                }
                break;
            case SELF_STATE:
                if (work.joinedWorld) {
                    syncJoinedPlayerState(player);
                }
                break;
            case TRACKED_STATE:
                replayTrackedModelInfo(player, work);
                break;
            case WORLD_STATE:
                replayTrackedEntities(player, work);
                replayTrackedRoaming(player, work);
                boolean roamingFull = work.joinedWorld || work.loggedIn || work.selectionApplied
                    || plansStep(work, ReplayStep.ROAMING_FULL);
                if (roamingFull && work.loggedIn) {
                    S2CRoamingState.forgetBaseline(player.getUniqueID());
                }
                if (ServerModelManager.selectionPropagationApplies(work)) {
                    // Only a real selection or authorization reset may remove an NPC override / rewrite the owned
                    // vehicle. An ordinary login/join keeps the existing override and only refreshes the roaming
                    // baseline below.
                    SetModelAndTexture.publishSelectionPropagation(player, true);
                } else if (roamingFull) {
                    S2CRoamingState.broadcastFull(player);
                }
                break;
            case AUTHORITY:
                if (work.loggedIn) {
                    ModelGrantSync.send(player);
                    syncNpcModels(player);
                    sendModelLoadReadyMessage(player);
                }
                if (work.loggedIn || work.syncRequested) {
                    requestModelSync(player);
                }
                break;
            case CLEANUP:
                // Every observer that started tracking during the wait was re-sent this player's model info in
                // SELF_STATE/TRACKED_STATE, so the per-tick dirty broadcast would only duplicate it. Only a joined
                // player has received its own SyncModelInfo; a connection that failed an earlier phase never reaches
                // here.
                if (work.joinedWorld) {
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
            S2CRoamingState.sendFullTo(tracker, target);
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

    /**
     * The login half of the authorization re-evaluation: a persisted selection that is no longer selectable is
     * replaced by the intrinsic default, so a player who was revoked while offline comes back on the server's default
     * instead of keeping a model they may not wear.
     * <p>
     * Upstream does this while it accepts the session
     * ({@code tmp/YesSteveModel-dev-1.20/.../network/forge/SessionProtocolHandler.java:407-420}): it resolves the
     * persisted selection ({@code ModelSelectionService.resolve}, {@code :408}) and hands it to the session as a
     * forced selection; an answer other than {@code ACCEPTED} calls
     * {@code ControlHandler.applyAcceptedModelSelection(player, null, "", false)} ({@code :418}), which is the server
     * writing the intrinsic default back into the player's persistence. The same rule on the authority side is
     * {@code ServerModelSession.buildAuthority:302-312}, and the port's reload counterpart is
     * {@code YsmCommand#resetSelectionIfUnauthorized} (which cites {@code buildAuthority:305-311} and
     * {@code setGrants:137-142}); this is the reconnect path, and without it a revoke issued while the player was
     * offline would only take effect at the next {@code /ysm reload}.
     * <p>
     * <b>The predicate is upstream's three clauses.</b> {@code :415-417} passes
     * {@code capability.ignoresGrantsFor(modelId)} into {@code session.selectForced}, and
     * {@code ServerModelSession.selectForced:193-196} refuses only when the model is not selectable <em>and</em> the
     * selection does not ignore grants - so an operator's {@code /ysm model set ... true} selection survives a logout
     * (upstream persists that flag in NBT for exactly this reason,
     * {@code capability/ModelInfoCapability.java:18,179,197}). The port's reload path spells the same three clauses
     * as {@code YsmCommand.grantReevaluationResetsSelection} ({@code command/YsmCommand.java:1039-1042}); they are
     * inlined here because that helper is package-private to {@code command}.
     * <p>
     * A no-op when there is no EEP, when no model is selected, when the selection is selectable, or when it ignores
     * grants. With an empty {@code config/ysmu/auth} nothing is restricted
     * ({@code api/ModelAuthorization}'s javadoc), so every existing server keeps its exact behaviour. The one clause of
     * {@code buildAuthority:306} that is deliberately not ported is {@code record == null} - an unknown id answers
     * {@code CatalogAccess.PUBLIC} here on purpose so a client-local model registered by {@code /ysmclient load} stays
     * selectable ({@code api/ModelAuthorization:52-59}, and the reload path records the same divergence at
     * {@code command/YsmCommand.java:1050-1059}).
     * <p>
     * <b>Three call sites, one reset per login.</b> {@link #onEntityJoinWorld} calls this before it publishes the
     * joined player's selection, {@link #onPlayerLoggedIn} calls it again as the authoritative login step, and the
     * startup replay's {@link ReplayPhase#PREPARE} runs it for a connection whose join/login were deferred. The
     * repeated calls are no-ops once a reset happened: the selection it wrote is the intrinsic default, which
     * {@code api/ModelAuthorization.canSelect} always allows, so the reset (and its chat line) happens exactly once
     * per login. The replay calls the quiet overload because its propagation is published in a later global phase.
     */
    private static boolean resetSelectionIfUnauthorized(EntityPlayer player) {
        return resetSelectionIfUnauthorized(player, false);
    }

    /**
     * The startup replay calls this with {@code quiet = true} in its PREPARE phase: the selection write and the
     * ignore-grants reset still happen, but the NPC/vehicle/roaming propagation is deferred to
     * {@link SetModelAndTexture#publishSelectionPropagation(EntityPlayerMP, boolean)} in the later world-state phase.
     * Every other caller keeps the immediate publication.
     */
    private static boolean resetSelectionIfUnauthorized(EntityPlayer player, boolean quiet) {
        if (!(player instanceof EntityPlayerMP serverPlayer)) {
            return false;
        }
        ExtendedModelInfo info = ExtendedModelInfo.get(serverPlayer);
        if (info == null) {
            return false;
        }
        ResourceLocation current = info.getModelId();
        if (current == null || ModelAuthorization.maySelect(serverPlayer, current) || info.ignoresGrantsFor(current)) {
            return false;
        }
        ResourceLocation defaultModel = ExtendedModelInfo.defaultModelId();
        SetModelAndTexture
            .applySelection(serverPlayer, defaultModel, ExtendedModelInfo.defaultTextureId(defaultModel), quiet);
        // Upstream's selectIntrinsicDefault writes ignoreGrants false (ServerModelSession.java:338-341) and its
        // authority refuses to hold an intrinsic default that ignores grants (:388-391); the EEP's own keep-rule
        // would drop it here anyway because the model id changes, but the reset must not depend on that coincidence
        // (the same note as the packet denial path, network/message/SetModelAndTexture.java:94-100).
        ExtendedModelInfo reset = ExtendedModelInfo.get(serverPlayer);
        if (reset != null) {
            reset.clearIgnoreGrants();
        }
        // Port addition, like the two existing reset paths: upstream's player learns about the reset only from the
        // changed model, and this message is what makes "my model changed by itself" explainable. Only %s may be used
        // here (ChatComponentTranslation refuses every other conversion on 1.7.10).
        serverPlayer.addChatMessage(
            new ChatComponentTranslation(
                "message.yes_steve_model.auth.reset",
                ModelIdUtil.getModelDisplayName(current)));
        return true;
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
        if (!trackedPlayer.worldObj.isRemote) {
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
        ExtendedModelInfo modelInfo = ExtendedModelInfo.get(trackedPlayer);
        if (modelInfo != null) {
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
        // CU-12: 只在服务端发送同步包。客户端的 ExtendedModelInfo.dirty 只写不读
        // （唯一读取点 broadcastDirtyModelInfo 已被 event.side.isServer() 限住），因此客户端不再 markDirty。
        if (player instanceof EntityPlayerMP serverPlayer) {
            ExtendedModelInfo modelInfo = ExtendedModelInfo.get(serverPlayer);
            if (modelInfo != null) {
                NetworkHandler
                    .sendToClientPlayer(new SyncModelInfo(serverPlayer.getEntityId(), modelInfo), serverPlayer);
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
        if (eep != null && eep.isDirty()) {
            SyncModelInfo syncMsg = new SyncModelInfo(player.getEntityId(), eep);
            NetworkHandler.CHANNEL.sendToAllAround(syncMsg, getPlayerTrackingPoint(player));
            eep.setDirty(false);
        }
    }

    private static NetworkRegistry.TargetPoint getPlayerTrackingPoint(EntityPlayer player) {
        return new NetworkRegistry.TargetPoint(
            player.dimension,
            player.posX,
            player.posY,
            player.posZ,
            // CU-07: 必须与 1.7.10 的玩家实体追踪半径一致（EntityTracker.java:73 用 512），
            // 原值 64 会让 64~512 格之间的观察者一直显示旧模型（StartTracking 只在进入追踪范围时补发一次）。
            PLAYER_TRACKING_RANGE);
    }

    private static void syncDirtyMotionState(EntityPlayer player) {
        UUID playerId = player.getUniqueID();
        long newState = motionStateKey(player);
        Long oldState = LAST_MOTION_STATES.get(playerId);
        if (oldState == null || oldState != newState) {
            LAST_MOTION_STATES.put(playerId, newState);
            NetworkHandler.CHANNEL.sendToDimension(createMotionStateMessage(player), player.dimension);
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
