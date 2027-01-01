package com.fox.ysmu.client.preview;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.AnimationDomain;
import com.fox.ysmu.client.animation.controller.OpenYsmAnimationControllerRegistry;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.animation.store.AnimationBinder;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.animation.store.DefaultAnimationStores;
import com.fox.ysmu.client.animation.store.JsonAnimationBinder;
import com.fox.ysmu.model.preview.PreviewSource;
import com.fox.ysmu.model.resource.YsmControllerResources;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.util.GsonHelper;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonObject;

import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * ClientModelRenderTargetManager.java:379-396 and PreviewRenderHost.java:41-66,225-245. The GUI
 * entity borrows the worker's geometry and temporary texture for one draw. Its clip stores, controller
 * and script tables are scoped to that draw, with no registration as a selectable model.
 */
public final class DetachedPreviewTarget implements AutoCloseable {

    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();
    private final ResourceLocation modelId;
    private final ResourceLocation mainId;
    private final GeoModel model;
    private final ResourceLocation texture;
    private final Map<ResourceLocation, AnimationStore> stores;
    private final OpenYsmAnimationControllerRegistry.Prepared controllers;
    private final MolangScriptRegistry.Entry scripts;
    private final PackUserFunctions.Compiled functions;
    private final String identity;
    private final boolean translucent;
    private final boolean disableRotation;
    private boolean closed;

    private DetachedPreviewTarget(ResourceLocation modelId, GeoModel model, ResourceLocation texture,
        Map<ResourceLocation, AnimationStore> stores, OpenYsmAnimationControllerRegistry.Prepared controllers,
        PreviewSource source, boolean translucent) {
        this.modelId = modelId;
        this.mainId = ModelIdUtil.getMainId(modelId);
        this.model = model;
        this.texture = texture;
        this.stores = Collections.unmodifiableMap(stores);
        this.controllers = controllers;
        this.scripts = MolangScriptRegistry.detached(source.functions());
        var files = new LinkedHashMap<String, RawDataFile>();
        source.functions()
            .forEach((name, data) -> files.put(name, new RawDataFile("", data)));
        this.functions = PackUserFunctions.compile(files);
        this.identity = source.identity();
        this.translucent = translucent;
        this.disableRotation = source.disableRotation();
    }

    public static DetachedPreviewTarget current(ResourceLocation id) {
        Scope scope = CURRENT.get();
        if (scope == null || id == null) return null;
        var target = scope.target;
        return !target.closed && (target.modelId.equals(id) || target.stores.containsKey(id)) ? target : null;
    }

    /** Parse files on the preparation worker. Only the render thread binds to the engine parser. */
    public record Clips(Map<String, JsonObject> animations, List<byte[]> controllers) {

        public static Clips read(PreviewSource source) {
            var animations = new LinkedHashMap<String, JsonObject>();
            var controllers = new ArrayList<byte[]>();
            for (var entry : source.animations()
                .entrySet()) {
                String name = entry.getKey();
                if (YsmControllerResources.isControllerResource(name)) {
                    controllers.add(entry.getValue());
                    continue;
                }
                try {
                    var tree = GsonHelper
                        .fromJson(ysmu.GSON, new String(entry.getValue(), StandardCharsets.UTF_8), JsonObject.class);
                    if (tree == null) continue;
                    if (tree.has("animation_controllers")) controllers.add(entry.getValue());
                    else animations.put(name, tree);
                } catch (RuntimeException failure) {
                    ysmu.LOG.warn("Cannot parse detached animation file {}", name, failure);
                }
            }
            return new Clips(animations, controllers);
        }
    }

    public static DetachedPreviewTarget open(ResourceLocation modelId, PreviewSource source, GeoModel model,
        ResourceLocation texture, boolean translucent, Clips clips, MolangParser parser) {
        var main = ModelIdUtil.getMainId(modelId);
        Map<ResourceLocation, AnimationStore> stores = new LinkedHashMap<>();
        Map<String, List<AnimationBinder>> binders = new LinkedHashMap<>();
        Map<String, Set<String>> names = new LinkedHashMap<>();
        for (var entry : clips.animations()
            .entrySet()) {
            String name = entry.getKey();
            String domain = AnimationDomain.ofAnimationSet(name);
            try {
                var binder = new JsonAnimationBinder(name, entry.getValue(), parser);
                binders.computeIfAbsent(domain, ignored -> new ArrayList<>())
                    .add(binder.withSource(main, name, parser));
                names.computeIfAbsent(domain, ignored -> new LinkedHashSet<>())
                    .addAll(binder.names());
            } catch (RuntimeException failure) {
                ysmu.LOG.warn("Cannot prepare detached animation {}", name, failure);
            }
        }
        try {
            var defaults = DefaultAnimationStores.instance();
            for (String domain : AnimationDomain.ALL) {
                var fallback = defaults.isPublished(domain) ? defaults.store(domain) : null;
                stores.put(
                    AnimationDomain.animationFileId(modelId, domain),
                    ClientModelManager.createAnimationStore(
                        binders.getOrDefault(domain, List.of()),
                        names.getOrDefault(domain, Set.of()),
                        fallback));
            }
            var body = stores.get(main);
            var prepared = OpenYsmAnimationControllerRegistry.prepare(
                main,
                clips.controllers(),
                clips.controllers()
                    .isEmpty() ? null : body.names(),
                body);
            return new DetachedPreviewTarget(modelId, model, texture, stores, prepared, source, translucent);
        } catch (RuntimeException | Error failure) {
            stores.values()
                .forEach(AnimationStore::close);
            throw failure;
        }
    }

    public ResourceLocation mainId() {
        return mainId;
    }

    public GeoModel model() {
        return model;
    }

    public ResourceLocation texture() {
        return texture;
    }

    public Map<ResourceLocation, AnimationStore> animationStores() {
        return stores;
    }

    public OpenYsmAnimationControllerRegistry.Prepared controllers() {
        return controllers;
    }

    public MolangScriptRegistry.Entry scripts() {
        return scripts;
    }

    public PackUserFunctions.Compiled functions() {
        return functions;
    }

    public String identity() {
        return identity;
    }

    public boolean translucent() {
        return translucent;
    }

    public boolean disableRotation() {
        return disableRotation;
    }

    public Scope bind() {
        if (closed) throw new IllegalStateException("Preview target has been released");
        return new Scope(this);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        stores.values()
            .forEach(AnimationStore::close);
    }

    public static final class Scope implements AutoCloseable {

        private final DetachedPreviewTarget target;
        private final Scope previous;
        private final PackUserFunctions.Scope functions;
        private boolean closed;

        private Scope(DetachedPreviewTarget target) {
            this.target = target;
            previous = CURRENT.get();
            CURRENT.set(this);
            try {
                functions = new PackUserFunctions.Scope(target.mainId);
            } catch (RuntimeException | Error failure) {
                restore();
                throw failure;
            }
        }

        private void restore() {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }

        @Override
        public void close() {
            if (closed) return;
            if (CURRENT.get() != this) throw new IllegalStateException("Preview scopes must close in reverse order");
            closed = true;
            try {
                functions.close();
            } finally {
                restore();
            }
        }
    }
}
