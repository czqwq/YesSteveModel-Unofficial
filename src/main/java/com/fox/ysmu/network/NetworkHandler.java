package com.fox.ysmu.network;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.NetworkManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.WorldServer;

import com.fox.ysmu.Tags;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.network.message.C2SCompleteFeedback17;
import com.fox.ysmu.network.message.C2SConfigAction;
import com.fox.ysmu.network.message.C2SModelSyncPayload17;
import com.fox.ysmu.network.message.C2SMolangSync;
import com.fox.ysmu.network.message.C2SOpenYsmCacheRequest;
import com.fox.ysmu.network.message.C2SRoamingChanges;
import com.fox.ysmu.network.message.C2SUploadModelFile;
import com.fox.ysmu.network.message.C2SVersionCheck17;
import com.fox.ysmu.network.message.CompleteFeedback;
import com.fox.ysmu.network.message.HandleFile;
import com.fox.ysmu.network.message.HandshakeMessage;
import com.fox.ysmu.network.message.MxcAssetPacket;
import com.fox.ysmu.network.message.OpenModelGuiMessage;
import com.fox.ysmu.network.message.PacketEvalMolang;
import com.fox.ysmu.network.message.PacketQueryMolangVar;
import com.fox.ysmu.network.message.PacketResetMolang;
import com.fox.ysmu.network.message.PresentationPacket;
import com.fox.ysmu.network.message.PreviewPacket;
import com.fox.ysmu.network.message.RefreshModelManage;
import com.fox.ysmu.network.message.RequestLoadModel;
import com.fox.ysmu.network.message.RequestServerModelInfo;
import com.fox.ysmu.network.message.RequestSyncModel;
import com.fox.ysmu.network.message.RevokeModelGuiGrant;
import com.fox.ysmu.network.message.S2CConfigAction;
import com.fox.ysmu.network.message.S2CExecuteMolang;
import com.fox.ysmu.network.message.S2CModelGrants;
import com.fox.ysmu.network.message.S2CModelSyncPayload17;
import com.fox.ysmu.network.message.S2CMolangSync;
import com.fox.ysmu.network.message.S2COpenYsmCacheFragment;
import com.fox.ysmu.network.message.S2CPlaySound;
import com.fox.ysmu.network.message.S2CPreviewCatalog;
import com.fox.ysmu.network.message.S2CReloadProgress;
import com.fox.ysmu.network.message.S2CRequestModelUpload;
import com.fox.ysmu.network.message.S2CRoamingState;
import com.fox.ysmu.network.message.S2CServerConfig;
import com.fox.ysmu.network.message.S2CSetDebugOverlay;
import com.fox.ysmu.network.message.S2CVehicleModelState;
import com.fox.ysmu.network.message.S2CVersionCheck17;
import com.fox.ysmu.network.message.SendModelFile;
import com.fox.ysmu.network.message.SendModelFileChunk;
import com.fox.ysmu.network.message.SendModelPassword;
import com.fox.ysmu.network.message.SetModelAndTexture;
import com.fox.ysmu.network.message.SetNpcModelAndTexture;
import com.fox.ysmu.network.message.SetPlayAnimation;
import com.fox.ysmu.network.message.SetStarModel;
import com.fox.ysmu.network.message.SetWelcomeConfig;
import com.fox.ysmu.network.message.ShowBufferInfo;
import com.fox.ysmu.network.message.SyncGamePath;
import com.fox.ysmu.network.message.SyncModelFiles;
import com.fox.ysmu.network.message.SyncModelInfo;
import com.fox.ysmu.network.message.SyncNpcDataMessage;
import com.fox.ysmu.network.message.SyncPlayerMotionState;
import com.fox.ysmu.network.message.SyncStarModels;
import com.fox.ysmu.network.message.UpdateNpcDataMessage;

import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;

public final class NetworkHandler {

    public static final String PROTOCOL_VERSION = Tags.VERSION;

