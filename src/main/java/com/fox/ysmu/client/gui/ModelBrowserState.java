package com.fox.ysmu.client.gui;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientFailedCatalogEntry;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.model.catalog.CatalogRoot;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ModelPathUtil;
import com.fox.ysmu.ysmu;

/**
 * Folder (upstream calls it "pack") browsing state for the model selection GUI, ported from the 1.20 development
 * tree's {@code com.elfmcys.ysm.client.gui.CatalogBrowserState}.
 * <p>
 * The display path is the published catalog address. Legacy entries without an address keep the decoded model path.
 * Folder identity includes the root, while the folder label and breadcrumb show only the relative entry.
 * <p>
 * The rules this class implements are upstream's, in order:
 * <ul>
 * <li>Folders come from the server's pack list when it announced one (manifest name and description included), and are
 * otherwise derived from the models themselves: every parent hierarchy of every model becomes a folder, including the
 * intermediate ones ({@code a/b/c} yields the folders {@code a/} and {@code a/b/}). Upstream calls the derived ones
 * synthetic packs.</li>
 * <li>With an empty query, the "all models" category shows only the folders and models that are <b>direct children</b>
 * of the current folder. The star category shows every starred model flat, because it is a "show me my collection" view
 * rather than a place in the tree. The auth category is flat for the same reason and hides the models that are
 * restricted and not granted to this client - every other model, folders included, is treated exactly like the all
 * category treats it up to that one rule.</li>
 * <li>Search matches display paths, localized metadata and authors across folders. {@code #} limits the
 * results to folders, {@code @} selects authors. The caller supplies the localized metadata lookup.</li>
 * <li>The page number is remembered per folder, so going back into a folder returns to the page the user left.</li>
 * </ul>
 * The current folder and the per-folder page live in static fields on purpose, like both upstream generations: closing
 * and reopening the GUI returns the user to the folder they were browsing.
 */
public final class ModelBrowserState {

    /** A query with this prefix matches folder names only, mirroring upstream's {@code PACK_SEARCH_PREFIX}. */
    private static final String PACK_SEARCH_PREFIX = "#";
    private static final Set<String> MODEL_EXTENSIONS = Set.of(".zip", ".7z", ".ysm", ".mxc");

    // SessionCollectionPublication.java:560-573. The browser also sees presentation-only members.
    // Keep these out of the 1.7 runtime model, texture and identity registries.
    static Map<String, ResourceLocation> catalogPaths(Collection<ResourceLocation> runtime) {
        var paths = new HashMap<String, ResourceLocation>();
        for (var id : runtime) {
            if (ClientModelAccess.permitsRuntimeContent(id)) paths.putIfAbsent(displayPath(id), id);
        }
        for (var entry : ClientModelAccess.previews()) {
            var id = new ResourceLocation(
                ysmu.MODID,
                entry.key()
                    .model());
            paths.putIfAbsent(
                entry.location()
                    .value(),
                id);
        }
        return paths;
    }

    // CatalogRecord.java:46-52 and CatalogCardActions.java:12-24 use the same address for search and copying.
    public static String displayPath(ResourceLocation id) {
        var preview = ClientModelAccess.preview(id);
        if (preview != null) return preview.location()
            .value();
        var location = ModelIdentities.location(id);
        return location == null ? ModelIdUtil.getModelDisplayName(id) : location.value();
    }

    // ModelIdUtil.java:30-47 removes only recognized container extensions from a card's short label.
    public static String modelTitle(String path) {
        String name = ModelPathUtil.fileName(entry(path));
        int dot = name.lastIndexOf('.');
        return dot > 0 && MODEL_EXTENSIONS.contains(
            name.substring(dot)
                .toLowerCase(Locale.ROOT)) ? name.substring(0, dot) : name;
    }

    static String entry(String path) {
        for (var root : CatalogRoot.values()) {
            if (path.startsWith(root.prefix())) return path.substring(
                root.prefix()
                    .length());
        }
        return path;
    }

