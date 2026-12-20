package com.fox.ysmu.network.message;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.api.ModelAuthorization;
import com.fox.ysmu.command.ModelSelectorArgument;
import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.eep.ExtendedAuthModels;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.ServerSelectionService.Selection;
import com.fox.ysmu.model.catalog.CatalogAccess;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelSelector;
import com.fox.ysmu.model.catalog.PublishedModelId;
import com.fox.ysmu.model.catalog.ServerModelSelectors;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.network.message.SetModelAndTexture.Request;

import cpw.mods.fml.common.network.ByteBufUtils;
import io.netty.buffer.Unpooled;

/** Standalone JVM. Register virtual entries in this process only, without scanning or touching a game directory. */
public final class ModelAuthorityCheck {

    private static final ResourceLocation ORIGINAL = new ResourceLocation("ysmu", "review_original");
    private static final ResourceLocation MOVED = new ResourceLocation("ysmu", "review_moved");
    private static final ResourceLocation TEXTURE = new ResourceLocation("ysmu", "review_original/blue");
    private static final ModelId ID = ModelId.parse("Studio/Actor@2.1.0");
    private static final ModelId REPLACEMENT = ModelId.parse("Studio/Actor@2.2.0");
    private static final CatalogLocation ADDRESS = CatalogLocation.parse("local:Pack/Actor Blue.MXC");
    private static final long INTENT = 0x1_0000_0005L;
    private static int passed;

    private ModelAuthorityCheck() {}

    public static void main(String[] args) {
        grants();
        selectors();
        persistence();
        SyncModelInfo.installPerfTraceForTest(false);
        try {
            presentation();
            requests();
        } finally {
            SyncModelInfo.installPerfTraceForTest(null);
        }
        System.out.println("MODEL_AUTHORITY_RESULT pass=" + passed + " fail=0");
    }

    private static ConfigDeclarations declarations(String id) {
        var value = new ConfigDeclarations();
        value.stableModelId = id;
        return value;
    }

    private static void register(ResourceLocation key, String entry, String id) {
        var root = ServerModelManager.AUTH;
        ServerModelManager.registerModel(key.getResourcePath(), new ServerModelInfo(Set.of("blue"), Type.FOLDER),
            null, root.resolve(entry), root, id == null ? null : declarations(id));
    }

    private static NBTTagList stored(ExtendedAuthModels grants) {
        var save = new NBTTagCompound();
        grants.saveNBTData(save);
        return (NBTTagList) save.getTag(ExtendedAuthModels.EXT_PROP_NAME);
    }