    /**
     * Wire format version, exchanged by {@link com.fox.ysmu.network.message.HandshakeMessage}. Bump it
     * whenever an existing packet's layout changes; 1.7.10's SimpleNetworkWrapper does no negotiation of its
     * own, so a mismatched client would otherwise decode packets with the wrong layout.
     * <p>
     * History:
     * <ul>
     * <li>1: initial wire layout.</li>
     * <li>2: the OpenYSM 17-protocol envelope ({@code C2S/S2CModelSyncPayload17}) and its feedback
     * ({@code C2SCompleteFeedback17}) gained a leading {@code int sessionId} (N-11), and the trailing varint of
     * packet 03 now carries the legacy model count. An old peer would decode those packets at the wrong offsets,
     * so the handshake has to reject the pair. Version 2 also introduces the new serverbound id 98
     * ({@code RevokeModelGuiGrant}, NF-01), which only exists in this build.</li>
     * <li>3: the roaming-variable channel, serverbound id 99 ({@code C2SRoamingChanges}) and clientbound id 20
     * ({@code S2CRoamingState}). Sending either to an older peer would hit FML's unknown-discriminator path, which
     * disconnects rather than ignores, so the pair has to fail the handshake instead. See
     * {@code .agent/phase15-roaming-variables.md}.</li>
     * <li>4: the three {@code /ysm} subcommand packets of {@code .agent/phase39-ysm-subcommands.md}, clientbound ids
     * 32 ({@code SyncGamePath}), 33 ({@code SetWelcomeConfig}) and 34 ({@code ShowBufferInfo}). These are the first
     * additions that a command <em>sends</em> on demand, so the same unknown-discriminator rule applies as in
     * version 3: a peer that does not know the id is disconnected by FML, and the handshake has to reject the pair
     * first with a readable message. (The earlier debug ids 23/26/27/31 arrived with senders in
     * {@code .agent/phase35-debug-command-senders.md} without a bump; that omission is closed by this entry rather
     * than repeated.)</li>
     * <li>5: serverbound id 7 ({@code SetPlayAnimation}) carries the animation <b>name</b> instead of a slot index,
     * so the extra-animation wheel can reach the named keys a YSM 2.3.0+ pack declares (LaPluma 2.5.3: {@code HI},
     * {@code WHAT}, {@code Bird}, ...). The old payload was a fixed four-byte int and the new one is a
     * length-prefixed UTF-8 string, so an old peer would read the string's length varint as the index and the
     * following bytes as whatever came next: the handshake has to reject the pair rather than let it decode. The
     * legacy {@code extra0..extra7} vocabulary is unchanged - those senders now spell the same name the server used
     * to concatenate.</li>
     * <li>6: clientbound id 35 ({@code S2CVehicleModelState}), the vehicle half of upstream's
     * {@code VehicleModelState} (its id 27). The server sends it when a player mounts a vehicle, so it reaches a peer
     * that does not know the id on an ordinary action rather than on a command - FML disconnects that peer on an
     * unknown discriminator, so the handshake has to reject the pair first with a readable message, exactly as
     * versions 3 and 4 do. Nothing existing is renumbered or reused; 35 is the first free clientbound id above the
     * highest in use (34).</li>
     * <li>7: serverbound id 101/clientbound id 36 carry full roulette expressions plus the target model identity.
     * The server authorizes only the sender's current model; clients reject stale world/generation/model contexts.
     * This is distinct from numeric ysm.sync arguments. Unknown discriminators must fail the handshake before use.</li>
     * <li>8: clientbound id 37 ({@code S2CModelGrants}), the authorization facts of upstream's session publication
     * ({@code network/forge/SessionCollectionPublication.java:71-77} for the grants, {@code :749-759} for each entry's
     * access): the restricted model ids and the player's granted ids. It is sent on login and after every
     * {@code /ysm auth} mutation, so a peer that does not know the id meets it on an ordinary action rather than on a
     * command - FML disconnects that peer on the unknown discriminator, so the handshake has to reject the pair first,
     * exactly as versions 3, 4, 6 and 7 do. Nothing existing is renumbered or reused; 37 is the first free clientbound
     * id above the highest in use (36, {@code S2CExecuteRouletteExpression}).</li>
     * <li>9: the two {@code /ysm upload} packets of {@code .agent/phase55-model-upload-command.md}, clientbound id 38
     * ({@code S2CRequestModelUpload}) and serverbound id 102 ({@code C2SUploadModelFile}). A player's client has to
     * read a local path the server cannot see; both directions are new ids, so an older peer would hit FML's
     * unknown-discriminator path on an ordinary command (or on the response to it) - the handshake has to reject the
     * pair rather than let it decode. Nothing existing is renumbered or reused: 38 is above the highest clientbound
     * id in use (37) and 102 is above the highest serverbound id (101).</li>
     * <li>10: the {@code /ysm manage} GUI layer of the same phase, ported from LgeacyYSM: clientbound id 10
     * ({@code RequestServerModelInfo}, reserved-but-unused until now and finally sent), serverbound id 103
     * ({@code RefreshModelManage}) and 104 ({@code HandleFile}). Id 10 was previously unregistered, so an old peer
     * cannot decode it, and 103/104 are new; the handshake has to reject the pair. Nothing existing is renumbered or
     * reused.</li>
     * <li>11: <b>layout change</b> of an existing packet - clientbound id 11 ({@code SyncPlayerMotionState}) gained,
     * after {@code playerId}/{@code flags}, a saturating unsigned-byte {@code foodLevel} and an int
     * {@code experienceLevel}. 1.7.10 only sends food/experience to the player themself
     * ({@code S06PacketUpdateHealth} / {@code S1FPacketSetExperience}), so a remote player's {@code ysm.food_level}
     * and {@code query.player_level} were reading the client-side defaults (20 / 0); the packet is the port's channel
     * for the two facts upstream carries on its state tracker
     * ({@code capability/ServerDrivenPlayerPropertiesTracker.java:59-78,151-183}). The id is unchanged, but a peer
     * that decoded the old length would read the appended bytes as the next packet's fields, so the handshake has to
     * reject the pair. Nothing existing is renumbered or reused.</li>
     * <li>12: the {@code /ysm play <targets>} / {@code /ysm molang execute} / {@code CanSwitchModel} batch,
     * clientbound id 39 ({@code S2CServerConfig}) and 40 ({@code S2CExecuteMolang}). The first is sent in answer to
     * the handshake, the second by an ordinary command; a peer that does not know either id is disconnected by FML on
     * the unknown discriminator, so the handshake has to reject the pair rather than let it decode. Nothing existing
     * is renumbered or reused: 39 and 40 are above the highest clientbound id in use (38).</li>
     * <li>13: phase78 replaces the raw-expression config channel with typed actions, and gives the roaming channel
     * upstream's full/delta shape. Two <b>layout changes</b> of existing ids - serverbound 99
     * ({@code C2SRoamingChanges}) and clientbound 20 ({@code S2CRoamingState}) now carry
     * {@code modelKey + mode(FULL/DELTA) + suffix-name table + float} instead of {@code modelKey + full-name table +
     * double} - plus two new ids, serverbound 105 ({@code C2SConfigAction}) and clientbound 41
     * ({@code S2CConfigAction}). Clientbound 39 ({@code S2CServerConfig}) also <b>grew a second boolean</b>
     * ({@code roamingSyncEnabled}, i.e. upstream's server-side {@code LOW_BANDWIDTH_USAGE} carried as
     * {@code ServerHello.sync_roaming}); a decoder that sees only the old single byte defaults it to true. The
     * expressions that used to travel on serverbound 101 ({@code C2SSubmitRouletteExpression}) and clientbound 36
     * ({@code S2CExecuteRouletteExpression}) were deleted without reusing their ids: the wire now carries only the
     * button/form route and the typed value, never MoLang source (upstream
     * {@code docs/standards/protocol-v1/README.md:104-112}). An old peer would decode the changed layouts at the wrong
     * offsets and would hit FML's unknown-discriminator disconnect on 41/105, so the handshake has to reject the pair.
     * Nothing existing is renumbered or reused.</li>
     * </ul>
     */
    // 14 preserves source-origin semantics in baked model info; older peers ignore this compatibility level.
    // 15 adds clientbound reload progress (42); older clients must fail the handshake before receiving it.
    // 16 scopes model selection and roaming reports to one producer intent; roaming supports 128 fields.
    // 17 adds preview query, admission, transfer, results and presentation messages (43/106), the LOCAL
    // negotiation bit (97), runtime permissions (44) and model-session retirement (45).
    // 18 adds on-demand OpenYSM cache requests/fragments (107/46). The initial catalog no longer sends every cache.
    // 19 publishes default animation hashes on the shared AUTO reply (39), before either transfer channel.
    // 20 publishes cover descriptors instead of embedding images in packet 03. Display requests use pages (108/47).
    // Each model may advertise a direct MXC identity for metadata and named chunk pages (109/48).
    // Strictly restricted entries receive only preview keys after their catalog is published (49).
    // RequestSyncModel (2) advertises permitted legacy cache identities and SyncModelFiles (0)
    // returns only verified hits. Both encode a count followed by fixed 16-byte digests.
    // SyncPlayerUpdates carries model audio. SetModelAndTexture carries the roaming dictionary and
    // initial values, and S2CRoamingState echoes the model-selection intent.
    // S2CServerConfig carries model path exclusions. S2CModelGrants carries the strict runtime policy.
    public static final int NETWORK_PROTOCOL = 20;
    private static final int CLIENTBOUND_PREVIEW = 43;
    private static final int CLIENTBOUND_RUNTIME_PERMISSION = 44;
    private static final int CLIENTBOUND_SESSION_CLOSED = 45;
    private static final int CLIENTBOUND_OPENYSM_CACHE_FRAGMENT = 46;
    private static final int CLIENTBOUND_PRESENTATION = 47;
    private static final int CLIENTBOUND_MXC_ASSET = 48;
    private static final int CLIENTBOUND_PREVIEW_CATALOG = 49;
    private static final int SERVERBOUND_PREVIEW = 106;
    private static final int SERVERBOUND_OPENYSM_CACHE_REQUEST = 107;
    private static final int SERVERBOUND_PRESENTATION = 108;
    private static final int SERVERBOUND_MXC_ASSET = 109;

