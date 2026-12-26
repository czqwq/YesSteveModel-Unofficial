package com.fox.ysmu.client.gui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.AvatarPreparationCheck;
import com.fox.ysmu.client.ClientFailedCatalogEntry;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelMetadataRegistry;
import com.fox.ysmu.client.ClientModelMetadataRegistry.Author;
import com.fox.ysmu.client.ClientModelMetadataRegistry.Metadata;
import com.fox.ysmu.client.gui.AnimationRouletteScreen.Level;
import com.fox.ysmu.client.gui.AnimationRouletteScreen.NavigationButtons;
import com.fox.ysmu.client.gui.ModelInfoScreen.AuthorPage;
import com.fox.ysmu.client.gui.button.FlatSliderCheck;
import com.fox.ysmu.client.renderer.HudPresentationCheck;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawMetadata;
import com.fox.ysmu.network.message.S2CPreviewCatalog.Entry;
import com.fox.ysmu.network.message.S2CServerConfig;
import com.fox.ysmu.util.ModelIdUtil;

import io.netty.buffer.Unpooled;
import software.bernie.geckolib3.geo.raw.pojo.ExtraInfo;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;

public final class TexturePreviewCheck {

    private static int passed;

    public static void main(String[] args) {
        var view = new TexturePreviewState();
        check(view.scale == 80 && view.yaw == 165 && view.pitch == -5 && view.posY == -60 && view.posX == 0,
            "initial preview position");
        check(view.showGround && !view.soundInteraction(false) && view.soundInteraction(true), "hover sound");
        var textures = new ArrayList<ResourceLocation>();
        for (int i = 9; i > 0; i--) textures.add(new ResourceLocation("ysmu", "m/" + i + ".png"));
        var current = textures.get(0);
        view.textures(textures, current);
        check(textures.get(0) == current && view.textures.get(8) == current, "copy sorted without mutating catalog");
        check(view.texture == current && view.maxTexturePage() == 2, "texture pages");
        var animations = new ArrayList<String>();
        for (int i = 22; i > 0; i--) animations.add("a" + i);
        animations.add("——note");
        animations.add("——");
        view.animations(animations);
        check(view.animations.size() == 22 && view.maxAnimationPage() == 1, "eleven playable clips per page");
        check(view.animations.get(0).equals("a1") && view.animations.get(1).equals("a10"), "animation ordering");
        check(view.previewAnimation().equals("idle"), "idle on open");
        view.animationPage = 1;
        view.texturePage = 2;
        view.selectedAnimation = "a22";
        view.showGround = false;
        view.drag(0, 3, 5);
        check(view.yaw == 169.5f && view.pitch == -10, "left drag rotates");
        view.drag(0, 0, -180);
        check(view.pitch == 90, "upper pitch clamp");
        view.drag(0, 0, 360);
        check(view.pitch == -90, "lower pitch clamp");
        view.drag(1, 25, -5);
        check(view.posX == 25 && view.posY == -65 && view.yaw == 169.5f, "right drag pans");
        view.zoom(1);
        check(Math.abs(view.scale - 85.6f) < 0.0001f, "proportional zoom");
        view.zoom(-100);
        check(view.scale == 18, "minimum zoom");
        view.zoom(500);
        check(view.scale == 360, "maximum zoom");
        view.resetView();
        check(!view.showGround && view.previewAnimation().equals("a22") && view.soundInteraction(false),
            "view reset preserves selected clip, sound and ground");
        check(view.animationPage == 1 && view.texturePage == 2 && view.texture == current, "view reset preserves pages");
        view.animations(List.of("a22", "new"));
        check(view.animationPage == 0 && view.texturePage == 2 && view.previewAnimation().equals("a22"),
            "reload keeps still-present selected animation");
        view.animations(List.of("new"));
        check(view.selectedAnimation == null && view.previewAnimation().equals("idle") && !view.soundInteraction(false),
            "reload drops removed animation");
        view.textures(List.of(textures.get(1)), textures.get(1));
        check(view.texturePage == 0 && view.texture == textures.get(1), "reload drops removed texture");
        view.textures(Collections.emptyList(), current);
        view.animations(Collections.emptyList());
        check(view.texture == null && view.maxTexturePage() == 0 && view.maxAnimationPage() == 0, "empty page");
        check("skin.variant".equals(ClientModelMetadataRegistry.textureName(
            new ResourceLocation("ysmu", "m/skin.variant.png"))), "translation key strips the final extension only");
        checkFailedCatalog();
        checkLockedPreviews();
        checkSearch();
        checkAddresses();
        checkTooltip();
        checkAuthorPages();
        AvatarPreparationCheck.verify();
        checkServerConfig();
        FlatSliderCheck.verify();
        checkRouletteNavigation();
        HudPresentationCheck.verify();
        System.out.println("TEXTURE_PREVIEW_RESULT pass=" + passed + " fail=0");
    }

