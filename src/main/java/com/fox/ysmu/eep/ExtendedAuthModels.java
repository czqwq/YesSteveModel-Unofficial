package com.fox.ysmu.eep;

import java.util.LinkedHashSet;
import java.util.Set;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import net.minecraftforge.common.IExtendedEntityProperties;

import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ServerModelSelectors;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.FMLLog;

/**
 * AuthModelsCapability.java:10-58 at 9f11443. Persist canonical identities, then translate them
 * to the current catalog's ResourceLocation keys when talking to the 1.7 model transport.
 */
public class ExtendedAuthModels implements IExtendedEntityProperties {

    // 1. 唯一的标识符
    public final static String EXT_PROP_NAME = "ysmu_AuthModels";

    // 2. 将原 AuthModelsCapability 的字段和方法直接移到这里
    private final Set<ModelId> authModels = new LinkedHashSet<>();

    public void addModel(ResourceLocation modelId) {
        ModelId id = ServerModelSelectors.identity(modelId);
        if (id != null) authModels.add(id);
    }

    public void copyFrom(ExtendedAuthModels source) {
        if (source == this) return;
        authModels.clear();
        authModels.addAll(source.authModels);
    }

    public void removeModel(ResourceLocation modelId) {
        ModelId id = ServerModelSelectors.identity(modelId);
        if (id != null) authModels.remove(id);
    }

    public boolean containModel(ResourceLocation modelId) {
        return authModels.contains(ServerModelSelectors.identity(modelId));
    }

    /** AuthCommand.java:84-107. Revocation uses stable ids, including those absent from this scan. */
    public Set<ModelId> grantedIdentities() {
        return Set.copyOf(authModels);
    }

    /** Snapshot of grants addressable in the current catalog, for S2CModelGrants. */
    public Set<ResourceLocation> getAuthModels() {
        var registered = new LinkedHashSet<ResourceLocation>();
        if (authModels.isEmpty()) return registered;
        ServerModelManager.CONFIG_DECLARATIONS.forEach((key, declarations) -> {
            if (authModels.contains(ServerModelSelectors.identity(declarations)))
                registered.add(new ResourceLocation(ysmu.MODID, key));
        });
        return registered;
    }

    public void setAuthModels(Set<ResourceLocation> grants) {
        authModels.clear();
        grants.forEach(this::addModel);
    }

    public void clear() {
        authModels.clear();
    }

    // 3. 静态辅助方法
    /**
     * 将 EEP 注册到玩家身上。
     * <p>
     * <b>Registration point:</b> like the other three YSMU EEPs this has to run from
     * {@code EntityEvent.EntityConstructing} ({@code event/CommonEventHandler.java:122-127}) - i.e. <em>before</em>
     * the player compound is read - because Forge only calls {@link #loadNBTData} for properties already registered
     * when the entity is constructed ({@code EntityPlayer.readEntityFromNBT} iterates the registered map). A table
     * attached lazily on first use would therefore never see the grants it saved last session.
     */
    public static void register(EntityPlayer player) {
        player.registerExtendedProperties(EXT_PROP_NAME, new ExtendedAuthModels());
    }

    /**
     * 从玩家身上获取 EEP 实例，没有注册时返回 {@code null}。
     * <p>
     * A missing table cannot authorize restricted models. Public models remain available.
     * See {@code api/ModelAuthorization#maySelect}.
     */
    public static ExtendedAuthModels get(EntityPlayer player) {
        return (ExtendedAuthModels) player.getExtendedProperties(EXT_PROP_NAME);
    }

    // 4. 实现 IExtendedEntityProperties 接口的方法

    /**
     * Writes the granted model ids as one string list, the same shape upstream writes
     * ({@code AuthModelsCapability.java:42-48}).
     */
    @Override
    public void saveNBTData(NBTTagCompound compound) {
        NBTTagList listTag = new NBTTagList();
        for (ModelId modelId : authModels) {
            listTag.appendTag(new NBTTagString(modelId.toString()));
        }
        compound.setTag(EXT_PROP_NAME, listTag);
    }

    /** Upstream intentionally drops old path grants. A replacement at that path may have a different owner. */
    @Override
    public void loadNBTData(NBTTagCompound compound) {
        if (!compound.hasKey(EXT_PROP_NAME)) return;
        if (!(compound.getTag(EXT_PROP_NAME) instanceof NBTTagList listTag)) {
            FMLLog.warning("[ysmu] Ignoring Authorized Model save data that is not a string list");
            return;
        }
        authModels.clear();
        for (int i = 0; i < listTag.tagCount(); i++) {
            try {
                authModels.add(ModelId.parse(listTag.getStringTagAt(i)));
            } catch (IllegalArgumentException obsolete) {
                // In particular, do not transfer a ysmu:<path> grant to a newly discovered identity.
            }
        }
    }

    @Override
    public void init(Entity entity, World world) {
        // 初始化时调用，此处无需操作
    }
}