    // Global manifests already carry the full namespace. Never borrow a local manifest or its icon.
    static String manifestKey(String hierarchy) {
        return hierarchy.startsWith(CatalogRoot.GLOBAL.prefix()) ? hierarchy : entry(hierarchy);
    }

    private static final Map<String, Integer> PAGE_BY_PACK = new HashMap<>();
    private static String currentPack = "";

    /** Folders by hierarchy ({@code "wine_fox/"}); the value is the label shown on the tile. */
    private final Map<String, String> allPacks = new LinkedHashMap<>();

    /** Descriptions from the pack manifests, used only to match folder searches. */
    private final Map<String, String> packDescriptions = new LinkedHashMap<>();

    private List<ClientFailedCatalogEntry> allFailed = List.of();
    private List<ClientFailedCatalogEntry> failed = List.of();
    private List<String> allModels = Collections.emptyList();
    private List<String> models = Collections.emptyList();
    private List<String> packs = Collections.emptyList();
    private Category category = Category.ALL;
    private int maxPage;

    /**
     * Replaces the known folders and models.
     * <p>
     * Folders come from two sources. The authoritative one is the server's pack list ({@code packNames} /
     * {@code packDescriptions}); the other is derived from the models themselves, so a folder that exists only
     * because models live under it is still browsable. The derived folder gets the hierarchy's last segment as its
     * label, exactly like upstream's synthetic packs, and never overrides a real pack's own name.
     *
     * @param modelPaths       display paths of every model the client has; may be {@code null}
     * @param packNames        folder hierarchy to manifest name for the server's packs; may be {@code null}
     * @param packDescriptions folder hierarchy to manifest description; may be {@code null}
     */
    public void rebuild(Collection<String> modelPaths, Map<String, String> packNames,
        Map<String, String> packDescriptions) {
        rebuild(modelPaths, packNames, packDescriptions, List.of());
    }

    public void rebuild(Collection<String> modelPaths, Map<String, String> packNames,
        Map<String, String> packDescriptions, List<ClientFailedCatalogEntry> failures) {
        allPacks.clear();
        this.packDescriptions.clear();
        List<String> known = modelPaths == null ? new ArrayList<>() : new ArrayList<>(modelPaths);
        Collections.sort(known);
        allFailed = failures.stream()
            .sorted(Comparator.comparing(ClientFailedCatalogEntry::displayPath))
            .toList();
        for (var failure : allFailed) {
            addSyntheticPacks(ModelPathUtil.parentHierarchy(failure.displayPath()));
        }
        for (String path : known) {
            addSyntheticPacks(ModelPathUtil.parentHierarchy(path));
        }
        if (packNames != null) {
            // The 1.7.10 pack channel still keys manifests by relative directory. Resolve those names
            // against the actual model addresses without adding an empty duplicate at the top level.
            var mapped = new HashSet<String>();
            for (String hierarchy : allPacks.keySet()) {
                String relative = manifestKey(hierarchy);
                if (!relative.equals(hierarchy) && packNames.containsKey(relative)) {
                    mapped.add(relative);
                    applyManifest(hierarchy, relative, packNames, packDescriptions);
                }
            }
            for (String hierarchy : packNames.keySet()) {
                if (hierarchy == null || hierarchy.isEmpty()) continue;
                if (!mapped.contains(hierarchy) || allPacks.containsKey(hierarchy)) {
                    applyManifest(hierarchy, hierarchy, packNames, packDescriptions);
                }
            }
        }
        allModels = known;
        if (!currentPack.isEmpty() && !allPacks.containsKey(currentPack)) {
            currentPack = "";
        }
    }