    private static void checkAuthorPages() {
        var id = new ResourceLocation("ysmu", "author-pages");
        var empty = AuthorPage.open(id, 0);
        check(empty.count() == 0 && empty.author(0) == null, "pending metadata yields placeholders");
        check(!PlayerModelScreen.hasCatalogModelInfo(id, true), "missing catalog info keeps the geometry fallback");
        var languageOnly = new ResourceLocation("ysmu", "language-only");
        ClientModelMetadataRegistry.acceptLanguageFiles(languageOnly, Map.of("en_us", Map.of("button.test", "Test")));
        check(!PlayerModelScreen.hasCatalogModelInfo(languageOnly, true),
            "a language table alone is not a metadata declaration");
        ModelConfigRegistry.acceptLinks(languageOnly, Map.of("home", "https://example.invalid/home"));
        check(PlayerModelScreen.hasCatalogModelInfo(languageOnly, true)
            && !PlayerModelScreen.hasCatalogModelInfo(languageOnly, false), "MXC links are available without geometry");
        var info = new ExtraInfo();
        info.setAuthors(new String[] { "", "Flat" });
        ClientModelMetadataRegistry.acceptExtraInfo(id, info);
        check(PlayerModelScreen.hasCatalogModelInfo(id, true) && !PlayerModelScreen.hasCatalogModelInfo(id, false),
            "MXC catalog text skips the full request while legacy folders keep their extra_info fallback");
        check(!empty.matches(id, 0), "initial publication fills the open page");
        var flat = AuthorPage.open(id, 0);
        check(flat.author(0).avatarIndex() == -1 && flat.author(0).key(0, "name").equals("metadata.authors.1.name"),
            "flat names preserve source keys without requesting an avatar");
        ClientModelMetadataRegistry.acceptExtraInfo(new ResourceLocation("ysmu", "elsewhere"), info);
        check(flat.matches(id, 0), "another model's publication keeps the current page");
        var raw = new ArrayList<RawMetadata.Author>();
        raw.add(new RawMetadata.Author());
        for (int i = 1; i <= 6; i++) {
            var author = new RawMetadata.Author();
            author.name = "Author" + i;
            author.role = "Model";
            raw.add(author);
        }
        ClientModelMetadataRegistry.acceptStructuredAuthors(id, raw);
        check(!flat.matches(id, 0), "structured metadata replaces flat authors in place");
        var first = AuthorPage.open(id, 0);
        check(first.authors().size() == 5 && first.count() == 6 && first.author(0).avatarIndex() == 1
            && first.author(4).avatarIndex() == 5, "five visible authors retain original manifest indices");
        check(!first.matches(id, 5), "changing the page replaces its image scope");
        var last = AuthorPage.open(id, 5);
        check(last.author(0).avatarIndex() == 6 && last.author(1) == null, "last page fills its remaining slots");
        var pending = AvatarPreparationCheck.pending(id, last.author(0));
        ModelConfigRegistry.acceptLinks(id, Map.of("home", "https://example.invalid/home"));
        check(!last.matches(id, 5), "link-only publication replaces the buttons");
        var links = last.refresh(id, 5);
        check(links.links().containsKey("home") && !pending.isDone(), "new links retain an active avatar request");
        ClientModelMetadataRegistry.acceptLanguageFiles(id, Map.of("zh_cn", Map.of(
            "metadata.authors.0.name", "Skipped", "metadata.authors.1.name", "Alice", "metadata.authors.1.role", "Art")));
        check(!links.matches(id, 5), "late translations rebuild contact tooltips and link labels");
        var metadata = ClientModelMetadataRegistry.get(id);
        check(metadata.matchesSearch("zh_cn", "@alice") && !metadata.matchesSearch("zh_cn", "@skipped"),
            "search uses manifest indices after skipped names");
        var lines = new ArrayList<IChatComponent>();
        CatalogModelTooltipFormatter.metadata(lines, metadata, "zh_cn", false, "", null);
        var summary = (IChatComponent) ((ChatComponentTranslation) lines.get(1)).getFormatArgs()[0];
        check(summary.getUnformattedTextForChat().startsWith("Art: Alice丨"), "catalog author name and role agree");
        var translated = links.refresh(id, 5);
        check(!pending.isDone(), "late translations retain an active avatar request");
        translated.refresh(id, 0);
        check(pending.isCancelled(), "leaving the page cancels its avatar requests");
        ClientModelMetadataRegistry.acceptStructuredAuthors(id, raw.subList(1, 2));
        check(!translated.matches(id, 5) && AuthorPage.open(id, 5).first() == 0, "shorter replacement returns to page one");
        ModelConfigRegistry.clear();
        ClientModelMetadataRegistry.clear();
    }

