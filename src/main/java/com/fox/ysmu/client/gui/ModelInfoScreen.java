package com.fox.ysmu.client.gui;

import java.awt.Desktop;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import javax.annotation.Nullable;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelMetadataRegistry;
import com.fox.ysmu.client.ClientModelMetadataRegistry.Author;
import com.fox.ysmu.client.ClientModelMetadataRegistry.Metadata;
import com.fox.ysmu.client.ModelTargetRetention;
import com.fox.ysmu.client.gui.button.AuthorButton;
import com.fox.ysmu.client.gui.button.FlatColorButton;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

/**
 * Model information screen: the model's name, tips, license, its authors, each on a tile with the avatar declared
 * in the model's {@code ysm.json}, and up to two of the model's declared metadata links. This is the 1.7.10 port of
 * the 1.20 tree's {@code com.elfmcys.ysm.client.gui.ModelInfoScreen}, and it is the only place in YSMU where author
 * avatars are rendered - the metadata was already parsed and synced before this screen existed, but nothing displayed
 * it.
 * <p>
 * Upstream shows five author tiles per page with {@code <}/{@code >} buttons and its two link buttons in a column on
 * the right ({@code ModelInfoScreen.java:98-127}); the author layout is the same here, with the screen's 420x235
 * frame matching the model selection screen it returns to. The links are drawn as one row under the author row
 * instead of upstream's right-hand column, because in this frame that column is where the author tiles are.
 */
public class ModelInfoScreen extends GuiScreen {

    private static final int AUTHORS_PER_PAGE = 5;
    private static final int AUTHOR_X_STEP = 75;
    private static final int AUTHOR_HEIGHT = 130;
    /** Left edge of the author row, and the first free column after it, in frame coordinates. */
    private static final int AUTHOR_X = 25;
    private static final int AUTHOR_Y = 52;
    private static final int AUTHORS_WIDTH = AUTHOR_X + AUTHOR_X_STEP * AUTHORS_PER_PAGE;
    /** How many links upstream draws: {@code Math.min(links.size(), 2)} (its {@code ModelInfoScreen.java:112}). */
    private static final int MAX_LINKS = 2;
    /** The link row: below the author row, above the page indicator, in frame coordinates. */
    private static final int LINK_X = 5;
    private static final int LINK_Y = 186;
    private static final int LINK_WIDTH = 90;
    private static final int LINK_HEIGHT = 18;
    private static final int LINK_X_STEP = 95;
    /** Widget id of the first link button; ids 0-2 are the page arrows and the return button, 10+ are author tiles. */
    private static final int LINK_BUTTON_ID_BASE = 20;

    private final PlayerModelScreen parent;
    private final ResourceLocation modelId;
    private final ModelTargetRetention.Binding binding = new ModelTargetRetention.Binding();
    /** The URLs of the link buttons currently on screen, in button order; parallel to {@link #linkButtons}. */
    private final List<String> linkUrls = new ArrayList<>();
    private final List<FlatColorButton> linkButtons = new ArrayList<>();
    private AuthorPage page;
    private int x;
    private int y;

    public ModelInfoScreen(PlayerModelScreen parent, ResourceLocation modelId) {
        this.parent = parent;
        this.modelId = modelId;
    }