    /**
     * Applies the search query, the category and the current folder, producing the two lists the grid draws.
     * <p>
     * Upstream has a second overload of this rule for its <em>failed</em> entries
     * ({@code client/gui/CatalogBrowserState.java:88-91}: the auth category keeps only {@code CatalogAccess.AUTHORIZED}
     * failures). This port's browser has no failed-entry list - a model either registered or was never seen - so that
     * overload has no counterpart here rather than a second, differently-shaped filter.
     *
     * @param query    raw text of the search box; may be {@code null}
     * @param needAuth decides whether a model is restricted and this client holds no grant for it, which is the one
     *                 thing the auth category hides ({@code CatalogBrowserState.java:108-109}); may be {@code null}
     * @param starred  decides whether a model belongs to the star category; may be {@code null}
     */
    public void filter(String query, Predicate<String> needAuth, Predicate<String> starred) {
        filter(query, needAuth, starred, null);
    }

    // CatalogBrowserState.java:50-74,92-157 includes matching folders on ordinary text searches.
    public void filter(String query, Predicate<String> needAuth, Predicate<String> starred,
        BiPredicate<String, String> matchesMetadata) {
        filter(query, needAuth, starred, matchesMetadata, Collections.emptySet());
    }

    public void filter(String query, Predicate<String> needAuth, Predicate<String> starred,
        BiPredicate<String, String> matchesMetadata, Set<String> hiddenPaths) {
        String search = query == null ? ""
            : query.strip()
                .toLowerCase(Locale.ENGLISH);

        List<String> visibleModels = new ArrayList<>();
        for (String path : allModels) {
            if (!hiddenPaths.contains(path) && isVisible(path, search, needAuth, starred, matchesMetadata)) {
                visibleModels.add(path);
            }
        }
        models = visibleModels;
        // CatalogBrowserState.java:58-89. Failed entries have no author or favourite metadata.
        failed = allFailed.stream()
            .filter(entry -> {
                String path = entry.displayPath();
                if (category == Category.STAR || hiddenPaths.contains(path)) return false;
                if (category == Category.AUTH && !entry.authorizationRequired()) return false;
                if (search.isEmpty()) return category != Category.ALL || parent(path).equals(currentPack);
                return !search.startsWith(PACK_SEARCH_PREFIX) && !search.startsWith("@")
                    && path.toLowerCase(Locale.ENGLISH)
                        .contains(search);
            })
            .toList();

        if (category != Category.ALL) {
            packs = Collections.emptyList();
        } else {
            String packSearch = search.startsWith(PACK_SEARCH_PREFIX) ? search.substring(1) : search;
            List<String> visiblePacks = new ArrayList<>();
            for (String hierarchy : allPacks.keySet()) {
                boolean matches = search.isEmpty() ? parent(hierarchy).equals(currentPack)
                    : packMatches(hierarchy, packSearch);
                if (matches) {
                    visiblePacks.add(hierarchy);
                }
            }
            Collections.sort(visiblePacks);
            packs = visiblePacks;
        }

        maxPage = Math.max(0, (models.size() + failed.size() + packs.size() - 1) / 10);
        if (page() > maxPage) {
            resetPage();
        }
    }

    private boolean isVisible(String path, String search, Predicate<String> needAuth, Predicate<String> starred,
        BiPredicate<String, String> matchesMetadata) {
        // Upstream checks the auth rule first and the star rule second (CatalogBrowserState.java:108-113). Upstream
        // asks the entry itself whether it is restricted and the passed-in predicate whether it is granted; this class
        // holds display paths and knows nothing about access, so the caller folds both facts into one predicate - the
        // same division of labour as the star rule below. A null predicate means "nothing is locked", like a null star
        // predicate means "nothing is starred".
        if (category == Category.AUTH && needAuth != null && needAuth.test(path)) {
            return false;
        }
        if (category == Category.STAR && (starred == null || !starred.test(path))) {
            return false;
        }
        if (search.isEmpty()) {
            // Inside a folder the grid shows that folder's content; the star and auth views are flat by design,
            // because upstream drops the folder list in every category but "all" (CatalogBrowserState.java:125).
            return category != Category.ALL || parent(path).equals(currentPack);
        }
        if (search.startsWith(PACK_SEARCH_PREFIX)) return false;
        if (!search.startsWith("@") && path.toLowerCase(Locale.ENGLISH)
            .contains(search)) return true;
        return matchesMetadata != null && matchesMetadata.test(path, search);
    }