    private static void checkRouletteNavigation() {
        check(Level.pathSuffix(List.of()).isEmpty(), "root uses only the translated root label");
        var path = List.of(new Level("poses", 2), new Level("arm", 0));
        check(Level.pathSuffix(path).equals(" > poses > arm"), "nested path uses category ids in order");
        check(Level.pathSuffix(path.subList(0, 1)).equals(" > poses"), "return removes the last category");
        for (int width : new int[] { 320, 427, 640 }) {
            int x = width / 2;
            int y = 240 / 2 - 8;
            var controls = NavigationButtons.create(width, x, y, "Return");
            var prev = controls.previous();
            var next = controls.next();
            var back = controls.back();
            check(prev.xPosition + prev.width + 32 <= next.xPosition, "page text fits between the arrows");
            check(back.xPosition == prev.xPosition && back.xPosition + back.width == next.xPosition + next.width
                && back.xPosition + back.width <= width, "navigation fits the screen");
            check(prev.yPosition >= 0 && prev.yPosition + prev.height <= back.yPosition
                && back.yPosition + back.height <= y + 105, "separate navigation and reset rows");
            for (var button : List.of(prev, next, back)) {
                int dx = button.xPosition - x;
                int dy = button.yPosition + button.height - y;
                check(dx * dx + dy * dy > 105 * 105, "navigation stays outside the drawn wheel");
                check(controls.hit(null, button.xPosition + button.width / 2, button.yPosition + button.height / 2),
                    "navigation consumes the click before stale sector selection");
            }
            check(!controls.hit(null, x + 70, y + 20) && !controls.hit(null, x - 140, y)
                && !controls.hit(null, x, y + 112), "navigation leaves the wheel, lock and reset clicks alone");
        }
    }