    // 9f11443 AuthModelsCapability.java:42-58 and AuthCommand.java:48-107. Only the canonical ID is durable.
    private static void grants() {
        var grants = new ExtendedAuthModels();
        register(ORIGINAL, ADDRESS.entry(), ID.toString());
        check(ModelAuthorization.requiresAuth(ORIGINAL), "auth root is restricted");
        check(!ModelAuthorization.canSelect(null, ORIGINAL, CatalogAccess.AUTHORIZED), "a missing grant table denies");
        check(ModelAuthorization.canSelect(null, ORIGINAL, CatalogAccess.PUBLIC), "public selections need no grants");
        check(ModelAuthorization.canSelect(null, ExtendedModelInfo.intrinsicDefaultModelId(), CatalogAccess.AUTHORIZED),
            "intrinsic default is always selectable");
        check(!ModelAuthorization.canRequest(true, Set.of(), ORIGINAL), "restricted transfer policy");
        check(ModelAuthorization.canRequest(false, Set.of(), ORIGINAL), "independent transfer policy");
        var save = new NBTTagCompound();
        var legacy = new NBTTagList();
        legacy.appendTag(new NBTTagString(ORIGINAL.toString()));
        legacy.appendTag(new NBTTagString("local:" + ADDRESS.entry()));
        legacy.appendTag(new NBTTagString("bad id"));
        save.setTag(ExtendedAuthModels.EXT_PROP_NAME, legacy);
        grants.loadNBTData(save);
        check(!grants.containModel(ORIGINAL) && stored(grants).tagCount() == 0, "old path grants stay retired");

        grants.addModel(ORIGINAL);
        grants.addModel(ORIGINAL);
        grants.addModel(new ResourceLocation("another", ORIGINAL.getResourcePath()));
        grants.addModel(MOVED);
        var list = stored(grants);
        check(list.tagCount() == 1 && ID.toString().equals(list.getStringTagAt(0)), "save one stable ID");
        check(grants.getAuthModels().equals(Set.of(ORIGINAL)) && grants.containModel(ORIGINAL), "grant applied");
        check(!grants.containModel(new ResourceLocation("another", ORIGINAL.getResourcePath())), "domain isolation");
        check(ModelAuthorization.canRequest(true, grants.getAuthModels(), ORIGINAL), "authorized transfer");
        grants.saveNBTData(save);
        var copy = new ExtendedAuthModels();
        copy.copyFrom(grants);
        var revoked = grants.grantedIdentities();
        grants.clear();
        check(revoked.equals(Set.of(ID)) && grants.grantedIdentities().isEmpty(), "clear keeps the original identities");
        check(copy.containModel(ORIGINAL) && !grants.containModel(ORIGINAL), "copy owns retained grant");

        register(ORIGINAL, ADDRESS.entry(), REPLACEMENT.toString());
        check(copy.grantedIdentities().equals(Set.of(ID)), "identity snapshot includes absent models");
        check(!copy.containModel(ORIGINAL) && copy.getAuthModels().isEmpty(), "new content at old address denied");
        grants.loadNBTData(save);
        check(stored(grants).tagCount() == 1 && !grants.containModel(ORIGINAL), "unpublished identity retained");
        register(MOVED, "Moved/Actor.MXC", ID.toString());
        check(grants.containModel(MOVED) && grants.getAuthModels().equals(Set.of(MOVED)), "grant follows identity");
        check(copy.containModel(MOVED) && !copy.containModel(ORIGINAL), "cloned table follows identity too");
        grants.removeModel(ORIGINAL);
        check(grants.containModel(MOVED), "replacement cannot revoke original");
        grants.removeModel(MOVED);
        check(!grants.containModel(MOVED) && stored(grants).tagCount() == 0, "revoke through relocated address");

        var unmapped = new ResourceLocation("ysmu", "unmapped");
        register(unmapped, "Unmapped", null);
        grants.addModel(unmapped);
        check(!grants.containModel(unmapped) && stored(grants).tagCount() == 0, "no mapping grants nothing");
        register(unmapped, "Unmapped", "ysmu:obsolete");
        grants.addModel(unmapped);
        check(!grants.containModel(unmapped) && stored(grants).tagCount() == 0, "bad mapping grants nothing");
    }

    // ModelSelector.java:25-68. A simple entry name is valid only when it resolves in exactly one root.
    private static void selectors() {
        var live = ServerModelManager.selectors();
        check(ORIGINAL.equals(live.resolveModel(ADDRESS.value())), "case-sensitive suffix and complete address");
        check(MOVED.equals(live.resolveModel("id:" + ID)), "stable selector follows model");
        check(ORIGINAL.equals(live.resolveModel("id:" + REPLACEMENT)), "replacement identity");
        check(live.resolve("local:Pack/Actor Blue.mxc").status() == ModelSelector.Status.NOT_FOUND,
            "case is significant");
        check(live.resolve("local:Unmapped").status() == ModelSelector.Status.NOT_FOUND, "invalid mapping excluded");
        check(live.resolveModel("default").equals(ExtendedModelInfo.intrinsicDefaultModelId()), "intrinsic selector");
        check(live.resolve("id:not a model").status() == ModelSelector.Status.INVALID, "invalid identity");
        String quoted = ModelSelectorArgument.quote(ADDRESS.value());
        var argument = ModelSelectorArgument.parse(("set " + quoted + " -").split(" "), 1);
        check(argument.value().equals(ADDRESS.value()) && argument.next() == 3, "quoted address retains next index");

        var addresses = Map.of("a", ADDRESS, "b", CatalogLocation.parse("global:" + ADDRESS.entry()));
        var selectors = new ServerModelSelectors(addresses.keySet(),
            Map.of("a", declarations(ID.toString()), "b", declarations(REPLACEMENT.toString())), addresses::get);
        check(selectors.resolve(ADDRESS.entry()).status() == ModelSelector.Status.AMBIGUOUS
            && selectors.resolveModel(ADDRESS.entry()) == null, "unqualified address is ambiguous");
        check(selectors.resolveModel(ADDRESS.value()).equals(new ResourceLocation("ysmu", "a")),
            "complete address resolves the ambiguity");
        check(selectors.suggestions().containsAll(Set.of("default", ADDRESS.value(), "global:" + ADDRESS.entry(),
            "id:" + ID, "id:" + REPLACEMENT)), "qualified suggestions");
    }

