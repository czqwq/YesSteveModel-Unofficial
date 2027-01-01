package com.fox.ysmu.eep;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import javax.annotation.Nullable;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import net.minecraftforge.common.IExtendedEntityProperties;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.PublishedModelId;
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

    // The 1.7 renderer still consumes a resource key. ModelInfoCapability.java:15-36,178-203
    // stores the committed publication separately, including the original, case-sensitive address.
    private ResourceLocation modelId;
    private ResourceLocation selectTexture;
    private PublishedModelId selection;
    private CatalogLocation selectionLocation;
    private boolean mandatory;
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

    // 9f11443 ModelInfoCapability.java:116-127,156-158. Presentation has its own update channel.
    private boolean disabled;
    private boolean flagsDirty;

    public void setDisabled(boolean value) {
        if (disabled != value) {
            disabled = value;
            flagsDirty = true;
        }
    }

    public boolean isDisabled() {
        return disabled;
    }

    public boolean consumeFlagsDirty() {
        boolean changed = flagsDirty;
        flagsDirty = false;
        return changed;
    }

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
        boolean sameModel = Objects.equals(this.modelId, modelId);
        this.modelId = modelId;
        this.selectTexture = selectTexture;
        // Upstream ClientSelectionOwner keeps the committed producer for a texture-only change
        // (model/selection/ClientSelectionOwner.java:313-317, 535-560). A model change starts a
        // new selection; its caller installs the new token immediately after this method returns.
        if (!sameModel) {
            this.selectionIntent = 0L;
            selection = null;
            selectionLocation = null;
        }
        markDirty();
    }

    public boolean hasSelection() {
        return modelId != null;
    }

    @Nullable
    public PublishedModelId getSelection() {
        return selection;
    }

    @Nullable
    public ModelId getSelectionIdentity() {
        return selection instanceof PublishedModelId.Model ordinary ? ordinary.hash() : null;
    }

    @Nullable
    public CatalogLocation getSelectionLocation() {
        return selectionLocation;
    }

    public void commitSelection(ResourceLocation model, ResourceLocation texture, @Nullable PublishedModelId id,
        @Nullable CatalogLocation location, long intent) {
        Objects.requireNonNull(model);
        Objects.requireNonNull(texture);
        setSelectionIntent(intent);
        modelId = model;
        selectTexture = texture;
        selection = id;
        selectionLocation = id instanceof PublishedModelId.Model ? location : null;
        markDirty();
    }

    public void setMandatory(boolean value) {
        mandatory = value;
    }

    public boolean isMandatory() {
        return mandatory;
    }

    /** Compatibility entry for 1.7 callers. The last argument no longer grants any access. */
    @Deprecated
    public void setCommandSelection(ResourceLocation modelId, ResourceLocation selectTexture, boolean ignored) {
        setModelAndTexture(modelId, selectTexture);
        if (modelId != null && selectTexture != null) {
            mandatory = true;
            selectionIntent = 0L;
        }
    }

    /** 9f11443 does not grant exemptions to individual selections. */
    @Deprecated
    public boolean ignoresGrantsFor(ResourceLocation modelId) {
        return false;
    }

    @Deprecated
    public void clearIgnoreGrants() {}

    public void copyFrom(ExtendedModelInfo source) {
        // ModelInfoCapability.java:81-92. The new player instance never owns the old producer.
        this.modelId = source.modelId;
        this.selectTexture = source.selectTexture;
        this.selection = source.selection;
        this.selectionLocation = source.selectionLocation;
        this.selectionIntent = 0L;
        this.mandatory = source.mandatory;
        this.animation = source.animation;
        this.playAnimation = source.playAnimation;
        this.animationReplayCount = source.animationReplayCount;
        this.disabled = source.disabled;
        this.flagsDirty = true;
        markDirty();
    }

    public ResourceLocation getModelId() {
        return modelId == null ? defaultModelId() : modelId;
    }

    public ResourceLocation getSelectTexture() {
        return selectTexture == null ? defaultTextureId(getModelId()) : selectTexture;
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

    /** Compatibility view for the renderer before ModelSelectionService.initialize has run. */
    public static ResourceLocation defaultModelId() {
        return new ResourceLocation(ysmu.MODID, ModelIdUtil.getInternalModelId(Config.DEFAULT_MODEL_ID));
    }

    /** PublishedModelId.INTRINSIC_DEFAULT is independent of the configured initial player selection. */
    public static ResourceLocation intrinsicDefaultModelId() {
        return new ResourceLocation(ysmu.MODID, "default");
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
        saveData(compound, true);
    }

    /** The tracking packet carries the render keys, never private persistence and recovery data. */
    public void saveSyncData(NBTTagCompound compound) {
        saveData(compound, false);
    }

    private void saveData(NBTTagCompound compound, boolean persistent) {
        NBTTagCompound properties = new NBTTagCompound();
        properties.setString("model_id", persistent && modelId == null ? "" : getModelId().toString());
        properties
            .setString("select_texture", persistent && selectTexture == null ? "" : getSelectTexture().toString());
        if (persistent) {
            if (selection != null) properties.setString("stable_model_id", selection.toString());
            // SelectionLocationNbt.java:15-29. A UTF-8 byte array avoids NBT's 65535-byte modified UTF limit.
            if (selectionLocation != null) properties.setByteArray(
                "model_location",
                selectionLocation.value()
                    .getBytes(StandardCharsets.UTF_8));
            properties.setBoolean("mandatory", mandatory);
        }
        properties.setString("animation", this.animation);
        properties.setBoolean("play_animation", this.playAnimation);
        properties.setInteger("animation_replay_count", this.animationReplayCount);
        properties.setBoolean("disabled", disabled);

        compound.setTag(EXT_PROP_NAME, properties);
    }

    /**
     * 从 NBT 读取数据
     */
    @Override
    public void loadNBTData(NBTTagCompound compound) {
        if (compound.hasKey(EXT_PROP_NAME)) {
            NBTTagCompound properties = compound.getCompoundTag(EXT_PROP_NAME);
            String model = properties.getString("model_id");
            String texture = properties.getString("select_texture");
            modelId = model.isEmpty() ? null : new ResourceLocation(model);
            selectTexture = texture.isEmpty() ? null : new ResourceLocation(texture);
            selection = null;
            selectionLocation = null;
            selectionIntent = 0L;
            mandatory = properties.getBoolean("mandatory");
            if (properties.hasKey("stable_model_id")) {
                try {
                    selection = PublishedModelId.parse(properties.getString("stable_model_id"));
                    if (selection.isIntrinsicDefault()) modelId = intrinsicDefaultModelId();
                } catch (IllegalArgumentException invalid) {
                    // A corrupt identity cannot be treated as a legacy, path-only choice.
                    modelId = null;
                    selectTexture = null;
                }
            }
            if (selection instanceof PublishedModelId.Model) {
                byte[] location = properties.getByteArray("model_location");
                if (location.length > 0) {
                    try {
                        selectionLocation = CatalogLocation.parse(
                            StandardCharsets.UTF_8.newDecoder()
                                .decode(ByteBuffer.wrap(location))
                                .toString());
                    } catch (CharacterCodingException | IllegalArgumentException invalid) {
                        // Keep the valid identity. There is no address fallback for an unreadable address.
                    }
                }
            }
            this.animation = properties.getString("animation");
            this.playAnimation = properties.getBoolean("play_animation");
            // A missing key reads as 0, which is the right default for an older sender.
            this.animationReplayCount = properties.getInteger("animation_replay_count");
            this.disabled = properties.getBoolean("disabled");
        }
    }

    @Override
    public void init(Entity entity, World world) {
        // CU-12: 重新绑定玩家引用。End 门重生时 Forge 直接复用同一实例
        // （EntityPlayer.java:2274-2277 的 this.extendedProperties = p_71049_1_.extendedProperties 后逐个 init），
        // 若不在此更新，#player 会一直指向旧玩家对象。
        if (entity instanceof EntityPlayer next && player != next) {
            // ModelInfoCapability.java:81-92. The End portal can reuse the EEP in lieu of copyFrom.
            selectionIntent = 0L;
            this.player = next;
        }
    }
}
