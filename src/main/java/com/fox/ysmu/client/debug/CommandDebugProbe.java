package com.fox.ysmu.client.debug;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import net.minecraft.client.Minecraft;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.event.ClientChatReceivedEvent;
import net.minecraftforge.client.event.RenderPlayerEvent;
import net.minecraftforge.common.MinecraftForge;

import com.fox.ysmu.Config;
import com.fox.ysmu.Tags;
import com.fox.ysmu.api.ModelAuthorization;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.condition.InnerClassify;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.eep.ExtendedAuthModels;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.catalog.ServerModelSelectors;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;

/** Opt-in acceptance through the real chat transport. Never dispatches commands on a remote server. */
public final class CommandDebugProbe implements AutoCloseable {

    private static final String TAG = "[YSMU-DEBUG][COMMANDS]";
    private static final String PREFIX = "commands.yes_steve_model.";
    private static final String SUMMARY = "Export-all: total=1, success=1, failed=0, skipped=0, unprocessed=0";
    private static final ResourceLocation REVIEW = new ResourceLocation(ysmu.MODID, "review_runtime");
    private static final ResourceLocation LOCKED = new ResourceLocation(ysmu.MODID, "review_locked");
    private static final ResourceLocation AMBER = ModelIdUtil.getSubModelId(REVIEW, "zz_amber.png");
    private static final ResourceLocation ORIGINAL = ModelIdUtil.getSubModelId(REVIEW, "texture.png");

    private enum Step {
        START,
        PING,
        DEFAULT_SKIN,
        SELECT,
        DISABLE,
        ENABLE,
        DENY,
        GRANT,
        WEAR,
        REVOKE,
        GRANT_AGAIN,
        WEAR_AGAIN,
        CLEAR,
        EXPORT,
        BATCH,
        RESTORE
    }

    private record Selection(ResourceLocation model, ResourceLocation texture, long intent, String animation,
        int replay, boolean playing) {

        static Selection of(ExtendedModelInfo info) {
            return new Selection(
                info.getModelId(),
                info.getSelectTexture(),
                info.getSelectionIntent(),
                info.getAnimation(),
                info.getAnimationReplayCount(),
                info.isPlayAnimation());
        }
    }

    private record State(Selection selection, boolean disabled, boolean granted, boolean allowed) {}

    private final Minecraft mc;
    private final String playerName;
    private final ResourceLocation restoreModel;
    private final ResourceLocation restoreTexture;
    private final Path single;
    private final Path exported;
    private final int oldCamera;
    private Step step = Step.START;
    private int ticks;
    private int customDraws;
    private int vanillaDraws;
    private int commands;
    private Selection producer;
    private CompletableFuture<State> observation;
    private volatile String reply = "";
    private volatile String lastMessage = "";
    private boolean closed;

    CommandDebugProbe(Minecraft mc, File output, ResourceLocation restoreModel) {
        this.mc = mc;
        this.restoreModel = restoreModel;
        this.restoreTexture = info().getSelectTexture();
        this.playerName = mc.thePlayer.getCommandSenderName();
        this.oldCamera = mc.gameSettings.thirdPersonView;
        var game = mc.mcDataDir.toPath()
            .toAbsolutePath()
            .normalize();
        var captures = output.toPath()
            .toAbsolutePath()
            .normalize();
        single = captures.resolve("export-single.mxc");
        exported = game.resolve("config/ysmu/export/local/review_runtime.mxc");
        check(
            mc.isIntegratedServerRunning() && game.resolveSibling("shots")
                .equals(captures)
                && Files.isRegularFile(game.resolve(".ysmu-command-review"))
                && Files.isRegularFile(game.resolve("config/ysmu/auth/review_locked/ysm.json"))
                && !Files.exists(single)
                && !Files.exists(exported),
            "prepare a fresh isolated fixture with --commands");
        check(restoreModel.equals(info().getModelId()) && !REVIEW.equals(restoreModel), "missing replacement model");
        MinecraftForge.EVENT_BUS.register(this);
        mc.gameSettings.thirdPersonView = 2;
        ysmu.LOG.info("{} START player={} replacement={}", TAG, playerName, restoreModel);
    }

