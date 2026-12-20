package com.fox.ysmu.network.message;

import java.util.Map;
import java.util.Objects;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.ModelAuthorization;
import com.fox.ysmu.data.NPCData;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.eep.ExtendedRoamingVariables;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.ServerSelectionService;
import com.fox.ysmu.model.ServerSelectionService.Selection;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.PublishedModelId;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.PlayerBinding;
import com.fox.ysmu.network.PlayerStateTrace;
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
    private Map<String, Double> initialRoaming = Map.of();
    private boolean parsed;
    private Request request;

    /** Identity and binding belong to the original sender, including while startup publication is pending. */
    public record Request(String identity, long playerInstance, boolean directiveResponse) {}

    public SetModelAndTexture() {}

    public SetModelAndTexture(ResourceLocation modelId, ResourceLocation selectTexture) {
        this(modelId, selectTexture, 0L);
    }

    public SetModelAndTexture(ResourceLocation modelId, ResourceLocation selectTexture, long intentId) {
        this(modelId, selectTexture, intentId, Map.of());
    }

    public SetModelAndTexture(ResourceLocation modelId, ResourceLocation selectTexture, long intentId,
        Map<String, Double> initialRoaming) {
        this(modelId, selectTexture, intentId, initialRoaming, new Request("", 0L, false));
    }

    public SetModelAndTexture(ResourceLocation modelId, ResourceLocation selectTexture, long intentId,
        Map<String, Double> initialRoaming, Request request) {
        this.request = Objects.requireNonNull(request);
        this.initialRoaming = Map.copyOf(initialRoaming);
        this.modelId = modelId.toString();
        this.selectTexture = selectTexture.toString();
        this.intentId = intentId;
        this.parsed = true;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        parsed = false;
        initialRoaming = Map.of();
        try {
            String model = ByteBufUtils.readUTF8String(buf);
            String texture = ByteBufUtils.readUTF8String(buf);
            long intent = buf.readLong();
            var initial = RoamingPacket.read(buf);
            String identity = ByteBufUtils.readUTF8String(buf);
            long instance = buf.readLong();
            int response = buf.readUnsignedByte();
            if (!model.isEmpty() && model.length() <= 1024
                && !texture.isEmpty()
                && texture.length() <= model.length() + 257
                && (identity.isEmpty() || "default".equals(identity) || ModelId.isValid(identity))
                && instance >= 0L
                && response <= 1
                && intent >= 0L
                && initial != null
                && (intent != 0L || initial.isEmpty())
                && !buf.isReadable()) {
                request = new Request(identity, instance, response == 1);
                modelId = model;
                selectTexture = texture;
                intentId = intent;
                initialRoaming = Map.copyOf(initial);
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
        RoamingPacket.write(buf, initialRoaming);
        ByteBufUtils.writeUTF8String(buf, request.identity());
        buf.writeLong(request.playerInstance());
        buf.writeBoolean(request.directiveResponse());
    }

    boolean isParsed() {
        return parsed;
    }

    Map<String, Double> initialRoaming() {
        return initialRoaming;
    }

    public static boolean applyFromClient(EntityPlayerMP sender, String model, String texture, long intent) {
        return applyFromClient(sender, model, texture, intent, false);
    }

    public static boolean applyFromClient(EntityPlayerMP sender, String model, String texture, long intent,
        boolean quiet) {
        return applyFromClient(sender, model, texture, intent, quiet, Map.of());
    }

    public static boolean applyFromClient(EntityPlayerMP sender, String model, String texture, long intent,
        boolean quiet, Map<String, Double> initialRoaming) {
        return applyFromClient(sender, model, texture, intent, quiet, initialRoaming, null);
    }

    /**
     * PlayerStateHandler.java:68-109,149-170 and ServerModelSession.java:105-114. A fresh request consumes
     * its sequence even on business rejection. The port sends a texture delta in this same packet, with
     * the existing token: refusing that delta leaves the prior selection and its dictionary untouched.
     */
    public static boolean applyFromClient(EntityPlayerMP sender, String model, String texture, long intent,
        boolean quiet, Map<String, Double> initialRoaming, Request request) {
        if (!ModelSession.active(sender) || intent <= 0L || ServerModelManager.isStartupReloading()) return false;
        if (request != null && !currentInstance(sender, request)) return false;
        var info = ExtendedModelInfo.get(sender);
        if (info == null) return false;
        boolean response = request != null && request.directiveResponse();
        boolean delta = !response && intent == info.getSelectionIntent();
        if (!delta && !ModelSession.observeSelectionRequest(sender, intent)) return false;
        var selected = ServerSelectionService.requested(
            new ResourceLocation(model),
            new ResourceLocation(texture),
            request == null ? null : request.identity());
        boolean allowed = selected != null && switchAllowed(selected, response, Config.CAN_SWITCH_MODEL);
        boolean authorized = allowed && ModelAuthorization.maySelect(sender, selected.model());
        if (delta) {
            if (!authorized || !sameTarget(info, selected)
                || info.getSelectTexture()
                    .equals(selected.texture()))
                return false;
            info.setSelectTexture(selected.texture());
            return true;
        }
        if (response) {
            if (!authorized || !sameTarget(info, selected)
                || !info.getSelectTexture()
                    .equals(selected.texture()))
                return false;
            selected = new Selection(
                selected.model(),
                selected.texture(),
                selected.identity(),
                info.getSelectionLocation());
        } else if (!authorized) {
            if (allowed) sender.addChatMessage(
                new ChatComponentTranslation(
                    "message.yes_steve_model.auth.denied",
                    ModelIdUtil.getModelDisplayName(selected.model())));
            assign(sender, ServerSelectionService.intrinsic(), quiet);
            PlayerStateTrace.selection(
                sender.getEntityId(),
                selected == null ? "unknown" : selected.identity(),
                intent,
                false,
                selected == null ? "INVALID_REQUEST" : allowed ? "UNAUTHORIZED" : "switch-disabled");
            return true;
        }
        selected.commit(info, intent);
        PlayerStateTrace.selection(sender.getEntityId(), selected.identity(), intent, true, "ACCEPTED");
        replaceProjection(sender, selected.model(), initialRoaming);
        if (!quiet) {
            if (response) S2CRoamingState.broadcastFull(sender);
            else publishSelectionPropagation(sender, true);
        }
        return true;
    }

    private static boolean currentInstance(EntityPlayerMP sender, Request request) {
        return request.playerInstance() > 0L
            && request.playerInstance() == PlayerBinding.current(sender.playerNetServerHandler);
    }

    static boolean switchAllowed(Selection target, boolean response, boolean canSwitch) {
        return canSwitch || response || target.identity() == PublishedModelId.INTRINSIC_DEFAULT;
    }

    private static boolean sameTarget(ExtendedModelInfo info, Selection selected) {
        return selected.model()
            .equals(info.getModelId()) && Objects.equals(selected.identity(), info.getSelection());
    }

    private static void replaceProjection(EntityPlayerMP player, ResourceLocation model, Map<String, Double> values) {
        var declarations = ServerModelManager.configDeclarationsFor(model);
        var store = ExtendedRoamingVariables.get(player);
        if (declarations != null && store != null) store.replace(declarations.roamingKey(model.toString()), values);
    }

    public static class Handler implements IMessageHandler<SetModelAndTexture, IMessage> {

        @Override
        public IMessage onMessage(SetModelAndTexture message, MessageContext ctx) {
            try {
                EntityPlayerMP sender = ctx.getServerHandler().playerEntity;
                if (sender == null || !message.parsed) return null;
                String model = message.modelId;
                String texture = message.selectTexture;
                long intent = message.intentId;
                var initial = message.initialRoaming;
                var request = message.request;
                DeferredWork.server(() -> {
                    if (!ServerModelManager.isCurrentConnection(sender) || !ModelSession.active(sender)
                        || !currentInstance(sender, request)
                        || intent <= 0L) return;
                    if (!ServerModelManager.deferStartupSelection(sender, model, texture, intent, initial, request))
                        applyFromClient(sender, model, texture, intent, false, initial, request);
                });
            } catch (RuntimeException invalid) {
                ysmu.LOG.warn("Ignoring malformed YSM set-model packet", invalid);
            }
            return null;
        }
    }

    /** SessionProtocolHandler.java:363-385. Neither PENDING nor DECLINE participates in passive recovery. */
    public static boolean restoreSelection(EntityPlayerMP player, boolean quiet) {
        var info = ExtendedModelInfo.get(player);
        if (info == null
            || !ModelSession.active(player) && (!info.isMandatory() || ModelSession.channelPresent(player)))
            return false;
        var restored = ServerSelectionService.restore(info, model -> ModelAuthorization.maySelect(player, model));
        if (restored == null) return false;
        boolean initialized = !info.hasSelection();
        boolean sameIdentity = restored.identity() != null && restored.identity()
            .equals(info.getSelection());
        boolean sameKey = restored.model()
            .equals(info.getModelId());
        // Establishing the saved selection's stable identity or initializing a fresh login is not an explicit
        // model switch. In particular it must not clear an existing 1.7 NPC override.
        if (sameIdentity || initialized || info.getSelection() == null && sameKey) {
            restored.commit(info, sameIdentity ? info.getSelectionIntent() : 0L);
            // EntityModelInfoCapability.java:56-71. The vehicle follows a moved address through its
            // own snapshot. Only a different selection can displace an NPC override during replay.
            if (!quiet && sameIdentity) S2CRoamingState.broadcastFull(player);
            return false;
        }
        if (restored.identity() == PublishedModelId.INTRINSIC_DEFAULT
            && !ModelAuthorization.maySelect(player, info.getModelId()))
            player.addChatMessage(
                new ChatComponentTranslation(
                    "message.yes_steve_model.auth.reset",
                    ModelIdUtil.getModelDisplayName(info.getModelId())));
        assign(player, restored, quiet);
        return true;
    }

    public static void applyCommandSelection(EntityPlayerMP sender, ResourceLocation model, ResourceLocation texture,
        boolean intrinsic) {
        var info = ExtendedModelInfo.get(sender);
        if (info == null) return;
        info.setMandatory(true);
        assign(sender, ServerSelectionService.assignment(model, texture, intrinsic), false);
        PlayerStateTrace.assignment(sender.getEntityId(), info.getSelection());
    }

    public static void applySelection(EntityPlayerMP sender, ResourceLocation model, ResourceLocation texture) {
        applySelection(sender, model, texture, false);
    }

    public static void applySelection(EntityPlayerMP sender, ResourceLocation model, ResourceLocation texture,
        boolean quiet) {
        boolean intrinsic = ExtendedModelInfo.intrinsicDefaultModelId()
            .equals(model);
        assign(
            sender,
            intrinsic ? ServerSelectionService.intrinsic() : ServerSelectionService.assignment(model, texture, false),
            quiet);
    }

    private static void assign(EntityPlayerMP sender, Selection selection, boolean quiet) {
        var info = ExtendedModelInfo.get(sender);
        if (info == null) return;
        selection.commit(info, 0L);
        replaceProjection(sender, selection.model(), Map.of());
        if (!quiet) publishSelectionPropagation(sender, true);
    }

    /**
     * Publishes the NPC, vehicle and roaming consequences of a selection that was applied (quietly or not) to
     * {@code sender}. The live path calls this immediately; the startup replay calls it in the global world-state
     * phase, after every connection's selection and authorization result are settled.
     */
    public static void publishSelectionPropagation(EntityPlayerMP sender, boolean roamingFull) {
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
        if (!roamingFull) {
            return;
        }
        // Publish only after committing the complete projection, including during staged startup replay.
        S2CRoamingState.broadcastFull(sender);
    }
}