    private static void checkLockedPreviews() {
        var localId = new ResourceLocation("ysmu", ModelIdUtil.getInternalModelId("misc/角色"));
        var globalId = new ResourceLocation("ysmu", ModelIdUtil.getInternalModelId("global:misc/角色"));
        var local = new Entry(new PreviewKey(localId.getResourcePath(), "o:1:2"),
            CatalogLocation.parse("local:misc/角色.ysm"));
        var global = new Entry(new PreviewKey(globalId.getResourcePath(), "o:3:4"),
            CatalogLocation.parse("global:misc/角色.mxc"));
        var granted = new Entry(new PreviewKey("granted", "o:5:6"), CatalogLocation.parse("local:granted"));
        var free = new Entry(new PreviewKey("free", "o:7:8"), CatalogLocation.parse("local:free"));
        var restricted = Set.of(local.key().model(), global.key().model(), "granted");
        var page = List.of(local, granted, free);
        try {
            ClientModelAccess.clear();
            ClientModelAccess.acceptPreviews(page);
            check(ClientModelAccess.isEmpty(), "a preview alone cannot establish access");
            ClientModelAccess.update(restricted, Set.of("granted"), false);
            ClientModelAccess.acceptPreviews(page);
            check(ClientModelAccess.previews().isEmpty() && ClientModelAccess.permitsRuntimeContent(localId),
                "ordinary selection locks keep their runtime path");
            ClientModelAccess.update(restricted, Set.of("granted"), true);
            check(ModelBrowserState.catalogPaths(List.of(localId)).isEmpty(),
                "stale runtime registration cannot supply a denied card");
            ClientModelAccess.acceptPreviews(page);
            var first = ClientModelAccess.previews();
            ClientModelAccess.acceptPreviews(List.of(global));
            check(first.size() == 1 && first.contains(local) && ClientModelAccess.previews().size() == 2,
                "incremental preview pages filter allowed entries and preserve old snapshots");
            var snapshot = ClientModelAccess.snapshot();
            ClientModelAccess.update(restricted, Set.of("granted"), true);
            ClientModelAccess.acceptPreviews(page);
            check(ClientModelAccess.snapshot() == snapshot && ClientModelAccess.needsAuth(globalId)
                && !ClientModelAccess.permitsRuntimeContent(globalId), "repeated pages and grants preserve the view");
            var paths = ModelBrowserState.catalogPaths(List.of(localId));
            String localPath = local.location().value();
            String globalPath = global.location().value();
            check(paths.equals(Map.of(localPath, localId, globalPath, globalId))
                && ModelBrowserState.displayPath(globalId).equals(globalPath)
                && ModelBrowserState.displayPath(localId).equals(localPath),
                "preview-only members carry the canonical root and archive extension");
            var browser = new ModelBrowserState();
            browser.rebuild(paths.keySet(), Map.of(), Map.of());
            browser.filter("", null, null);
            check(browser.packs().equals(List.of("global:misc/", "local:misc/")), "separate preview folders");
            browser.filter("角色", null, null, null, Set.of(localPath));
            check(browser.models().equals(List.of(globalPath)), "exact hidden address suppresses only that member");
            browser.category(ModelBrowserState.Category.AUTH);
            browser.filter("", path -> ClientModelAccess.needsAuth(paths.get(path)), null);
            check(browser.models().isEmpty(), "authorization filter excludes denied presentations");
            var replacement = new Entry(new PreviewKey(local.key().model(), "o:9:a"), local.location());
            ClientModelAccess.acceptPreviews(List.of(replacement));
            check(ClientModelAccess.snapshot() != snapshot && replacement.equals(ClientModelAccess.preview(localId)),
                "a replacement signature refreshes existing cards");
            ClientModelAccess.update(restricted, Set.of(local.key().model()), true);
            check(ClientModelAccess.preview(localId) == null && ClientModelAccess.permitsRuntimeContent(localId)
                && global.equals(ClientModelAccess.preview(globalId)), "a new grant retires only its preview");
            ClientModelAccess.update(Set.of(local.key().model()), Set.of(), true);
            check(ClientModelAccess.previews().isEmpty(), "removed restrictions retire old presentations");
            ClientModelAccess.acceptPreviews(page);
            ClientModelAccess.clearPreviews();
            check(ClientModelAccess.previews().isEmpty() && !ClientModelAccess.permitsRuntimeContent(localId),
                "a catalog reset keeps the runtime gate");
            ClientModelAccess.acceptPreviews(page);
            ClientModelAccess.update(restricted, Set.of(), false);
            check(ClientModelAccess.previews().isEmpty(), "leaving strict mode discards all preview-only rows");
            ClientModelAccess.update(restricted, Set.of(), true);
            ClientModelAccess.acceptPreviews(page);
        } finally {
            ClientModelAccess.clear();
        }
        check(ClientModelAccess.isEmpty() && ClientModelAccess.previews().isEmpty(), "disconnect drops preview pages");
    }