    @SubscribeEvent
    public void chat(ClientChatReceivedEvent event) {
        if (closed || event.message == null) return;
        String text = event.message.getUnformattedText();
        if (event.message instanceof ChatComponentTranslation translated) {
            String key = translated.getKey();
            if (key.equals("message.yes_steve_model.client.ping_result") && text.contains(Tags.VERSION)) {
                reply = "ping";
            } else if (key.startsWith(PREFIX)) {
                reply = key.substring(PREFIX.length());
            }
        } else if (text.startsWith("Export-all:")) {
            reply = text;
        }
        lastMessage = text;
    }

    // CustomHumanoidEntity.java:152-164. The presentation flag must change the actual player render route.
    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public void render(RenderPlayerEvent.Pre event) {
        if (closed || event.entityPlayer != mc.thePlayer || info().isDisabled() != (step == Step.DISABLE)) return;
        if (event.isCanceled()) customDraws++;
        else vanillaDraws++;
    }

    boolean tick() {
        check(
            mc.isIntegratedServerRunning() && mc.thePlayer != null
                && playerName.equals(mc.thePlayer.getCommandSenderName()),
            "lost integrated player");
        if (++ticks > 20 * 180) check(
            false,
            "timeout client=" + Selection
                .of(info()) + " disabled=" + info().isDisabled() + " reply=" + reply + " last=" + lastMessage);
        if (reply.equals("export.failure") || reply.startsWith("Export-all:") && !SUMMARY.equals(reply))
            check(false, "export failed " + lastMessage);
        if (ticks < 10) return false;
        if (step == Step.EXPORT || step == Step.BATCH) return exportTick();
        if (observation == null) {
            // Read the EEP and current grants on their owning thread. Never wait synchronously for a server tick.
            var future = new CompletableFuture<State>();
            observation = future;
            var server = mc.getIntegratedServer();
            DeferredWork.server(() -> {
                try {
                    var player = server.getConfigurationManager()
                        .func_152612_a(playerName);
                    var info = ExtendedModelInfo.get(player);
                    if (step == Step.START) {
                        check(
                            "ysmu/review_runtime".equals(Objects.toString(ServerModelSelectors.identity(REVIEW)))
                                && "ysmu/review_locked".equals(Objects.toString(ServerModelSelectors.identity(LOCKED))),
                            "fixture identities");
                        check(
                            !ModelAuthorization.requiresAuth(REVIEW) && ModelAuthorization.requiresAuth(LOCKED),
                            "fixture access");
                    }
                    future.complete(
                        new State(
                            Selection.of(info),
                            info.isDisabled(),
                            ExtendedAuthModels.get(player)
                                .containModel(LOCKED),
                            ModelAuthorization.maySelect(player, LOCKED)));
                } catch (RuntimeException | AssertionError | LinkageError failure) {
                    future.completeExceptionally(failure);
                }
            });
            return false;
        }
        if (!observation.isDone()) return false;
        State server = observation.join();
        observation = null;
        Selection local = Selection.of(info());
        if (!local.equals(server.selection()) || info().isDisabled() != server.disabled()) return false;
        if (server.granted() != ClientModelAccess.isGranted(LOCKED) || !ClientModelAccess.requiresAuth(LOCKED))
            return false;
        check(
            server.granted() == server.allowed() && server.granted() != ClientModelAccess.needsAuth(LOCKED),
            "server and client grant gates disagree");
        // ClientCatalogSnapshot.java:40-54. Selection is always protected. Runtime content and its
        // sub-targets are protected only when the server also enables the asset gate.
        boolean runtime = server.granted() || !Config.RESTRICTED_AUTH;
        check(
            ClientModelAccess.permitsRuntimeContent(LOCKED) == runtime
                && ClientModelAccess.permitsRuntimeContent(ModelIdUtil.getMainId(LOCKED)) == runtime,
            "runtime content gate does not match server policy");
        switch (step) {
            case START -> {
                check(!ClientSelectionOwner.isLocal() && !server.granted() && !server.disabled(), "initial authority");
                ysmu.LOG.info("{} restricted assets={}", TAG, Config.RESTRICTED_AUTH);
                if (Config.RESTRICTED_AUTH)
                    check(!ClientModelManager.MODELS.containsKey(LOCKED), "restricted model registered before grant");
                check(
                    "pickaxe".equals(InnerClassify.getItemType(new ItemStack(Items.iron_pickaxe)))
                        && "axe".equals(InnerClassify.getItemType(new ItemStack(Items.iron_axe))),
                    "item classification");
                ysmu.LOG.info("{} items iron_pickaxe=pickaxe iron_axe=axe", TAG);
                send(Step.PING, "ping");
            }
            case PING -> {
                if (!reply.equals("ping")) return false;
                ysmu.LOG.info("{} ping version={}", TAG, Tags.VERSION);
                send(Step.DEFAULT_SKIN, "model set " + playerName + " review_runtime -");
            }
            case DEFAULT_SKIN -> {
                if (!reply.equals("model.set.done") || !REVIEW.equals(local.model()) || !drawn(local)) return false;
                check(
                    AMBER.equals(local.texture()) && ClientModelManager.MODELS.get(REVIEW)
                        .contains(ORIGINAL),
                    "declared non-first skin " + local.texture());
                ysmu.LOG.info("{} default texture={}", TAG, local.texture());
                check(
                    ClientSelectionOwner.get()
                        .select(REVIEW, ORIGINAL),
                    "start client producer");
                next(Step.SELECT);
            }
            case SELECT -> {
                if (local.intent() <= 0 || !ORIGINAL.equals(local.texture()) || !drawn(local)) return false;
                producer = local;
                send(Step.DISABLE, "model disable " + playerName + " true");
            }
            case DISABLE, ENABLE -> {
                boolean expected = step == Step.DISABLE;
                check(producer.equals(local), "presentation changed selection " + local);
                if (server.disabled() != expected || (expected ? vanillaDraws : customDraws) < 3) return false;
                check((expected ? customDraws : vanillaDraws) == 0, "wrong player render path");
                ysmu.LOG.info(
                    "{} disabled={} intent={} vanilla={} custom={}",
                    TAG,
                    expected,
                    local.intent(),
                    vanillaDraws,
                    customDraws);
                if (expected) send(Step.ENABLE, "model disable " + playerName + " false");
                else send(Step.DENY, "model set " + playerName + " review_locked -");
            }
            case DENY -> {
                if (!reply.equals("model.set.not_authorized")) return false;
                check(!server.granted() && producer.equals(local), "refusal changed selection");
                ysmu.LOG.info("{} unauthorized assignment refused", TAG);
                send(Step.GRANT, "auth " + playerName + " add review_locked");
            }
            case GRANT, GRANT_AGAIN -> {
                if (!server.granted() || !reply.equals("auth.add.done")) return false;
                send(step == Step.GRANT ? Step.WEAR : Step.WEAR_AGAIN, "model set " + playerName + " review_locked -");
            }
            case WEAR, WEAR_AGAIN -> {
                if (!reply.equals("model.set.done") || !LOCKED.equals(local.model()) || !drawn(local)) return false;
                check(
                    server.granted() && ClientModelManager.hasModelContent(LOCKED),
                    "wore restricted model without grant or runtime content");
                if (step == Step.WEAR) send(Step.REVOKE, "auth " + playerName + " remove review_locked");
                else send(Step.CLEAR, "auth " + playerName + " clear");
            }
            case REVOKE, CLEAR -> {
                String action = step == Step.REVOKE ? "remove" : "clear";
                if (server.granted() || !reply.equals("auth." + action + ".done")
                    || !ExtendedModelInfo.intrinsicDefaultModelId()
                        .equals(local.model()))
                    return false;
                ysmu.LOG.info("{} {} reset={} locked=true", TAG, action, local.model());
                if (step == Step.REVOKE) send(Step.GRANT_AGAIN, "auth " + playerName + " add review_locked");
                else send(Step.EXPORT, "export review_runtime");
            }
            case RESTORE -> {
                if (server.granted() || server.disabled()
                    || !restoreModel.equals(local.model())
                    || !restoreTexture.equals(local.texture())
                    || !drawn(local)) return false;
                ysmu.LOG
                    .info("{} PASS commands={} replacement={} intent={}", TAG, commands, local.model(), local.intent());
                return true;
            }
            default -> throw new IllegalStateException(step.name());
        }
        return false;
    }