    /**
     * Upstream ModelInfoScreen.java:76-118,154-163. One screen owns one model. In this port its metadata
     * can be filled in place and the ordered, immutable link map is published separately. Keep only the
     * five visible authors so a replacement can still retire the preceding page's exact image requests.
     */
    record AuthorPage(int first, int count, int revision, List<Author> authors, Map<String, String> links)
        implements AutoCloseable {

        static AuthorPage open(ResourceLocation modelId, int first) {
            Metadata metadata = ClientModelMetadataRegistry.get(modelId);
            List<Author> all = metadata == null ? Collections.emptyList() : metadata.authors;
            if (first >= all.size()) first = 0;
            return new AuthorPage(
                first,
                all.size(),
                metadata == null ? 0 : metadata.revision(),
                List.copyOf(all.subList(first, Math.min(first + AUTHORS_PER_PAGE, all.size()))),
                ModelConfigRegistry.linksFor(modelId));
        }

        boolean matches(ResourceLocation modelId, int start) {
            Metadata metadata = ClientModelMetadataRegistry.get(modelId);
            return first == start && revision == (metadata == null ? 0 : metadata.revision())
                && links == ModelConfigRegistry.linksFor(modelId);
        }

        AuthorPage refresh(ResourceLocation modelId, int start) {
            if (matches(modelId, start)) return this;
            var next = open(modelId, start);
            // ModelInfoScreen.java:82-118 keeps image requests when only widgets change. A late
            // translation or link update keeps the same author objects, even during a transfer.
            if (first != next.first || !authors.equals(next.authors)) close();
            return next;
        }

        @Nullable
        Author author(int slot) {
            return slot < authors.size() ? authors.get(slot) : null;
        }

        @Override
        public void close() {
            for (Author author : authors) ClientModelMetadataRegistry.releaseAvatar(author);
        }
    }

    @Override
    public void initGui() {
        showPage(page == null ? 0 : page.first());
    }

    private void showPage(int start) {
        binding.bind(modelId);
        page = page == null ? AuthorPage.open(modelId, start) : page.refresh(modelId, start);
        this.buttonList.clear();
        this.x = (width - 420) / 2;
        this.y = (height - 235) / 2;

        for (int slot = 0; slot < AUTHORS_PER_PAGE; slot++) {
            int index = page.first() + slot;
            // Empty slots are rendered as placeholders, like upstream: the row keeps its shape and the page arrows
            // stay where the user last saw them.
            Author author = page.author(slot);
            this.buttonList.add(
                new AuthorButton(10 + slot, x + AUTHOR_X + AUTHOR_X_STEP * slot, y + AUTHOR_Y, author, modelId, index));
        }

        this.buttonList.add(
            new FlatColorButton(0, x + 2, y + AUTHOR_Y, 18, AUTHOR_HEIGHT, "<")
                .setTooltips("gui.yes_steve_model.pre_page"));
        this.buttonList.add(
            new FlatColorButton(1, x + AUTHORS_WIDTH, y + AUTHOR_Y, 18, AUTHOR_HEIGHT, ">")
                .setTooltips("gui.yes_steve_model.next_page"));
        this.buttonList
            .add(new FlatColorButton(2, x + 330, y + 210, 85, 18, I18n.format("gui.yes_steve_model.model.return")));

        this.addLinkButtons();
    }

    /**
     * The model's declared links, one button each, at most {@link #MAX_LINKS} of them - upstream's own cap
     * ({@code ModelInfoScreen.java:111-124}). The label is upstream's rule: a preset for the {@code home} and
     * {@code donate} types ({@code gui.yes_steve_model.url.home} / {@code ...url.donate}, its
     * {@code LINK_TYPE_PRESET} at {@code :37-40}), else the declared type itself. The URL goes on the tooltip, since
     * a pack may declare a type no preset names.
     */
    private void addLinkButtons() {
        this.linkButtons.clear();
        this.linkUrls.clear();
        List<Map.Entry<String, String>> links = firstLinks(page.links());
        for (int i = 0; i < links.size(); i++) {
            Map.Entry<String, String> link = links.get(i);
            FlatColorButton button = new FlatColorButton(
                LINK_BUTTON_ID_BASE + i,
                x + LINK_X + LINK_X_STEP * i,
                y + LINK_Y,
                LINK_WIDTH,
                LINK_HEIGHT,
                linkLabel(link.getKey()));
            button.setTooltips(Collections.singletonList(link.getValue()));
            this.linkButtons.add(button);
            this.linkUrls.add(link.getValue());
            this.buttonList.add(button);
        }
    }