    private static void checkFailedCatalog() {
        var browser = new ModelBrowserState();
        var id = new ResourceLocation("ysmu", "failure_a");
        var a = new ClientFailedCatalogEntry(id, "local:broken/Alpha.mxc", "Content validation failed");
        var b = new ClientFailedCatalogEntry(new ResourceLocation("ysmu", "failure_b"), "local:broken/Beta.mxc",
            "Source is inaccessible");
        browser.rebuild(List.of(), Map.of(), Map.of(), List.of(b, a));
        browser.filter("", null, null);
        check(browser.packs().equals(List.of("local:broken/")) && browser.failed().isEmpty(), "synthetic failed pack");
        browser.enterPack("local:broken/");
        browser.filter("", null, null);
        check(browser.failed().equals(List.of(a, b)), "failed entries are sorted by path");
        browser.filter("ALPHA", null, null);
        check(browser.failed().equals(List.of(a)), "failed entry path search");
        browser.filter("alpha", null, null, null, Set.of(a.displayPath()));
        check(browser.failed().isEmpty(), "hidden failed entries stay hidden");
        for (String query : List.of("@alpha", "#alpha")) {
            browser.filter(query, null, null);
            check(browser.failed().isEmpty(), "no author or pack search for failed entries " + query);
        }
        browser.category(ModelBrowserState.Category.STAR);
        browser.filter("", null, path -> true);
        check(browser.failed().isEmpty(), "failed entries cannot be starred");
        browser.category(ModelBrowserState.Category.AUTH);
        ClientModelAccess.update(Set.of("failure_a"), Set.of());
        try {
            browser.filter("", null, null);
            check(browser.failed().equals(List.of(a)), "authorized category includes only restricted failures");
        } finally {
            ClientModelAccess.clear();
        }
        browser.category(ModelBrowserState.Category.ALL);
        browser.backToParent();
        browser.rebuild(Collections.nCopies(10, "model"), Map.of(), Map.of(),
            List.of(new ClientFailedCatalogEntry(id, "failed", a.error())));
        browser.filter("", null, null);
        check(browser.maxPage() == 1, "failed entries participate in pagination");
        browser.rebuild(List.of("model"), Map.of(), Map.of());
        browser.filter("", null, null);
        check(browser.failed().isEmpty() && browser.maxPage() == 0, "recovery clears failures");
        check(ClientFailedCatalogEntry.message(new SecurityException("private detail")).equals(b.error())
            && ClientFailedCatalogEntry.message(new IllegalArgumentException("private detail")).equals(a.error()),
            "activation failures only show the upstream public error");
    }

    private static void checkSearch() {
        var info = new Metadata();
        info.name = "Original";
        info.tips = "Description";
        info.authors.add(new Author("Bob", "", "", Map.of()));
        info.languageFiles.put("en_us", Map.of("metadata.name", "Translated", "metadata.tips", "English"));
        info.languageFiles.put("zh_cn", Map.of("metadata.name", "侧车", "metadata.authors.0.name", "Alice"));
        var browser = new ModelBrowserState();
        String path = "misc/model";
        browser.rebuild(List.of(path, "hidden/@alice"), Map.of("misc/", "Collection"), Map.of("misc/", "Transport"));
        var expected = List.of(path);
        for (String query : List.of(" SIdE ", "  侧车  ", "@ALICE", "AlicE", "desc", "moDEL")) {
            browser.filter(query, null, null, (id, needle) -> id.equals(path) && info.matchesSearch("zh_cn", needle));
            check(browser.models().equals(query.contains("SIdE") ? List.of()
                : query.equals("AlicE") ? List.of("hidden/@alice", path) : expected), "localized search " + query);
        }
        check(info.matchesSearch("fr_fr", "translated") && !info.matchesSearch("zh_cn", "english"),
            "locale fallback only if the locale table is absent");
        check(!info.matchesSearch("zh_cn", "@bob") && !info.matchesSearch("zh_cn", "@侧车"),
            "author search uses localized author names only");
        browser.filter("transport", null, null);
        check(browser.packs().equals(List.of("misc/")), "ordinary query searches pack descriptions");
        browser.filter("#collection", null, null, (id, query) -> true);
        check(browser.models().isEmpty() && browser.packs().equals(List.of("misc/")), "pack-only prefix");
        browser.filter("model", null, null, null, Set.of(path));
        check(browser.models().isEmpty(), "exact hidden path suppressed in search");
        browser.category(ModelBrowserState.Category.STAR);
        browser.filter("", null, id -> true, null, Set.of(path));
        check(browser.models().equals(List.of("hidden/@alice")), "hidden model excluded from favorites");
        browser.category(ModelBrowserState.Category.AUTH);
        browser.filter("@alice", id -> id.equals(path), null, (id, query) -> id.equals(path));
        check(browser.models().isEmpty() && browser.packs().isEmpty(), "metadata cannot bypass category restrictions");
    }