    public static final String CHANNEL_NAME = "ysmu_network";
    private static final NetworkTrace.Channel NETWORK = new NetworkTrace.Channel(CHANNEL_NAME);
    public static final SimpleNetworkWrapper CHANNEL = NETWORK;
    private static final int CLIENTBOUND_RELOAD_PROGRESS = 42;

    // Packet ids are part of the wire protocol. Add new ids; do not renumber existing ones.
    //
    // N-10 note (read before touching any packet):
    // * A packet whose fromBytes()/onMessage() throws is NOT ignored. FMLProxyPacket.processPacket catches
    // Throwable and calls NetworkDispatcher.rejectHandshake -> kickWithMessage, so a malformed payload or an
    // unknown discriminator disconnects the player. Every decoder therefore validates lengths against
    // readableBytes() and soft-fails (drop the packet + warn) instead of throwing, and every handler body is
    // wrapped in try/catch. SimpleNetworkWrapper does no version negotiation (see NETWORK_PROTOCOL above).
    // * 1.7.10's cpw.mods.fml.common.network.ByteBufUtils#writeUTF8String writes a **VarInt** length
    // (build/rfg/minecraft-src/java/.../ByteBufUtils.java:130-136), not the short 1.8+ uses. Hand-written decoders
    // must read `readVarInt(..., 2)` (C2SConfigAction#readString); a getUnsignedShort reader silently fails every
    // packet on the first string field and the handler then drops it as "undecodable" - that exact mismatch made
    // every model-settings click a no-op in the phase78 first build. Pair every writeUTF8String with
    // readUTF8String, or with a reader shaped like the same VarInt.
    // * DeferredWork only protects the body of a handler that explicitly hops to the game thread
    // (HandshakeMessage / OpenModelGuiMessage / SetModelAndTexture / SetNpcModelAndTexture); it does not cover
    // fromBytes() and it does not cover handlers that run inline, so it is not a substitute for the soft-fail
    // and try/catch rules.
    private static final int SERVERBOUND_SYNC_MODEL_FILES = 0;
    private static final int SERVERBOUND_SET_MODEL_AND_TEXTURE = 5;
    private static final int SERVERBOUND_SET_PLAY_ANIMATION = 7;
    private static final int SERVERBOUND_SET_STAR_MODEL = 9;
    private static final int SERVERBOUND_OPENYSM_MODEL_SYNC_PAYLOAD_17 = 14;
    private static final int SERVERBOUND_OPENYSM_VERSION_CHECK_17 = 15;
    private static final int SERVERBOUND_OPENYSM_COMPLETE_FEEDBACK_17 = 16;
    private static final int SERVERBOUND_HANDSHAKE = 97;
    /**
     * NF-01: client to server, drop the model-selection grant the server handed out for one entity. The client
     * sends it from {@code PlayerModelScreen.onGuiClosed} ({@code client/gui/PlayerModelScreen.java:512-516}) when
     * {@code ModelSelectionTarget.getGrantId() != -1}; the server releases only the sender's own grant, so a forged
     * entity id cannot revoke somebody else's. The id is appended after 97; nothing existing is renumbered.
     */
    private static final int SERVERBOUND_REVOKE_MODEL_GUI_GRANT = 98;
    /**
     * The roaming-variable channel (see {@code .agent/phase15-roaming-variables.md} and, for the phase78 shape,
     * {@code .agent/phase78-model-config-sync-contract.md} §2.2): client to server reports one model namespace as
     * FULL/DELTA, server to client answers with the authoritative state in the same mode. Appended after 98 and 19;
     * nothing existing is renumbered.
     * <p>
     * {@link #NETWORK_PROTOCOL} 13 changed both layouts (suffix names + float instead of full names + double, and a
     * mode byte). The ids stay, because ids are never renumbered - only the protocol fence tells peers apart.
     */
    private static final int SERVERBOUND_ROAMING_CHANGES = 99;
    private static final int CLIENTBOUND_ROAMING_STATE = 20;
    /**
     * phase78: the typed config-action channel that replaced the raw-expression one. Serverbound 105 is the client
     * submitting {@code button/form + typed value}
     * ({@link com.fox.ysmu.network.message.C2SConfigAction}); clientbound 41 is the server's authorized broadcast to
     * tracking clients and the sender ({@link com.fox.ysmu.network.message.S2CConfigAction}).
     * <p>
     * <b>Ids 101 and 36 are retired, never reused.</b> They carried
     * {@code C2SSubmitRouletteExpression}/{@code S2CExecuteRouletteExpression}, which sent MoLang source over the
     * wire - a shape upstream does not have ({@code docs/standards/protocol-v1/README.md:104-112}: programs never
     * travel). A future packet must take fresh numbers, so a stale peer cannot be handed a payload for a different
     * meaning; {@link #NETWORK_PROTOCOL} 13 is the fence that rejects every such pair anyway.
     */
    private static final int SERVERBOUND_CONFIG_ACTION = 105;
    private static final int CLIENTBOUND_CONFIG_ACTION = 41;
    /**
     * phase55: the {@code /ysm upload} half. A player's client reads the local path and sends the file back in
     * chunks; see {@link com.fox.ysmu.network.message.C2SUploadModelFile}. Appended above 101; nothing existing is
     * renumbered. The clientbound request is {@link #CLIENTBOUND_REQUEST_MODEL_UPLOAD}.
     */
    private static final int SERVERBOUND_UPLOAD_MODEL_FILE = 102;
    /**
     * phase55 (the {@code /ysm manage} GUI): serverbound id 103 asks the server to re-list the two model roots
     * ({@link com.fox.ysmu.network.message.RefreshModelManage}), and id 104 performs one delete/move/rename
     * ({@link com.fox.ysmu.network.message.HandleFile}). Both are appended above 102; nothing existing is renumbered.
     */
    private static final int SERVERBOUND_REFRESH_MODEL_MANAGE = 103;
    private static final int SERVERBOUND_HANDLE_FILE = 104;

