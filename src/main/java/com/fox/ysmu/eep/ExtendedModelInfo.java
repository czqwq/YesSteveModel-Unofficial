package com.fox.ysmu.eep; // 建议放在 eep 包下

import java.util.Objects;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import net.minecraftforge.common.IExtendedEntityProperties;

import com.fox.ysmu.Config;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

public class ExtendedModelInfo implements IExtendedEntityProperties {

    // 1. 唯一的标识符
    public final static String EXT_PROP_NAME = "ysmu_ModelInfo";

    // 用于网络同步和服务器端逻辑。
    // CU-12: End 门重生时 Forge 会直接复用同一个 EEP 实例（EntityPlayer.java:2274-2277），
    // 因此该引用必须在 init(Entity, World) 里重新绑定，否则会悬空指向旧玩家对象。
    // 注意：全类没有其它地方读取 player，保留它是为了保持 EEP 的既有形状。
    private EntityPlayer player;

    // 2. 将原 ModelInfoCapability 的字段和方法直接移到这里
    private ResourceLocation modelId = defaultModelId();
    private ResourceLocation selectTexture = defaultTextureId(modelId);
    private String animation = "idle";
    private boolean playAnimation = false;
    /**
     * See {@link #getAnimationReplayCount()}; serialized, because the client that renders is not the side that asked.
     */
    private int animationReplayCount;
    /** The count this side has already acted on; not serialized, it belongs to whoever is rendering. */
    private int consumedReplayCount;
    private boolean dirty; // dirty 标志可以保留，用于客户端渲染逻辑判断是否需要更新
    /** Connection-owned producer number; never persisted across login (upstream CommittedSelection.java:13-34). */
    private long selectionIntent;

    public long getSelectionIntent() {
        return selectionIntent;
    }

    public void setSelectionIntent(long value) {
        if (value < 0) {
            throw new IllegalArgumentException("Negative selection intent");
        }
        selectionIntent = value;
    }

    /**
     * Whether the current selection may bypass the model-authorization grant check - upstream's
     * {@code ModelInfoCapability.ignoreGrants} ({@code capability/ModelInfoCapability.java:18,43-58}). It is set only
     * by {@link #setCommandSelection} (an operator's {@code /ysm model set ... true}) and read by
     * {@link #ignoresGrantsFor(ResourceLocation)}, which the selection gate, the asset gate
     * ({@code api/ModelAuthorization.canRequest}) and the two revoke paths of {@code /ysm auth} all consult.
     * <p>
     * It is stored per player rather than per session because upstream's reason for it is exactly that: an operator's
     * forced selection must survive a logout, a restart and a catalog reload, which is also why upstream writes it to
     * NBT ({@code ModelInfoCapability.java:179,197}). The port's counterpart of upstream's {@code mandatory} flag is
     * deliberately absent: that flag exists to push a selection to a client without the mod channel
     * ({@code event/CapabilityEvent.java:138,169,200}), and this port's sync has no such gate, so carrying it would be
     * dead state (AGENTS.md).
     */
    private boolean ignoreGrants;

    public ExtendedModelInfo(EntityPlayer player) {
        this.player = player;
    }

    public void setModelAndTexture(ResourceLocation modelId, ResourceLocation selectTexture) {
        // N-1（EEP 半边）：拒绝 null，而不是把它存进 EEP。调用方 network/message/SetModelAndTexture.java:65-66
        // 会把空串映射成 null 再传进来；存 null 会让 saveNBTData 的 toString() 在下次存档/登出时 NPE
        // （该异常只能在本文件关闭），也会让渲染与贴图查找拿到 null。语义：整次调用被忽略，
        // 保留上一次的有效选择（而不是把玩家的模型/贴图置空）。
        if (modelId == null || selectTexture == null) {
            ysmu.LOG.warn(
                "Ignoring YSM model selection with a null id (model={}, texture={}); keeping the previous selection",
                modelId,
                selectTexture);
            return;
        }
        // 上游 ModelInfoCapability.setModelAndTexture:26-35：普通选择只有在"选的还是同一个模型"时才保留
        // ignoreGrants，换一个模型就作废——强制选择是绑定在具体模型上的，不是一张永久通行证。
        boolean keepIgnoreGrants = this.ignoreGrants && modelId.equals(this.modelId);
        boolean sameModel = Objects.equals(this.modelId, modelId);
        this.modelId = modelId;
        this.selectTexture = selectTexture;
        // Upstream ClientSelectionOwner keeps the committed producer for a texture-only change
        // (model/selection/ClientSelectionOwner.java:313-317, 535-560). A model change starts a
        // new selection; its caller installs the new token immediately after this method returns.
        if (!sameModel) {
            this.selectionIntent = 0L;
        }
        this.ignoreGrants = keepIgnoreGrants;
        markDirty();
    }