    private static void checkAddresses() {
        var browser = new ModelBrowserState();
        String local = "local:misc/Model.MXC";
        String builtin = "builtin:misc/Model.MXC";
        String flat = "global:Root.ysm";
        browser.rebuild(List.of(local, builtin, flat, "local:misc/sub/Other"), Map.of("misc/", "Collection"),
            Map.of("misc/", "Transport"));
        browser.filter("", null, null);
        check(browser.packs().equals(List.of("builtin:misc/", "local:misc/")) && browser.models().equals(List.of(flat)),
            "same relative path on different roots stays separate and top-level files remain at the top");
        check(browser.packName("local:misc/").equals("Collection") && browser.packName("local:misc/sub/").equals("sub"),
            "relative pack manifest and synthetic leaf label");
        browser.filter("#transport", null, null);
        check(browser.packs().equals(List.of("builtin:misc/", "local:misc/")), "mapped folder descriptions");
        browser.filter(".mxc", null, null, null, Set.of(builtin));
        check(browser.models().equals(List.of(local)), "hidden address includes the root and file extension");
        browser.filter("global:root", null, null);
        check(browser.models().equals(List.of(flat)), "address query includes the root");
        browser.enterPack("local:misc/");
        browser.filter("", null, null);
        check(browser.models().equals(List.of(local)) && browser.packs().equals(List.of("local:misc/sub/")),
            "only direct children of the selected root");
        browser.backToParent();
        check(browser.currentPack().isEmpty(), "synthetic root does not add a navigation level");
        browser.rebuild(List.of(local, "global:misc/Model.MXC"), Map.of("misc/", "Local"), Map.of());
        check(browser.packName("local:misc/").equals("Local") && browser.packName("global:misc/").equals("misc"),
            "global pack does not inherit the local manifest");
        browser.rebuild(List.of(local, "global:misc/Model.MXC"),
            Map.of("misc/", "Local", "global:misc/", "Shared"), Map.of());
        check(browser.packName("local:misc/").equals("Local") && browser.packName("global:misc/").equals("Shared"),
            "same-name local and global packs keep their own manifests");
        browser.rebuild(List.of(flat, "global:dir/Model", "builtin:top"), Map.of("global:", "Declared"), Map.of());
        browser.filter("", null, null);
        check(browser.packs().equals(List.of("global:")) && browser.models().equals(List.of("builtin:top")),
            "explicit root pack remains visible");
        browser.enterPack("global:");
        browser.filter("", null, null);
        check(browser.packs().equals(List.of("global:dir/")) && browser.models().equals(List.of(flat))
            && browser.packName("global:dir/").equals("dir"), "named root models and first-level folder display");
        browser.backToParent();
        check(ModelBrowserState.modelTitle(local).equals("Model") && ModelBrowserState.modelTitle(flat).equals("Root")
            && ModelBrowserState.modelTitle("local:Hero.1.2").equals("Hero.1.2")
            && ModelBrowserState.modelTitle("local:.ysm").equals(".ysm"), "only known container suffixes are hidden");
    }

    private static void checkTooltip() {
        var metadata = new Metadata();
        metadata.name = "Name";
        metadata.tips = "One\r\n\nTwo";
        metadata.authors.add(new Author("Alice", "Model", "", Map.of()));
        metadata.authors.add(new Author("Bob", "", "", Map.of()));
        metadata.license = "CC-BY-4.0";
        metadata.languageFiles.put("zh_cn", Map.of("metadata.name", "角色", "metadata.authors.0.name", "小明",
            "metadata.authors.0.role", "模型"));
        var lines = new ArrayList<IChatComponent>();
        CatalogModelTooltipFormatter.metadata(lines, metadata, "zh_cn", false, "local:m.ysm", "hash:fixture");
        check(lines.size() == 7 && lines.get(0).getUnformattedTextForChat().equals("角色")
            && lines.get(0).getChatStyle().getColor() == EnumChatFormatting.GOLD
            && lines.get(1).getUnformattedTextForChat().equals("One")
            && lines.get(2).getUnformattedTextForChat().isEmpty()
            && lines.get(3).getUnformattedTextForChat().equals("Two"), "localized summary and multiline tips");
        var authors = (IChatComponent) ((ChatComponentTranslation) lines.get(5)).getFormatArgs()[0];
        check(authors.getUnformattedTextForChat().equals("模型: 小明丨Bob")
            && authors.getChatStyle().getColor() == EnumChatFormatting.DARK_GRAY, "localized role and author summary");
        lines.clear();
        CatalogModelTooltipFormatter.metadata(lines, null, "en_us", true, "local:m.ysm", "hash:fixture");
        check(lines.size() == 2 && ((ChatComponentTranslation) lines.get(0)).getKey().endsWith(".file")
            && ((ChatComponentTranslation) lines.get(1)).getKey().endsWith(".hash"), "Shift reads address and identity");
        var geometry = new GeoModel();
        var root = new GeoBone();
        root.childBones.add(new GeoBone());
        geometry.topLevelBones.add(root);
        CatalogModelTooltipFormatter.stats(lines, geometry, 7);
        var counts = ((ChatComponentTranslation) lines.get(3)).getFormatArgs();
        var textures = ((ChatComponentTranslation) lines.get(4)).getFormatArgs();
        check(counts[0].equals(2) && counts[1].equals(0) && counts[2].equals(0) && textures[0].equals(7),
            "published skeleton and texture count");
    }