    private static final int CLIENTBOUND_SEND_MODEL_FILE = 1;
    private static final int CLIENTBOUND_REQUEST_SYNC_MODEL = 2;
    private static final int CLIENTBOUND_REQUEST_LOAD_MODEL = 3;
    private static final int CLIENTBOUND_SYNC_MODEL_INFO = 4;
    private static final int CLIENTBOUND_SYNC_STAR_MODELS = 8;
    /**
     * phase55: id 10 was the N-09 placeholder ("no sender; the model-management GUI was never wired on 1.7.10").
     * The owner has now asked for that GUI, so it is live again: sent by {@code /ysm manage} and by
     * {@link com.fox.ysmu.network.message.RefreshModelManage}'s handler, received by
     * {@code client/gui/ModelManageScreen}. The id is unchanged (ids are never renumbered); only its status changed.
     */
    private static final int CLIENTBOUND_REQUEST_SERVER_MODEL_INFO = 10;
    /**
     * Per-player state 1.7.10 does not sync to other players: on-ground/flying flags, and (since
     * {@link #NETWORK_PROTOCOL} 11) the food level and experience level. Layout and fallbacks are documented on
     * {@link com.fox.ysmu.network.message.SyncPlayerMotionState}; the id is unchanged, only the payload grew.
     */
    private static final int CLIENTBOUND_SYNC_PLAYER_MOTION_STATE = 11;
    /**
     * phase55: id 12 finally gets a sender - the server sends it to the uploading player when a chunked model upload
     * finishes (success or rejection), which is what lets the manage GUI leave its "processing" state and refresh.
     * Its client handler remains what it always was: {@code UploadManager.finishUpload()}.
     */
    private static final int CLIENTBOUND_COMPLETE_FEEDBACK = 12;
    private static final int CLIENTBOUND_SEND_MODEL_PASSWORD = 13;
    private static final int CLIENTBOUND_OPENYSM_MODEL_SYNC_PAYLOAD_17 = 17;
    private static final int CLIENTBOUND_OPENYSM_VERSION_CHECK_17 = 18;
    private static final int CLIENTBOUND_SEND_MODEL_FILE_CHUNK = 19;

    public static final int OPEN_NPC_MODEL_GUI = 93;
    public static final int SET_NPC_MODEL_ID = 94;
    public static final int SYNC_NPC_DATA = 95;
    public static final int UPDATE_NPC_DATA = 96;
    /**
     * A-16: a pack's {@code ysm.sync(...)} call and the server's echo of it
     * ({@code C2SMolangSync} / {@code S2CMolangSync}). Two new ids, as the repository rule requires - existing numbers
     * are part of the wire protocol and are never renumbered; 21 and 100 were free.
     */
    private static final int CLIENTBOUND_MOLANG_SYNC = 21;
    private static final int SERVERBOUND_EMIT_MOLANG_SYNC = 100;

    /**
     * A-17: the client half of {@code /ysm playsound}. Model sound bytes and the {@code SoundSystem} only exist on
     * the client, so the server forwards the request instead of acting on it. Appended after 21; nothing existing is
     * renumbered.
     */
    private static final int CLIENTBOUND_PLAY_SOUND = 30;

    /**
     * The Molang debug-overlay cluster (see {@code .agent/phase33-m4-debug-overlay-ported.md}). Four clientbound ids,
     * taken verbatim from the reference branch
     * ({@code tmp/YesSteveModel-Unofficial-perf-previewUI/.../network/NetworkHandler.java:44-53}), which the audit
     * {@code .agent/phase31-m4-debug-overlay.md} verified are free here: 23, 26, 27 and 31. Nothing existing is
     * renumbered or reused. The consumers are client-only state (MolangParser is a client singleton, the overlay
     * touches {@code net.minecraft.client.*} and LWJGL), so each is registered {@code Side.CLIENT} like its
     * neighbours.
     * <p>
     * All four are behind {@code Config.DEBUG_MOLANG_OVERLAY} (default off); registration itself is unconditional
     * because the ids are part of the wire protocol, but no handler does anything while the switch is off.
     * <p>
     * This paragraph used to end with "and this tree registers no sender for them at all. That last point is why
     * {@link #NETWORK_PROTOCOL} is not bumped". The senders arrived in {@code .agent/phase35-debug-command-senders.md}
     * without a bump, so an older peer could have been disconnected by {@code /ysm debug} on an id it does not know;
     * version 4 (see {@link #NETWORK_PROTOCOL}) now covers both that and the three packets below.
     */
    private static final int CLIENTBOUND_QUERY_MOLANG_VAR = 23;
    private static final int CLIENTBOUND_EVAL_MOLANG = 26;
    private static final int CLIENTBOUND_RESET_MOLANG = 27;
    private static final int CLIENTBOUND_SET_DEBUG_OVERLAY = 31;