    /**
     * The command form of a selection: {@code /ysm model set <targets> <model> <texture> [ignore_auth]} - upstream's
     * {@code ModelInfoCapability.setCommandSelection} ({@code capability/ModelInfoCapability.java:38-53}), minus its
     * {@code mandatory} flag (see the field note).
     *
     * @param ignoreGrants whether this selection may bypass the grant check for as long as it is the current one
     */
    public void setCommandSelection(ResourceLocation modelId, ResourceLocation selectTexture, boolean ignoreGrants) {
        setModelAndTexture(modelId, selectTexture);
        if (this.modelId != null && this.modelId.equals(modelId)) {
            this.ignoreGrants = ignoreGrants;
            markDirty();
        }
    }

    /**
     * Whether the current selection may ignore the grant table for {@code modelId}; upstream's
     * {@code ModelInfoCapability.ignoresGrantsFor:56-58}
     * ({@code ignoreGrants && Objects.equals(this.modelId, modelId)}).
     */
    public boolean ignoresGrantsFor(ResourceLocation modelId) {
        return this.ignoreGrants && modelId != null && modelId.equals(this.modelId);
    }

    /**
     * Drops the forced-selection exception. Upstream's {@code clearIgnoreGrants} is package-private because its only
     * callers live in the same package ({@code ModelSelectionService.java:48,61,70}, all three on a path that resolves
     * the default selection); here it is public because the port's equivalent callers sit in {@code network.message}
     * and {@code command}.
     */
    public void clearIgnoreGrants() {
        if (this.ignoreGrants) {
            this.ignoreGrants = false;
            markDirty();
        }
    }

    public void copyFrom(ExtendedModelInfo source) {
        // N-1：防御性拷贝 —— 即使 source 来自旧实例/异常路径，也不把 null 带进本实例。
        if (source.modelId != null) {
            this.modelId = source.modelId;
        }
        if (source.selectTexture != null) {
            this.selectTexture = source.selectTexture;
        }
        this.animation = source.animation;
        this.playAnimation = source.playAnimation;
        this.animationReplayCount = source.animationReplayCount;
        this.ignoreGrants = source.ignoreGrants;
        markDirty();
    }

    public ResourceLocation getModelId() {
        return modelId;
    }

    public ResourceLocation getSelectTexture() {
        return selectTexture;
    }

    public void setSelectTexture(ResourceLocation selectTexture) {
        // N-1：同 setModelAndTexture，拒绝 null 并保留上一次的有效贴图。
        if (selectTexture == null) {
            ysmu.LOG.warn("Ignoring YSM texture selection with a null id; keeping the previous texture");
            return;
        }
        this.selectTexture = selectTexture;
        markDirty();
    }

    public void playAnimation(String animation) {
        this.animation = animation;
        this.playAnimation = true;
        // A-05: every request counts, including one that names the animation already showing. The name alone cannot
        // express "play it again", and the engine's setAnimation is a no-op while it already holds that builder -
        // which is why a second press of the same emote key left the model parked on the clip's last frame.
        this.animationReplayCount++;
        markDirty();
    }

    /**
     * A-05: how many times a play-animation has been requested. Upstream carries the same fact as a dirty flag that
     * {@code CapPredicate} consumes and turns into {@code indicateReload()}
     * ({@code client/animation/predicate/CapPredicate.java:23-28}); a counter rather than a boolean so a later,
     * unrelated sync cannot replay a stale request.
     */
    public int getAnimationReplayCount() {
        return animationReplayCount;
    }

    /**
     * Whether this client still has to act on a play-animation request; answers {@code true} at most once per request.
     */
    public boolean consumeReplayRequest() {
        if (animationReplayCount == consumedReplayCount) {
            return false;
        }
        consumedReplayCount = animationReplayCount;
        return true;
    }

    public void stopAnimation() {
        this.playAnimation = false;
        markDirty();
    }

    public String getAnimation() {
        return animation;
    }

    public boolean isPlayAnimation() {
        return playAnimation;
    }

    public void markDirty() {
        this.dirty = true;
    }