    /**
     * The links this screen shows for a model: its declared order, cut to {@link #MAX_LINKS}. Static and free of
     * client state so the cap and the order can be checked without a live screen.
     */
    static List<Map.Entry<String, String>> visibleLinks(@Nullable ResourceLocation modelId) {
        return firstLinks(ModelConfigRegistry.linksFor(modelId));
    }

    private static List<Map.Entry<String, String>> firstLinks(Map<String, String> links) {
        if (links.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map.Entry<String, String>> visible = new ArrayList<>(MAX_LINKS);
        for (Map.Entry<String, String> link : links.entrySet()) {
            if (visible.size() >= MAX_LINKS) {
                break;
            }
            visible.add(link);
        }
        return visible;
    }

    /** Upstream's label rule ({@code ModelInfoScreen.java:117-121}): a home/donate preset, else the type itself. */
    private String linkLabel(@Nullable String type) {
        // Upstream ModelInfoScreen.java:137-143: localize display only; retain the original URL.
        Metadata metadata = ClientModelMetadataRegistry.get(modelId);
        String localized = metadata == null ? null
            : metadata.localized("metadata.link." + type, ClientModelMetadataRegistry.currentLocale());
        if (localized != null && !localized.isBlank()) return localized;
        if ("home".equals(type)) {
            return I18n.format("gui.yes_steve_model.url.home");
        }
        if ("donate".equals(type)) {
            return I18n.format("gui.yes_steve_model.url.donate");
        }
        return type == null ? "" : type;
    }

    // ModelInfoScreen.java:154-157. In 1.7.10 publication may run between a tick and the next GUI draw.
    private boolean refreshPage() {
        if (page != null && page.matches(modelId, page.first())) return false;
        initGui();
        return true;
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        // A button from the old page must never activate the new link at the same position.
        if (refreshPage()) return;
        switch (button.id) {
            case 0:
                if (page.first() > 0) showPage(Math.max(0, page.first() - AUTHORS_PER_PAGE));
                break;
            case 1:
                if (page.first() + AUTHORS_PER_PAGE < page.count()) showPage(page.first() + AUTHORS_PER_PAGE);
                break;
            case 2:
                parent.showSelectionPage(parent);
                break;
            default:
                if (button instanceof AuthorButton) {
                    copyFirstContact((AuthorButton) button);
                } else if (button.id >= LINK_BUTTON_ID_BASE) {
                    // The ids are re-issued in declaration order by addLinkButtons, so the offset is the index.
                    int linkIndex = button.id - LINK_BUTTON_ID_BASE;
                    if (linkIndex < this.linkUrls.size()) {
                        openLink(this.linkUrls.get(linkIndex));
                    }
                }
                break;
        }
    }

    /**
     * Opens a declared link. Upstream opens a confirmation screen and then hands the URL to the platform
     * ({@code ModelInfoScreen.java:130-139}: {@code ConfirmLinkScreen} then {@code Util.getPlatform().openUri});
     * 1.7.10 has neither the confirmation screen nor a platform helper, so this is the external-open shape the port
     * already uses for model folders ({@code OpenModelFolderScreen.java:32-39}: {@code Desktop}). The click is the
     * confirmation, and because a JVM without a desktop would otherwise swallow the click silently, the URL is copied
     * to the clipboard - the same interaction this very screen uses for an author's contact
     * ({@link #copyFirstContact}) - and the reason is logged.
     */
    private void openLink(@Nullable String url) {
        if (url == null || url.trim()
            .isEmpty()) {
            return;
        }
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop()
                .isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop()
                    .browse(new URI(url));
                return;
            }
        } catch (Exception e) {
            ysmu.LOG.warn("Could not open the model's link {} in a browser", url, e);
        }
        setClipboardString(url);
    }

    /**
     * Copies the author's first contact. Upstream opens {@code http(s)} contacts in the browser after a confirmation
     * screen and copies everything else; this port copies in both cases, which needs no external process and still
     * gives the user the address.
     */
    private void copyFirstContact(AuthorButton button) {
        String contact = button.firstContact();
        if (contact == null) {
            return;
        }
        setClipboardString(contact);
        button.copiedContact = contact;
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        refreshPage();
        this.drawDefaultBackground();
        this.drawGradientRect(x, y, x + 420, y + 235, 0xff_222222, 0xff_222222);

        Metadata metadata = ClientModelMetadataRegistry.get(this.modelId);
        // The pack's own language table for the running locale comes first, then the name the geometry declares, then
        // the leaf name: upstream ModelInfoView.translateOr:91-93 returns the caller's default when neither the
        // requested locale nor en_us declares the key.
        String locale = ClientModelMetadataRegistry.currentLocale();
        String title = ClientModelMetadataRegistry
            .displayName(this.modelId, locale, ModelIdUtil.getModelFileName(this.modelId));
        this.drawCenteredString(fontRendererObj, title, x + 210, y + 6, 0xFF_AA00);

        // ModelInfoScreen.java:192-199 also resolves localized tips when no literal tips were supplied.
        String tips = metadata == null ? "" : metadata.localizedOr("metadata.tips", locale, metadata.tips);
        if (!tips.isBlank()) {
            int lineY = y + 20;
            for (String line : fontRendererObj.listFormattedStringToWidth(tips, 410)) {
                if (lineY > y + AUTHOR_Y - fontRendererObj.FONT_HEIGHT) {
                    break;
                }
                this.drawString(fontRendererObj, line, x + 5, lineY, 0xAA_AAAA);
                lineY += fontRendererObj.FONT_HEIGHT;
            }
        }

        String pageInfo = String.format(
            "%d/%d",
            page.first() / AUTHORS_PER_PAGE + 1,
            Math.max(1, (page.count() + AUTHORS_PER_PAGE - 1) / AUTHORS_PER_PAGE));
        this.drawString(fontRendererObj, pageInfo, x + 205, y + 210, 0xF3EFE0);

        if (metadata != null && !metadata.license.trim()
            .isEmpty()) {
            this.drawString(
                fontRendererObj,
                I18n.format("gui.yes_steve_model.model.license", metadata.license),
                x + 5,
                y + 220,
                0xFF_FFFFFF);
        }

        super.drawScreen(mouseX, mouseY, partialTicks);

        for (Object button : this.buttonList) {
            if (button instanceof AuthorButton authorButton) {
                if (!authorButton.func_146115_a()) {
                    continue;
                }
                List<String> tooltips = new ArrayList<>(authorButton.tooltips);
                if (authorButton.copiedContact != null) {
                    tooltips.add(EnumChatFormatting.GREEN + authorButton.copiedContact);
                }
                if (!tooltips.isEmpty()) {
                    tooltips.add(
                        EnumChatFormatting.DARK_GRAY
                            + I18n.format("gui.yes_steve_model.model.info.contact.click_hint"));
                    this.func_146283_a(tooltips, mouseX, mouseY);
                }
            } else if (button instanceof FlatColorButton && this.linkButtons.contains(button)) {
                // A link button's tooltip is the URL itself (see addLinkButtons), which is the only place a pack's
                // custom link type says where it goes. Matching on this screen's own link buttons keeps the page
                // arrows' tooltips out of this loop, which never drew them before.
                FlatColorButton linkButton = (FlatColorButton) button;
                if (linkButton.func_146115_a() && linkButton.tooltips != null && !linkButton.tooltips.isEmpty()) {
                    this.func_146283_a(new ArrayList<>(linkButton.tooltips), mouseX, mouseY);
                }
            }
        }
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    @Override
    public void onGuiClosed() {
        if (page != null) page.close();
        page = null;
        binding.close();
        parent.releaseSelectionGrant();
    }
}