    private static ExtendedModelInfo selected() {
        var info = new ExtendedModelInfo(null);
        info.commitSelection(ORIGINAL, TEXTURE, PublishedModelId.model(REPLACEMENT), ADDRESS, INTENT);
        info.setMandatory(true);
        info.playAnimation("wave");
        info.setDirty(false);
        return info;
    }

    // ModelInfoCapability.java:76-92,116-127,178-203. The producer belongs to a single player instance.
    private static void persistence() {
        var info = selected();
        info.setDisabled(true);
        check(info.consumeFlagsDirty() && !info.consumeFlagsDirty(), "flags dirty once");
        info.setDisabled(true);
        check(!info.consumeFlagsDirty() && !info.isDirty(), "duplicate flag leaves selection clean");
        check(info.getSelectionIntent() == INTENT && info.isMandatory(), "disabling retains the producer");
        var copy = new ExtendedModelInfo(null);
        copy.copyFrom(info);
        check(copy.isDisabled() && copy.isDirty() && copy.consumeFlagsDirty(), "respawn publishes both aspects");
        check(copy.getSelectionIntent() == 0L && copy.isMandatory(), "respawn retires producer only");
        check(REPLACEMENT.equals(copy.getSelectionIdentity()) && ADDRESS.equals(copy.getSelectionLocation())
            && TEXTURE.equals(copy.getSelectTexture()) && ORIGINAL.equals(copy.getModelId()), "respawn selection");

        var save = new NBTTagCompound();
        info.saveNBTData(save);
        var values = save.getCompoundTag(ExtendedModelInfo.EXT_PROP_NAME);
        check(values.getString("stable_model_id").equals(REPLACEMENT.toString()), "stable ID saved");
        check(new String(values.getByteArray("model_location"), StandardCharsets.UTF_8).equals(ADDRESS.value()),
            "saved full location");
        check(!values.hasKey("ignore_grants"), "obsolete bypass omitted");
        copy.setDisabled(false);
        copy.setSelectionIntent(3L);
        copy.loadNBTData(save);
        check(copy.isDisabled() && copy.isMandatory() && copy.getSelectionIntent() == 0L, "load retires producer");
        check(REPLACEMENT.equals(copy.getSelectionIdentity()) && ADDRESS.equals(copy.getSelectionLocation()),
            "load recovers identity and location");
        values.setByteArray("model_location", new byte[] { (byte) 0xc0 });
        copy.loadNBTData(save);
        check(REPLACEMENT.equals(copy.getSelectionIdentity()) && copy.getSelectionLocation() == null,
            "malformed address cannot discard good identity");
        values.setString("stable_model_id", "ysmu:not-an-id");
        copy.loadNBTData(save);
        check(!copy.hasSelection() && copy.getSelection() == null, "corrupt identity cannot downgrade to path");
        copy.commitSelection(ExtendedModelInfo.intrinsicDefaultModelId(), TEXTURE,
            PublishedModelId.INTRINSIC_DEFAULT, ADDRESS, 0L);
        check(copy.getSelectionLocation() == null && copy.getSelectionIdentity() == null,
            "intrinsic default has no catalog fallback");
    }

    private static SyncModelInfo roundTrip(SyncModelInfo sent, long intent, boolean flagsOnly) {
        var bytes = Unpooled.buffer();
        try {
            sent.toBytes(bytes);
            var received = new SyncModelInfo();
            received.fromBytes(bytes);
            check(!bytes.isReadable() && received.flagsOnly() == flagsOnly, "decoded sync kind");
            bytes.clear();
            received.toBytes(bytes);
            check(bytes.readInt() == 37, "target preserved");
            var tag = ByteBufUtils.readTag(bytes);
            check(tag != null && !tag.hasKey("owner_selection") && !tag.hasKey("owner_instance")
                && !tag.hasKey("observed_intent"), "no owner directive in a tracking packet");
            if (flagsOnly) {
                check(!tag.hasKey(ExtendedModelInfo.EXT_PROP_NAME), "flags packet carries no selection");
            } else {
                var values = tag.getCompoundTag(ExtendedModelInfo.EXT_PROP_NAME);
                check(!values.hasKey("stable_model_id") && !values.hasKey("model_location")
                    && !values.hasKey("mandatory") && !values.hasKey("ignore_grants"), "no recovery fields in sync");
                check(ORIGINAL.toString().equals(values.getString("model_id"))
                    && TEXTURE.toString().equals(values.getString("select_texture")), "public render keys retained");
                check(values.getBoolean("disabled") && "wave".equals(values.getString("animation"))
                    && values.getBoolean("play_animation"), "animation and visibility snapshot");
            }
            check(bytes.readLong() == intent && !bytes.isReadable(), "sync intent and packet framing");
            return received;
        } finally {
            bytes.release();
        }
    }