    /**
     * The three {@code /ysm} subcommand packets of {@code .agent/phase39-ysm-subcommands.md}: {@code /ysm
     * setgamepath} ({@link com.fox.ysmu.network.message.SyncGamePath}), {@code /ysm welcome}
     * ({@link com.fox.ysmu.network.message.SetWelcomeConfig}) and {@code /ysm buffer}
     * ({@link com.fox.ysmu.network.message.ShowBufferInfo}).
     * <p>
     * The reference branch numbers these 20/21/22, and both of its first two numbers are already spent here on a
     * different pairing (20 is this tree's {@code S2CRoamingState}, 21 its {@code S2CMolangSync}), so the reference's
     * numbers cannot be preserved. The three ids are therefore appended after the highest clientbound id in use (31):
     * 32, 33 and 34, in the order setgamepath / welcome / buffer. The ids that are free below them - 22, 24, 25, 28
     * and 29 - are left alone on purpose: 22 is the reference's {@code ShowBufferInfo}, 24/25 its
     * {@code S2CSyncIndexChunk17} / {@code SpawnParticleCommand} and 29 its {@code S2CMolangSync}, all of which a
     * later batch may port under their own numbers. Nothing existing is renumbered or reused.
     * <p>
     * All three are server to client: the command forwards work that only the client can do (update its own config
     * and asset provider, toggle its own welcome flag, read its own JVM's buffer pools), exactly like
     * {@code S2CPlaySound} / {@code S2CSetDebugOverlay}. Each handler is registered {@link Side#CLIENT} and each
     * opens with the same receiving-side guard.
     */
    private static final int CLIENTBOUND_SYNC_GAME_PATH = 32;
    private static final int CLIENTBOUND_SET_WELCOME_CONFIG = 33;
    private static final int CLIENTBOUND_SHOW_BUFFER_INFO = 34;
    /**
     * The vehicle model state (task-17), appended above the highest clientbound id in use: the port's counterpart of
     * upstream's {@code VehicleModelState} (its id 27). See {@link #NETWORK_PROTOCOL} version 6 for why this is a new
     * id rather than a reuse of the NPC channel.
     */
    private static final int CLIENTBOUND_VEHICLE_MODEL_STATE = 35;
    /**
     * The authorization facts (task batch 4): which models are restricted and which of them the receiving player may
     * wear. Appended above the highest clientbound id in use (36, {@code S2CExecuteRouletteExpression}); see
     * {@link #NETWORK_PROTOCOL} version 8 for why an older peer has to fail the handshake rather than receive it.
     * <p>
     * The sender is {@link com.fox.ysmu.network.ModelGrantSync} (login and every {@code /ysm auth} mutation); the
     * client half is {@link com.fox.ysmu.client.ClientModelAccess}.
     */
    private static final int CLIENTBOUND_MODEL_GRANTS = 37;
    /**
     * phase55: server to client, "read this local path and upload the file back". Sent by
     * {@code /ysm upload} for a player sender, whose client owns the path the server cannot read. Appended above the
     * highest clientbound id in use (37); see {@link #NETWORK_PROTOCOL} version 9 for the protocol bump.
     */
    private static final int CLIENTBOUND_REQUEST_MODEL_UPLOAD = 38;
    /**
     * The {@code CanSwitchModel} slice of upstream's server-config sync: a server-side switch retained by the client
     * in {@code ServerSwitchState} for its key handlers and selection owner. Sent in answer to
     * {@link com.fox.ysmu.network.message.HandshakeMessage} because 1.7.10 has no Forge config file exchange. Appended
     * above the highest clientbound id in use (38); see
     * {@link #NETWORK_PROTOCOL} version 12. The sender is {@code HandshakeMessage.Handler}, the client half is
     * {@code client/input/ServerSwitchState}.
     */
    private static final int CLIENTBOUND_SERVER_CONFIG = 39;
    /**
     * {@code /ysm molang execute <targets> <expression>}: the port of upstream's {@code ExecuteMolangEvent}, which
     * {@code command/sub/MolangCommand.java:44-50} broadcasts to <b>every</b> client so each one runs the expression
     * against the entity ids it can see ({@code network/forge/ControlHandler.java:112-122,253-272}). Appended above 39;
     * see {@link #NETWORK_PROTOCOL} version 12. The client half is {@code client/animation/molang/
     * RemoteMolangExecution}.
     */
    private static final int CLIENTBOUND_EXECUTE_MOLANG = 40;

    public static void init() {
        // ModelSystem.java:65-76 reads the builtin contract at startup. Materialize our packaged 1.7
        // animation table before registration so the first handshake never parses clips on the Netty thread.
        DefaultAnimationProfile.currentSummary();
        registerServerboundMessages();
        registerClientboundMessages();
        initBukkit();
        NETWORK.observe(CHANNEL_NAME);
    }