    private boolean packMatches(String hierarchy, String search) {
        if (hierarchy.toLowerCase(Locale.ENGLISH)
            .contains(search)) {
            return true;
        }
        String name = allPacks.get(hierarchy);
        if (name != null && name.toLowerCase(Locale.ENGLISH)
            .contains(search)) {
            return true;
        }
        String description = packDescriptions.get(hierarchy);
        return description != null && description.toLowerCase(Locale.ENGLISH)
            .contains(search);
    }

    /** Adds every hierarchy prefix of {@code hierarchy}, so intermediate folders are browsable. */
    private void applyManifest(String hierarchy, String key, Map<String, String> names,
        Map<String, String> descriptions) {
        String name = names.get(key);
        allPacks.put(hierarchy, name == null || name.isBlank() ? ModelPathUtil.lastFolderName(entry(hierarchy)) : name);
        if (descriptions != null) packDescriptions.put(hierarchy, descriptions.get(key));
    }

    private void addSyntheticPacks(String hierarchy) {
        while (!hierarchy.isEmpty()) {
            String relative = entry(hierarchy);
            if (relative.isEmpty()) return;
            allPacks.putIfAbsent(hierarchy, ModelPathUtil.lastFolderName(relative));
            hierarchy = parent(hierarchy);
        }
    }

    // CatalogBrowserState.java:223-245. The legacy wire format keeps a trailing slash on folders.
    private String parent(String path) {
        String trimmed = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        String parent = ModelPathUtil.parentHierarchy(trimmed);
        if (!parent.isEmpty()) return parent;
        String relative = entry(trimmed);
        if (relative.isEmpty() || relative.equals(trimmed)) return "";
        String root = trimmed.substring(0, trimmed.length() - relative.length());
        return allPacks.containsKey(root) ? root : "";
    }

    public List<ClientFailedCatalogEntry> failed() {
        return failed;
    }

    public List<String> models() {
        return models;
    }

    public List<String> packs() {
        return packs;
    }

    /** The label of a folder tile: the last segment of its hierarchy. */
    public String packName(String hierarchy) {
        String name = allPacks.get(hierarchy);
        return name == null ? ModelPathUtil.lastFolderName(entry(hierarchy)) : name;
    }

    public String currentPack() {
        return currentPack;
    }

    /** Opens a folder. Callers reset the page through the per-folder page map. */
    public void enterPack(String hierarchy) {
        currentPack = hierarchy == null ? "" : hierarchy;
        resetPage();
    }

    /** Moves to the parent folder and forgets the page this folder was left on, like upstream. */
    public void backToParent() {
        String previous = currentPack;
        currentPack = parent(currentPack);
        PAGE_BY_PACK.remove(previous);
    }

    public Category category() {
        return category;
    }

    public void category(Category category) {
        this.category = category == null ? Category.ALL : category;
        resetPage();
    }

    public int page() {
        Integer stored = PAGE_BY_PACK.get(currentPack);
        return stored == null ? 0 : stored;
    }

    public void page(int page) {
        PAGE_BY_PACK.put(currentPack, page);
    }

    public void resetPage() {
        page(0);
    }

    public int maxPage() {
        return maxPage;
    }

    /**
     * Which slice of the models the grid shows; only {@link #ALL} has folders. The constants keep upstream's names and
     * order ({@code CatalogBrowserState.java:257-261}).
     */
    public enum Category {
        ALL,
        AUTH,
        STAR
    }
}