    public boolean isDirty() {
        return dirty;
    }

    public void setDirty(boolean dirty) {
        this.dirty = dirty;
    }

    // 3. 静态辅助方法
    /**
     * The intrinsic default model id: the pair the field initialisers above start a fresh selection with, named once
     * so the authorization reset ({@code api/ModelAuthorization}, {@code command/YsmCommand}'s {@code auth} family)
     * cannot drift from it.
     * <p>
     * This is the port's rendering of upstream's "intrinsic default": {@code ModelSelectionService.selectDefault}
     * ({@code tmp/YesSteveModel-dev-1.20/.../capability/ModelSelectionService.java:15-31}) resolves
     * {@code ServerConfig.DEFAULT_MODEL_PATH} plus {@code DEFAULT_MODEL_TEXTURE}, and the session accepts
     * {@code Selection.IntrinsicDefault} without a grant check
     * ({@code model/session/server/ServerModelSession.java:153-156}).
     */
    public static ResourceLocation defaultModelId() {
        return new ResourceLocation(ysmu.MODID, ModelIdUtil.getInternalModelId(Config.DEFAULT_MODEL_ID));
    }

    /** The default texture id of {@code modelId}: the configured {@code Config.DEFAULT_MODEL_TEXTURE} sub-id. */
    public static ResourceLocation defaultTextureId(ResourceLocation modelId) {
        return ModelIdUtil.getSubModelId(modelId, Config.DEFAULT_MODEL_TEXTURE);
    }

    /**
     * 将 EEP 注册到玩家身上
     */
    public static void register(EntityPlayer player) {
        player.registerExtendedProperties(EXT_PROP_NAME, new ExtendedModelInfo(player));
    }

    /**
     * 从玩家身上获取 EEP 实例
     */
    public static ExtendedModelInfo get(EntityPlayer player) {
        return (ExtendedModelInfo) player.getExtendedProperties(EXT_PROP_NAME);
    }

    // 4. 实现 IExtendedEntityProperties 接口的方法

    /**
     * 将数据保存到 NBT
     * 这个方法会把所有字段打包到一个独立的 NBTTagCompound 中，避免命名冲突
     */
    @Override
    public void saveNBTData(NBTTagCompound compound) {
        NBTTagCompound properties = new NBTTagCompound();
        // N-1：即使将来有绕过两个 setter 的路径让字段为 null（旧实例、反射、未来的新调用方），
        // 存档也不能 NPE —— 空串会被 loadNBTData 读成空 ResourceLocation，而不是抛异常。
        properties.setString("model_id", this.modelId == null ? "" : this.modelId.toString());
        properties.setString("select_texture", this.selectTexture == null ? "" : this.selectTexture.toString());
        properties.setString("animation", this.animation);
        properties.setBoolean("play_animation", this.playAnimation);
        properties.setInteger("animation_replay_count", this.animationReplayCount);
        // 上游写的是 "ignore_grants"（ModelInfoCapability.java:179），这里保持同一个键名与同一个读回语义
        // （:197：没有模型 id 时为 false，所以一条没有选择的选择不算强制选择）。
        properties.setBoolean("ignore_grants", this.ignoreGrants);

        compound.setTag(EXT_PROP_NAME, properties);
    }

    /**
     * 从 NBT 读取数据
     */
    @Override
    public void loadNBTData(NBTTagCompound compound) {
        if (compound.hasKey(EXT_PROP_NAME)) {
            NBTTagCompound properties = compound.getCompoundTag(EXT_PROP_NAME);
            this.modelId = new ResourceLocation(properties.getString("model_id"));
            this.selectTexture = new ResourceLocation(properties.getString("select_texture"));
            this.animation = properties.getString("animation");
            this.playAnimation = properties.getBoolean("play_animation");
            // A missing key reads as 0, which is the right default for an older sender.
            this.animationReplayCount = properties.getInteger("animation_replay_count");
            this.ignoreGrants = properties.getBoolean("ignore_grants");
        }
    }

    @Override
    public void init(Entity entity, World world) {
        // CU-12: 重新绑定玩家引用。End 门重生时 Forge 直接复用同一实例
        // （EntityPlayer.java:2274-2277 的 this.extendedProperties = p_71049_1_.extendedProperties 后逐个 init），
        // 若不在此更新，#player 会一直指向旧玩家对象。
        if (entity instanceof EntityPlayer) {
            this.player = (EntityPlayer) entity;
        }
    }
}