    private static void registerServerboundMessages() {
        CHANNEL.registerMessage(
            MxcAssetPacket.Request.Handler.class,
            MxcAssetPacket.Request.class,
            SERVERBOUND_MXC_ASSET,
            Side.SERVER);
        CHANNEL.registerMessage(
            PresentationPacket.ServerboundHandler.class,
            PresentationPacket.Serverbound.class,
            SERVERBOUND_PRESENTATION,
            Side.SERVER);
        CHANNEL.registerMessage(
            PreviewPacket.ServerboundHandler.class,
            PreviewPacket.Serverbound.class,
            SERVERBOUND_PREVIEW,
            Side.SERVER);
        CHANNEL.registerMessage(
            SyncModelFiles.Handler.class,
            SyncModelFiles.class,
            SERVERBOUND_SYNC_MODEL_FILES,
            Side.SERVER);
        CHANNEL.registerMessage(
            SetModelAndTexture.Handler.class,
            SetModelAndTexture.class,
            SERVERBOUND_SET_MODEL_AND_TEXTURE,
            Side.SERVER);
        CHANNEL.registerMessage(
            SetPlayAnimation.Handler.class,
            SetPlayAnimation.class,
            SERVERBOUND_SET_PLAY_ANIMATION,
            Side.SERVER);
        CHANNEL
            .registerMessage(SetStarModel.Handler.class, SetStarModel.class, SERVERBOUND_SET_STAR_MODEL, Side.SERVER);
        CHANNEL.registerMessage(
            C2SModelSyncPayload17.Handler.class,
            C2SModelSyncPayload17.class,
            SERVERBOUND_OPENYSM_MODEL_SYNC_PAYLOAD_17,
            Side.SERVER);
        CHANNEL.registerMessage(
            C2SVersionCheck17.Handler.class,
            C2SVersionCheck17.class,
            SERVERBOUND_OPENYSM_VERSION_CHECK_17,
            Side.SERVER);
        CHANNEL.registerMessage(
            C2SCompleteFeedback17.Handler.class,
            C2SCompleteFeedback17.class,
            SERVERBOUND_OPENYSM_COMPLETE_FEEDBACK_17,
            Side.SERVER);
        CHANNEL.registerMessage(
            HandshakeMessage.Handler.class,
            HandshakeMessage.class,
            SERVERBOUND_HANDSHAKE,
            Side.SERVER);
        // NF-01: the server-side half of the revoke channel. See SERVERBOUND_REVOKE_MODEL_GUI_GRANT above.
        CHANNEL.registerMessage(
            RevokeModelGuiGrant.Handler.class,
            RevokeModelGuiGrant.class,
            SERVERBOUND_REVOKE_MODEL_GUI_GRANT,
            Side.SERVER);
        CHANNEL.registerMessage(
            C2SRoamingChanges.Handler.class,
            C2SRoamingChanges.class,
            SERVERBOUND_ROAMING_CHANGES,
            Side.SERVER);
        // phase78: one typed config action. Replaces the deleted raw-expression id 101 (see SERVERBOUND_CONFIG_ACTION).
        CHANNEL.registerMessage(
            C2SConfigAction.Handler.class,
            C2SConfigAction.class,
            SERVERBOUND_CONFIG_ACTION,
            Side.SERVER);
        // phase55: one upload chunk. The permission-4 re-check lives in ServerModelUploadManager.acceptChunk, not in
        // the command, because the command is only one of the two ways to reach this path.
        CHANNEL.registerMessage(
            C2SUploadModelFile.Handler.class,
            C2SUploadModelFile.class,
            SERVERBOUND_UPLOAD_MODEL_FILE,
            Side.SERVER);
        // phase55 (/ysm manage GUI): re-list the model roots / one delete-move-rename. Both re-check permission 4 in
        // their handlers (a client can send them without going through /ysm manage).
        CHANNEL.registerMessage(
            RefreshModelManage.Handler.class,
            RefreshModelManage.class,
            SERVERBOUND_REFRESH_MODEL_MANAGE,
            Side.SERVER);
        CHANNEL.registerMessage(HandleFile.Handler.class, HandleFile.class, SERVERBOUND_HANDLE_FILE, Side.SERVER);
        CHANNEL.registerMessage(
            C2SOpenYsmCacheRequest.Handler.class,
            C2SOpenYsmCacheRequest.class,
            SERVERBOUND_OPENYSM_CACHE_REQUEST,
            Side.SERVER);
    }