    private boolean drawn(Selection local) {
        var applied = AppliedModelRegistry.applied(mc.thePlayer);
        return !ClientSelectionOwner.get()
            .isWaitingForSelectionOrInstall() && applied != null
            && ModelIdUtil.getMainId(local.model())
                .equals(applied.mainModelId())
            && local.texture()
                .equals(applied.textureId());
    }

    // ExportCommand.java:53-94. A positive receipt must correspond to an actual newly published, readable file.
    private boolean exportTick() {
        boolean batch = step == Step.BATCH;
        if (!reply.equals(batch ? SUMMARY : "export.success")) return false;
        try {
            check(Files.isRegularFile(exported) && Files.size(exported) <= 128L * 1024 * 1024, "missing export");
            byte[] data = Files.readAllBytes(exported);
            check(new MxcContainer(data).currentSchema(), "wrong export schema");
            var raw = MxcModelReader.read(data);
            var main = raw.mainEntity;
            check(
                "ysmu/review_runtime".equals(raw.properties.stableModelId)
                    && "zz_amber".equals(raw.properties.defaultTexture)
                    && main.textures.containsKey("zz_amber")
                    && main.textures.containsKey("texture"),
                "export identity or texture");
            check(
                main.physics != null && main.mainModel.bones.stream()
                    .anyMatch(b -> "ReviewMarker".equals(b.name) && "Root".equals(b.parentName) && !b.cubes.isEmpty()),
                "export lost geometry or physics");
            var animation = main.animationFiles.get("main").animations.get("review_probe");
            check(
                animation.length == 1F && animation.boneAnimations.stream()
                    .anyMatch(
                        b -> "ReviewControl".equals(b.boneName) && !b.position.isEmpty()
                            && b.position.get(0).postData[1] instanceof Number n
                            && n.floatValue() == 4F),
                "export lost pose");
            var controller = main.animationControllerFiles.stream()
                .map(f -> f.controllers.get("player.parallel_1"))
                .filter(Objects::nonNull)
                .findFirst()
                .orElseThrow();
            var initial = controller.states.stream()
                .filter(s -> "default".equals(s.name))
                .findFirst()
                .orElseThrow();
            var ready = controller.states.stream()
                .filter(s -> "ready".equals(s.name))
                .findFirst()
                .orElseThrow();
            check(
                initial.transitionEntries.size() == 2 && !initial.onEntry.isEmpty()
                    && !initial.onExit.isEmpty()
                    && ready.animationEntries.size() == 2
                    && ready.animationEntries.stream()
                        .allMatch(e -> e.name.equals("review_probe")),
                "export lost repeated controller entries");
            var image = PreviewStore.decode(raw.previewImage);
            try {
                check(image.getWidth() == 156 && image.getHeight() == 270, "export thumbnail dimensions");
                int visible = 0;
                for (int y = 0; y < image.getHeight(); y++)
                    for (int x = 0; x < image.getWidth(); x++) if ((image.getRGB(x, y) >>> 24) != 0) visible++;
                check(visible > 0 && visible < 156 * 270, "export thumbnail content");
            } finally {
                image.flush();
            }
            ysmu.LOG.info(
                "{} export={} bytes={} identity={} thumbnail=156x270 physics=true pose=4 repeated=2",
                TAG,
                batch ? "batch" : "single",
                data.length,
                raw.properties.stableModelId);
            if (batch) {
                ysmu.LOG.info("{} {}", TAG, SUMMARY);
                check(
                    ClientSelectionOwner.get()
                        .select(restoreModel, restoreTexture),
                    "restore replacement");
                next(Step.RESTORE);
            } else {
                // Archive the first artifact so a stale file cannot satisfy the batch verification.
                Files.move(exported, single);
                send(Step.BATCH, "export-all local:review_runtime");
            }
        } catch (IOException failure) {
            throw new IllegalStateException(TAG + " FAIL " + step + " could not verify " + exported, failure);
        }
        return false;
    }

    private ExtendedModelInfo info() {
        return ExtendedModelInfo.get(mc.thePlayer);
    }

    private void next(Step target) {
        step = target;
        ticks = customDraws = vanillaDraws = 0;
        reply = "";
    }

    private void send(Step target, String command) {
        next(target);
        commands++;
        ysmu.LOG.info("{} send /ysm {}", TAG, command);
        mc.thePlayer.sendChatMessage("/ysm " + command);
    }

    private void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(TAG + " FAIL " + step + " " + detail);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        MinecraftForge.EVENT_BUS.unregister(this);
        mc.gameSettings.thirdPersonView = oldCamera;
    }
}