    private static void checkServerConfig() {
        var buf = Unpooled.buffer();
        try {
            var received = new S2CServerConfig();
            new S2CServerConfig(false, false, new String[] { "misc/a", "目录/角色", "misc/a" }).toBytes(buf);
            received.fromBytes(buf);
            check(received.hasMatchingAnimations() && !buf.isReadable(), "server default animation table round trip");
            check(!received.isCanSwitchModel() && !received.isRoamingSyncEnabled()
                && received.hiddenPaths().equals(Set.of("misc/a", "目录/角色")), "server hidden path round trip");
            var direct = Unpooled.directBuffer();
            try {
                direct.writeByte(39).writeBytes(buf, 0, buf.writerIndex()).skipBytes(1);
                received.fromBytes(direct);
                check(received.hasMatchingAnimations() && !direct.isReadable() && received.hiddenPaths().size() == 2,
                    "direct network buffer with a consumed discriminator");
                int last = direct.writerIndex() - 1;
                direct.setByte(last, direct.getByte(last) ^ 1);
                received.fromBytes(direct.readerIndex(1));
                check(!received.hasMatchingAnimations() && received.hiddenPaths().isEmpty()
                    && !received.isCanSwitchModel() && !received.isRoamingSyncEnabled(),
                    "invalid table discards the hidden list and keeps both player policy flags");
            } finally {
                direct.release();
            }
            buf.clear();
            new S2CServerConfig(true, false).toBytes(buf);
            check(buf.getInt(2) == 0 && buf.getInt(6) > 0, "empty hidden list still advertises defaults");
            received.fromBytes(buf);
            check(received.isCanSwitchModel() && !received.isRoamingSyncEnabled() && received.hiddenPaths().isEmpty(),
                "reply clears previous hidden paths");
            check(received.hasMatchingAnimations(), "default table without exclusions");
            int end = buf.writerIndex();
            for (int index : new int[] { 6, 10, 14, end - 1 }) {
                buf.setByte(index, buf.getByte(index) ^ 1);
                received.fromBytes(buf.readerIndex(0));
                check(!received.hasMatchingAnimations(), "reject changed count, length, name or payload hash");
                buf.setByte(index, buf.getByte(index) ^ 1);
            }
            for (int size : new int[] { 0, 2, 6, 10, end - 1 }) {
                received.fromBytes(buf.slice(0, size));
                check(!received.hasMatchingAnimations(), "reject missing or truncated default table");
            }
            received.fromBytes(buf.readerIndex(0).writeByte(1));
            check(!received.hasMatchingAnimations(), "reject trailing bytes");
            buf.clear();
            buf.writeBoolean(false).writeBoolean(false).writeInt(2).writeInt(1).writeByte(65)
                .writeInt(Integer.MAX_VALUE).writeByte(65);
            received.fromBytes(buf);
            check(received.hiddenPaths().isEmpty() && !received.isCanSwitchModel() && !received.isRoamingSyncEnabled(),
                "malformed extension keeps switches without partial hidden entries");
        } finally {
            buf.release();
        }
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
        passed++;
    }
}