    private static void presentation() {
        var subject = selected();
        subject.setDisabled(true);
        var client = selected();
        var full = roundTrip(new SyncModelInfo(37, subject), INTENT, false);
        check(!full.applyPresentationFlag(client) && client.isDisabled(), "apply flag and continue full selection");
        for (boolean disabled : new boolean[] { false, true }) {
            var flags = roundTrip(SyncModelInfo.flags(37, disabled), 0L, true);
            check(flags.applyPresentationFlag(client) && client.isDisabled() == disabled, "flag-only short circuit");
            check(client.getSelectionIntent() == INTENT && client.isMandatory() && !client.isDirty()
                && ORIGINAL.equals(client.getModelId()) && TEXTURE.equals(client.getSelectTexture())
                && ADDRESS.equals(client.getSelectionLocation()), "flags do not commit a new selection");
        }
        check(client.isPlayAnimation() && client.consumeReplayRequest() && !client.consumeReplayRequest(),
            "presentation updates neither stop nor replay an animation");
    }

    // PlayerStateHandler.java:91-109,149-165. Server directives and intrinsic default survive a disabled picker.
    private static void requests() {
        var ordinary = new Selection(ORIGINAL, TEXTURE, PublishedModelId.model(REPLACEMENT), ADDRESS);
        var intrinsic = new Selection(ExtendedModelInfo.intrinsicDefaultModelId(),
            new ResourceLocation("ysmu", "default/"), PublishedModelId.INTRINSIC_DEFAULT, null);
        check(SetModelAndTexture.switchAllowed(ordinary, false, true), "enabled picker");
        check(!SetModelAndTexture.switchAllowed(ordinary, false, false), "disabled picker");
        check(SetModelAndTexture.switchAllowed(intrinsic, false, false), "intrinsic exemption");
        check(SetModelAndTexture.switchAllowed(ordinary, true, false), "directive exemption");

        var bytes = Unpooled.buffer();
        try {
            var request = new Request(REPLACEMENT.toString(), 12L, true);
            var initial = Map.of("pose", 1.25, "sign", -0.0);
            var sent = new SetModelAndTexture(ORIGINAL, TEXTURE, INTENT, initial, request);
            var received = new SetModelAndTexture();
            sent.toBytes(bytes);
            received.fromBytes(bytes);
            check(received.isParsed() && initial.equals(received.initialRoaming()) && !bytes.isReadable(),
                "directive round trip");
            bytes.clear();
            received.toBytes(bytes);
            check(ORIGINAL.toString().equals(ByteBufUtils.readUTF8String(bytes))
                && TEXTURE.toString().equals(ByteBufUtils.readUTF8String(bytes)) && bytes.readLong() == INTENT,
                "positive producer and selected render keys");
            check(initial.equals(RoamingPacket.read(bytes))
                && request.identity().equals(ByteBufUtils.readUTF8String(bytes))
                && bytes.readLong() == request.playerInstance() && bytes.readBoolean() == request.directiveResponse()
                && !bytes.isReadable(), "exact dictionary, identity and instance");
            bytes.clear();
            sent.toBytes(bytes);
            bytes.setByte(bytes.writerIndex() - 1, 2);
            received.fromBytes(bytes);
            check(!received.isParsed() && received.initialRoaming().isEmpty(), "non-boolean directive flag");
            bytes.clear();
            sent.toBytes(bytes);
            bytes.writerIndex(bytes.writerIndex() - 1);
            received.fromBytes(bytes);
            check(!received.isParsed() && received.initialRoaming().isEmpty(), "truncated directive");
            bytes.clear();
            new SetModelAndTexture(ORIGINAL, TEXTURE, INTENT, initial, new Request("ysmu:obsolete", 12L, false))
                .toBytes(bytes);
            received.fromBytes(bytes);
            check(!received.isParsed(), "reject a path in the identity field");
            bytes.clear();
            new SetModelAndTexture(ORIGINAL, TEXTURE, 0L, initial, request).toBytes(bytes);
            received.fromBytes(bytes);
            check(!received.isParsed(), "unowned initial values rejected");
        } finally {
            bytes.release();
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        passed++;
    }
}