    private static void registerClientboundMessages() {
        CHANNEL.registerMessage(
            RuntimePermissionPublication.Handler.class,
            RuntimePermissionPublication.class,
            CLIENTBOUND_RUNTIME_PERMISSION,
            Side.CLIENT);
        CHANNEL.registerMessage(
            RuntimePermissionPublication.Closed.Handler.class,
            RuntimePermissionPublication.Closed.class,
            CLIENTBOUND_SESSION_CLOSED,
            Side.CLIENT);
        CHANNEL.registerMessage(
            S2COpenYsmCacheFragment.Handler.class,
            S2COpenYsmCacheFragment.class,
            CLIENTBOUND_OPENYSM_CACHE_FRAGMENT,
            Side.CLIENT);
        CHANNEL.registerMessage(
            S2CPreviewCatalog.Handler.class,
            S2CPreviewCatalog.class,
            CLIENTBOUND_PREVIEW_CATALOG,
            Side.CLIENT);
        CHANNEL.registerMessage(
            MxcAssetPacket.Response.Handler.class,
            MxcAssetPacket.Response.class,
            CLIENTBOUND_MXC_ASSET,
            Side.CLIENT);
        CHANNEL.registerMessage(
            PresentationPacket.ClientboundHandler.class,
            PresentationPacket.Clientbound.class,
            CLIENTBOUND_PRESENTATION,
            Side.CLIENT);
        CHANNEL.registerMessage(
            PreviewPacket.ClientboundHandler.class,
            PreviewPacket.Clientbound.class,
            CLIENTBOUND_PREVIEW,
            Side.CLIENT);
        // phase78: one authorized typed config action. Replaces the deleted raw-expression id 36 (see
        // CLIENTBOUND_CONFIG_ACTION); its consumer is client/roaming/ConfigActionRuntime.
        CHANNEL.registerMessage(
            S2CConfigAction.Handler.class,
            S2CConfigAction.class,
            CLIENTBOUND_CONFIG_ACTION,
            Side.CLIENT);
        CHANNEL.registerMessage(
            SendModelFile.Handler.class,
            SendModelFile.class,
            CLIENTBOUND_SEND_MODEL_FILE,
            Side.CLIENT);
        CHANNEL.registerMessage(
            RequestSyncModel.Handler.class,
            RequestSyncModel.class,
            CLIENTBOUND_REQUEST_SYNC_MODEL,
            Side.CLIENT);
        CHANNEL.registerMessage(
            RequestLoadModel.Handler.class,
            RequestLoadModel.class,
            CLIENTBOUND_REQUEST_LOAD_MODEL,
            Side.CLIENT);
        CHANNEL.registerMessage(
            SyncModelInfo.Handler.class,
            SyncModelInfo.class,
            CLIENTBOUND_SYNC_MODEL_INFO,
            Side.CLIENT);
        CHANNEL.registerMessage(
            SyncStarModels.Handler.class,
            SyncStarModels.class,
            CLIENTBOUND_SYNC_STAR_MODELS,
            Side.CLIENT);
        // phase55: the model-manage list (id 10, the CU-19 reserved slot, live again for the /ysm manage GUI). The
        // handler opens the client's ModelManageScreen on the client thread.
        CHANNEL.registerMessage(
            RequestServerModelInfo.Handler.class,
            RequestServerModelInfo.class,
            CLIENTBOUND_REQUEST_SERVER_MODEL_INFO,
            Side.CLIENT);
        CHANNEL.registerMessage(
            SyncPlayerMotionState.Handler.class,
            SyncPlayerMotionState.class,
            CLIENTBOUND_SYNC_PLAYER_MOTION_STATE,
            Side.CLIENT);
        // phase55: id 12 is what resets the model-manage GUI's upload state; the sender is
        // ServerModelUploadManager (see the id constant above).
        CHANNEL.registerMessage(
            CompleteFeedback.Handler.class,
            CompleteFeedback.class,
            CLIENTBOUND_COMPLETE_FEEDBACK,
            Side.CLIENT);
        CHANNEL.registerMessage(
            SendModelPassword.Handler.class,
            SendModelPassword.class,
            CLIENTBOUND_SEND_MODEL_PASSWORD,
            Side.CLIENT);
        CHANNEL.registerMessage(
            S2CModelSyncPayload17.Handler.class,
            S2CModelSyncPayload17.class,
            CLIENTBOUND_OPENYSM_MODEL_SYNC_PAYLOAD_17,
            Side.CLIENT);
        CHANNEL.registerMessage(
            S2CVersionCheck17.Handler.class,
            S2CVersionCheck17.class,
            CLIENTBOUND_OPENYSM_VERSION_CHECK_17,
            Side.CLIENT);
        CHANNEL.registerMessage(
            SendModelFileChunk.Handler.class,
            SendModelFileChunk.class,
            CLIENTBOUND_SEND_MODEL_FILE_CHUNK,
            Side.CLIENT);
        CHANNEL.registerMessage(
            S2CRoamingState.Handler.class,
            S2CRoamingState.class,
            CLIENTBOUND_ROAMING_STATE,
            Side.CLIENT);
        // A-17: the client half of /ysm playsound. See CLIENTBOUND_PLAY_SOUND above for why the server forwards.
        CHANNEL.registerMessage(S2CPlaySound.Handler.class, S2CPlaySound.class, CLIENTBOUND_PLAY_SOUND, Side.CLIENT);
        // The Molang debug-overlay cluster. See the id constants above for the reference branch they come from and
        // why the ids were free; each handler is a no-op while Config.DEBUG_MOLANG_OVERLAY is off.
        CHANNEL.registerMessage(
            PacketQueryMolangVar.Handler.class,
            PacketQueryMolangVar.class,
            CLIENTBOUND_QUERY_MOLANG_VAR,
            Side.CLIENT);
        CHANNEL.registerMessage(
            PacketEvalMolang.Handler.class,
            PacketEvalMolang.class,
            CLIENTBOUND_EVAL_MOLANG,
            Side.CLIENT);
        CHANNEL.registerMessage(
            PacketResetMolang.Handler.class,
            PacketResetMolang.class,
            CLIENTBOUND_RESET_MOLANG,
            Side.CLIENT);
        CHANNEL.registerMessage(
            S2CSetDebugOverlay.Handler.class,
            S2CSetDebugOverlay.class,
            CLIENTBOUND_SET_DEBUG_OVERLAY,
            Side.CLIENT);
        // The /ysm subcommand packets. See CLIENTBOUND_SYNC_GAME_PATH above for the ids and why they are appended.
        CHANNEL
            .registerMessage(SyncGamePath.Handler.class, SyncGamePath.class, CLIENTBOUND_SYNC_GAME_PATH, Side.CLIENT);
        CHANNEL.registerMessage(
            SetWelcomeConfig.Handler.class,
            SetWelcomeConfig.class,
            CLIENTBOUND_SET_WELCOME_CONFIG,
            Side.CLIENT);
        CHANNEL.registerMessage(
            ShowBufferInfo.Handler.class,
            ShowBufferInfo.class,
            CLIENTBOUND_SHOW_BUFFER_INFO,
            Side.CLIENT);
        // The vehicle model state. See CLIENTBOUND_VEHICLE_MODEL_STATE above for the id and the protocol bump.
        CHANNEL.registerMessage(
            S2CVehicleModelState.Handler.class,
            S2CVehicleModelState.class,
            CLIENTBOUND_VEHICLE_MODEL_STATE,
            Side.CLIENT);
        // The authorization facts. See CLIENTBOUND_MODEL_GRANTS above for the id and the protocol bump.
        CHANNEL
            .registerMessage(S2CModelGrants.Handler.class, S2CModelGrants.class, CLIENTBOUND_MODEL_GRANTS, Side.CLIENT);
        // phase55: the /ysm upload request. See CLIENTBOUND_REQUEST_MODEL_UPLOAD above.
        CHANNEL.registerMessage(
            S2CRequestModelUpload.Handler.class,
            S2CRequestModelUpload.class,
            CLIENTBOUND_REQUEST_MODEL_UPLOAD,
            Side.CLIENT);
        // The server's switches for a client (today: CanSwitchModel) and the /ysm molang execute broadcast. See the
        // two id constants above for the protocol bump and the upstream they come from.
        CHANNEL.registerMessage(
            S2CServerConfig.Handler.class,
            S2CServerConfig.class,
            CLIENTBOUND_SERVER_CONFIG,
            Side.CLIENT);
        CHANNEL.registerMessage(
            S2CExecuteMolang.Handler.class,
            S2CExecuteMolang.class,
            CLIENTBOUND_EXECUTE_MOLANG,
            Side.CLIENT);
    }

    private static void initBukkit() {
        CHANNEL.registerMessage(
            OpenModelGuiMessage.Handler.class,
            OpenModelGuiMessage.class,
            OPEN_NPC_MODEL_GUI,
            Side.CLIENT);
        CHANNEL.registerMessage(
            SetNpcModelAndTexture.Handler.class,
            SetNpcModelAndTexture.class,
            SET_NPC_MODEL_ID,
            Side.SERVER);
        CHANNEL.registerMessage(
            C2SMolangSync.Handler.class,
            C2SMolangSync.class,
            SERVERBOUND_EMIT_MOLANG_SYNC,
            Side.SERVER);
        CHANNEL.registerMessage(SyncNpcDataMessage.Handler.class, SyncNpcDataMessage.class, SYNC_NPC_DATA, Side.CLIENT);
        CHANNEL.registerMessage(
            UpdateNpcDataMessage.Handler.class,
            UpdateNpcDataMessage.class,
            UPDATE_NPC_DATA,
            Side.CLIENT);
        CHANNEL.registerMessage(S2CMolangSync.Handler.class, S2CMolangSync.class, CLIENTBOUND_MOLANG_SYNC, Side.CLIENT);
        CHANNEL.registerMessage(
            S2CReloadProgress.Handler.class,
            S2CReloadProgress.class,
            CLIENTBOUND_RELOAD_PROGRESS,
            Side.CLIENT);
    }

    public static void sendToClientPlayer(IMessage message, EntityPlayer player) {
        if (player instanceof EntityPlayerMP) {
            CHANNEL.sendTo(message, (EntityPlayerMP) player);
        }
    }

