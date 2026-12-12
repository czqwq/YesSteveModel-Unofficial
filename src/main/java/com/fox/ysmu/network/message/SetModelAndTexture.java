package com.fox.ysmu.network.message;

import java.util.Objects;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.ModelAuthorization;
import com.fox.ysmu.data.NPCData;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

public class SetModelAndTexture implements IMessage {

    private String modelId;
    private String selectTexture;
    private long intentId;
    private boolean parsed;

    public SetModelAndTexture() {}

    public SetModelAndTexture(ResourceLocation modelId, ResourceLocation selectTexture) {
        this(modelId, selectTexture, 0L);
    }

    public SetModelAndTexture(ResourceLocation modelId, ResourceLocation selectTexture, long intentId) {
        this.modelId = modelId.toString();
        this.selectTexture = selectTexture.toString();
        this.intentId = intentId;
        this.parsed = true;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        parsed = false;
        try {
            String model = ByteBufUtils.readUTF8String(buf);
            String texture = ByteBufUtils.readUTF8String(buf);
            long intent = buf.readLong();
            if (!model.isEmpty() && model.length() <= 1024
                && !texture.isEmpty()
                && texture.length() <= 256
                && intent >= 0L
                && !buf.isReadable()) {
                modelId = model;
                selectTexture = texture;
                intentId = intent;
                parsed = true;
            }
        } catch (RuntimeException invalid) {
            ysmu.LOG.warn("Ignoring malformed YSM selection packet", invalid);
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        ByteBufUtils.writeUTF8String(buf, this.modelId);
        ByteBufUtils.writeUTF8String(buf, this.selectTexture);
        buf.writeLong(intentId);
    }

    public static class Handler implements IMessageHandler<SetModelAndTexture, IMessage> {

        @Override
        public IMessage onMessage(SetModelAndTexture message, MessageContext ctx) {
            // N-10: the body itself runs through DeferredWork (whose drain catches Throwable), but the onMessage
            // part is still guarded so nothing can escape into FML's catch(Throwable) -> rejectHandshake.
            try {
                EntityPlayerMP sender = ctx.getServerHandler().playerEntity;
                if (sender == null || !message.parsed) {
                    return null;
                }
                String model = message.modelId;
                String texture = message.selectTexture;
                long intent = message.intentId;
                DeferredWork.server(() -> {
                    ExtendedModelInfo info = ExtendedModelInfo.get(sender);
                    ResourceLocation requestedModel = new ResourceLocation(model);
                    ResourceLocation requestedTexture = new ResourceLocation(texture);
                    boolean textureOnly = info != null && intent > 0
                        && intent == info.getSelectionIntent()
                        && requestedModel.equals(info.getModelId())
                        && !requestedTexture.equals(info.getSelectTexture());
                    if (info != null && intent > 0 && intent <= info.getSelectionIntent() && !textureOnly) {
                        return;
                    }
                    // Only an authorized, valid selection may advance the producer token. Rejected requests
                    // deliberately leave the authority reset (intent 0); otherwise an unauthorized packet would
                    // resurrect its client token after handleEEP() had selected the intrinsic default.
                    if (handleEEP(sender, model, texture) && info != null && intent > 0) {
                        info.setSelectionIntent(intent);
                    }
                });
            } catch (Exception e) {
                ysmu.LOG.warn("Ignoring malformed YSM set-model packet", e);
            }
            return null;
        }

        /**
         * Applies the client's selection after the switch and authorization checks.
         * <p>
         * <b>The switch.</b> Upstream refuses the whole request when {@code CanSwitchModel} is off
         * ({@code network/forge/SessionProtocolHandler.java:563-565}) - before any authorization or selection work -
         * so a disabled switch leaves the player's current model untouched. See the first block in the body.
         * <p>
         * <b>Authorization.</b> Before this check the handler turned whatever string the client sent straight
         * into a {@code ResourceLocation} and stored it - any client could apply any model. Upstream decides this in
         * {@code ServerModelSession.select} ({@code
         * tmp/YesSteveModel-dev-1.20/.../model/session/server/ServerModelSession.java:147-180}): an unauthorized
         * request does <em>not</em> keep the previous selection, it resets the session to the intrinsic default
         * ({@code :163-167} calls {@code selectIntrinsicDefault}), and the protocol handler then writes that default
         * into the player's persistence ({@code network/forge/SessionProtocolHandler.java:563-573}). The port has no
         * separate session layer, so the same observable outcome is produced directly: an unauthorized selection is
         * replaced by the default selection and the player is told why. {@code api/ModelAuthorization} holds the
         * decision - "public, or granted" - and the model's access comes from the live registration table, i.e. a
         * model is restricted exactly when its effective source is {@code config/ysmu/auth}.
         */
        private static boolean handleEEP(EntityPlayerMP sender, String model, String texture) {
            // Upstream's first decision in the select handler (network/forge/SessionProtocolHandler.java:563-565):
            // `selection == null || !ServerConfig.CAN_SWITCH_MODEL.get()` answers INVALID_REQUEST and never reaches
            // session.select, i.e. the current selection stays exactly as it is. The client ignores that result
            // packet (SessionProtocolHandler.java:321-337 only warns on UNSPECIFIED), so upstream shows nothing;
            // this refusal is logged and silent for the same reason - the player learns it from the screen, which the
            // model-screen key refuses to open while switching is off.
            if (!Config.CAN_SWITCH_MODEL) {
                ysmu.LOG.info(
                    "Rejecting YSM model selection {} from {}: CanSwitchModel is off",
                    model,
                    sender.getCommandSenderName());
                return false;
            }
            ResourceLocation modelLoc = model.isEmpty() ? null : new ResourceLocation(model);
            ResourceLocation textureLoc = texture.isEmpty() ? null : new ResourceLocation(texture);
            if (modelLoc == null || textureLoc == null) {
                ysmu.LOG.info("Rejecting incomplete YSM model selection from {}", sender.getCommandSenderName());
                return false;
            }
            if (!ModelAuthorization.maySelect(sender, modelLoc)) {
                ResourceLocation defaultModel = ExtendedModelInfo.defaultModelId();
                ysmu.LOG.info(
                    "Rejecting unauthorized YSM model selection {} for {}; resetting to the default model",
                    model,
                    sender.getCommandSenderName());
                sender.addChatMessage(
                    new ChatComponentTranslation(
                        "message.yes_steve_model.auth.denied",
                        ModelIdUtil.getModelDisplayName(modelLoc)));
                applySelection(sender, defaultModel, ExtendedModelInfo.defaultTextureId(defaultModel));
                // Upstream's selectDefault/selectBuiltinDefault both drop the forced-selection exception
                // (capability/ModelSelectionService.java:48,61,70). The EEP's own keep-rule already drops it when the
                // model id changes (setModelAndTexture), but the reset must not depend on that coincidence.
                ExtendedModelInfo reset = ExtendedModelInfo.get(sender);
                if (reset != null) {
                    reset.clearIgnoreGrants();
                }
                return false;
            }
            applySelection(sender, modelLoc, textureLoc);
            return true;
        }
    }

    /**
     * Writes one server-authoritative selection and propagates it.
     * <p>
     * Shared by the packet path above and by the revoke path of {@code /ysm auth remove|clear}, which resets a player
     * whose model is no longer authorized - the same split upstream has between its packet handler and
     * {@code AuthCommand}'s reset, both funnelling into {@code ControlHandler.applyAcceptedModelSelection}
     * ({@code network/forge/ControlHandler.java:206-230}).
     * <p>
     * A <b>model</b> change also drops whatever extra animation the player had playing: the persisted name outlives the
     * model that declared it and this side cannot tell whether the new one declares it, which is upstream's reason for
     * stopping the animation on a FULL state update ({@code network/forge/PlayerStateHandler.java:318-326}). A
     * texture-only change leaves it alone - the model, hence its animation vocabulary, is the same one.
     */
    public static void applySelection(EntityPlayerMP sender, ResourceLocation modelLoc, ResourceLocation textureLoc) {
        ExtendedModelInfo modelInfo = ExtendedModelInfo.get(sender);
        if (modelInfo != null) {
            // Read before the write: setModelAndTexture overwrites the id (ExtendedModelInfo.java:72).
            ResourceLocation previousModelId = modelInfo.getModelId();
            modelInfo.setModelAndTexture(modelLoc, textureLoc);
            // This method is also the command/revoke authority path. Retire the previous producer even when the
            // model id is unchanged; packet callers install their accepted token immediately after returning.
            modelInfo.setSelectionIntent(0L);
            // Stopping the extra animation is part of upstream's FULL player-state update
            // (tmp/YesSteveModel-dev-1.20/.../network/forge/PlayerStateHandler.java:318-326: an explicit "stopped"
            // section at :319-320, and with no animation section at all `capability.stopExtraAnimation()` at :325), and
            // a change of the authoritative model is exactly what forces that update:
            // PlayerStateReportPlanner.java:111-123 sets `animationId = ""` and `needsFull = true` when the model hash
            // differs, so the name never survives a model switch. Dropping it is the only thing this side can do: the
            // persisted EEP carries the old name across models and the server cannot answer "does the new model declare
            // this clip" (the same argument as SetPlayAnimation's class javadoc:38-43), so the name must not be
            // validated here, it must be cleared. A leftover name is not cosmetic either - the flag it is paired with
            // backs `ctrl.playing_extra_animation` in the controller-condition path, so a clip the new model does not
            // declare keeps the model off its idle/walk state (an A-pose) until the player moves - the movement half
            // that masked this (client/ClientEventHandler.java:651-665).
            // Only a model-id change clears, which is upstream's own form of its write funnel: it reads the id before
            // the write and stops only when the id moved - `var previousModelId = persistence.getModelId();
            // persistence.setCommandSelection(...); if (!Objects.equals(previousModelId, persistence.getModelId()))
            // persistence.stopAnimation(player);` (SessionProtocolHandler.java:438-442). A texture-only change
            // therefore keeps playing, which is right: the model, hence its animation vocabulary, is the same one.
            // The client still judges the name again before it plays it - AnimationManager#predicateCap hands it to
            // playIfPresent (client/animation/AnimationManager.java:312-323), which answers STOP for a name that model
            // does not declare. No new state is introduced here: both writer methods mark the EEP dirty, and the
            // existing per-tick drain publishes the whole EEP, this flag included
            // (event/CommonEventHandler.java:543-549 -> SyncModelInfo).
            if (!Objects.equals(previousModelId, modelInfo.getModelId())) {
                modelInfo.stopAnimation();
            }
        }
        // The renderer lets an NPC override win over the player's own selection, so an explicit self
        // selection must drop any stale override for the same player or the picker looks broken.
        if (NPCData.contains(sender)) {
            NPCData.remove(sender);
            NetworkHandler.broadcastNpcDataRemoval(sender, sender.getEntityId());
        }
        // The vehicle this player owns carries the model they had when they mounted, so a model change while
        // riding has to rewrite it - upstream re-runs onVehicleSetModel from its own model-update path
        // (event/CapabilityEvent.java:198-211).
        S2CVehicleModelState.onOwnerModelChanged(sender);
        // phase78: a model change rebuilds the roaming baseline. Upstream broadcasts a FULL player state after an
        // accepted selection (network/forge/ControlHandler.java:169-193 -> PlayerStateHandler.sendAuthoritativeFull),
        // and the client needs that self FULL before it may report DELTAs (ServerModelSession:98-119); this port has no
        // session layer, so the same push is issued from here (and from login/join/clone in CommonEventHandler).
        // A texture-only change also lands here and re-pushes the same namespace, which is harmless and keeps the
        // "selection accepted -> authoritative state" pairing in one place.
        S2CRoamingState.broadcastFull(sender);
    }
}