    /** Server-side send entry: tells nearby clients that an entity's model override changed. */
    public static void broadcastNpcData(Entity entity, int entityId, ResourceLocation modelId,
        ResourceLocation textureId) {
        broadcastNpcData(new UpdateNpcDataMessage(entityId, modelId, textureId), entity);
    }

    /**
     * ServerModelService.java:284-306,342-346. The observer set belongs to the world's tracker.
     * Forge EntityTracker.java:354-360 returns an empty set before the subject starts being tracked.
     * An owner directive carries an instance binding and must never be sent to observers.
     */
    public static void sendTrackedState(IMessage message, Entity subject, boolean includeOwner) {
        if (message == null || subject == null || !(subject.worldObj instanceof WorldServer world)) return;
        for (EntityPlayer viewer : world.getEntityTracker()
            .getTrackingPlayers(subject)) {
            if (viewer != subject && viewer instanceof EntityPlayerMP player && ModelSession.active(player))
                CHANNEL.sendTo(message, player);
        }
        if (includeOwner && subject instanceof EntityPlayerMP owner && ModelSession.active(owner))
            CHANNEL.sendTo(message, owner);
    }

    public static void sendToTrackingPlayers(IMessage message, Entity entity, double range) {
        sendToActivePlayersAround(message, entity, null, range);
    }

    /**
     * The same broadcast as {@link #sendToTrackingPlayers}, minus one player - the sender of a request whose own
     * client has already applied the same change locally.
     *
     * <p>
     * <b>Why this cannot be {@code sendToAllAround}.</b> 1.7.10's FML has no exclusion: the target type has five
     * fields and no "except" field ({@code NetworkRegistry.TargetPoint}, {@code NetworkRegistry.java:82-104}), and
     * {@code FMLOutboundHandler.ALLAROUNDPOINT.selectNetworks} walks the whole {@code playerEntityList} with no
     * exclusion branch ({@code FMLOutboundHandler.java:189-209}). The sender's own squared distance to its own
     * position is 0, which passes the range test at {@code :201}, so the sender is always a recipient of
     * {@code sendToAllAround}. The exclusion therefore has to happen here, one {@code CHANNEL.sendTo} per recipient,
     * with {@link TrackingRecipients} reproducing FML's two selection rules. Both paths apply the same connection
     * admission check, while {@link #sendToTrackingPlayers} includes the subject.
     *
     * @param excluded the player who must not receive the message; {@code null} means "nobody to exclude", which
     *                 would make this a plain {@code sendToAllAround} and is treated as a programming error by the
     *                 caller rather than silently re-broadcasting
     */
    public static void sendToTrackingPlayersExcept(IMessage message, Entity tracked, EntityPlayerMP excluded,
        double range) {
        if (excluded != null) sendToActivePlayersAround(message, tracked, excluded, range);
    }

    private static void sendToActivePlayersAround(IMessage message, Entity tracked, EntityPlayerMP excluded,
        double range) {
        if (message == null || tracked == null || tracked.worldObj == null) {
            return;
        }
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null || server.getConfigurationManager() == null) {
            return;
        }
        for (EntityPlayerMP player : server.getConfigurationManager().playerEntityList) {
            if (player == excluded || !ModelSession.active(player)) continue;
            if (TrackingRecipients.withinTargetPoint(
                tracked.dimension,
                tracked.posX,
                tracked.posY,
                tracked.posZ,
                player.dimension,
                player.posX,
                player.posY,
                player.posZ,
                range)) {
                CHANNEL.sendTo(message, player);
            }
        }
    }

    /** Server-side send entry: tells nearby clients to drop an entity's model override. */
    public static void broadcastNpcDataRemoval(Entity entity, int entityId) {
        broadcastNpcData(UpdateNpcDataMessage.removal(entityId), entity);
    }

    /** Sends a single entity override to one player, for example after a login or dimension change. */
    public static void sendNpcData(EntityPlayerMP player, int entityId, ResourceLocation modelId,
        ResourceLocation textureId) {
        if (player != null) {
            CHANNEL.sendTo(new UpdateNpcDataMessage(entityId, modelId, textureId), player);
        }
    }

    /**
     * Asks a player's client to open the model selection GUI for an entity. Both ids are the entity's tracked id:
     * the client resolves {@code entityId} to preview it and the server resolves {@code npcId} when the selection
     * comes back.
     */
    public static void sendOpenModelGui(EntityPlayerMP player, Entity target) {
        if (player != null && target != null) {
            CHANNEL.sendTo(new OpenModelGuiMessage(target.getEntityId(), target.getEntityId()), player);
        }
    }

    private static void broadcastNpcData(IMessage message, Entity entity) {
        if (entity != null && entity.worldObj != null) {
            CHANNEL.sendToAllAround(
                message,
                new NetworkRegistry.TargetPoint(entity.dimension, entity.posX, entity.posY, entity.posZ, 128.0D));
            return;
        }
        CHANNEL.sendToAll(message);
    }

    /**
     * N-08: whether the player's outbound buffer accepts another write. The legacy model download path sends
     * one 1.9 MB packet or many 512 KB chunks per model and {@code SimpleNetworkWrapper.sendTo} uses
     * {@code writeAndFlush} without checking writability, so a slow client would otherwise let the server pile
     * every chunk into the channel's outbound buffer.
     * <p>
     * A memory connection (single player / integrated server) has no real bandwidth limit and is always treated
     * as writable so the sender never spins on a local world.
     */
    public static boolean isChannelWritable(EntityPlayer player) {
        NetworkManager manager = getNetManager(player);
        if (manager == null || !manager.isChannelOpen()) {
            return false;
        }
        if (manager.isLocalChannel()) {
            return true;
        }
        return manager.channel() != null && manager.channel()
            .isWritable();
    }

    /** N-08: whether the connection is still open, used to tell "buffer full" from "player gone". */
    public static boolean isChannelOpen(EntityPlayer player) {
        NetworkManager manager = getNetManager(player);
        return manager != null && manager.isChannelOpen();
    }

    private static NetworkManager getNetManager(EntityPlayer player) {
        if (!(player instanceof EntityPlayerMP)) {
            return null;
        }
        NetHandlerPlayServer handler = ((EntityPlayerMP) player).playerNetServerHandler;
        return handler == null ? null : handler.netManager;
    }
}
