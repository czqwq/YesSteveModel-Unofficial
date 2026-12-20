package com.fox.ysmu.client.compat;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;

import javax.annotation.Nullable;

import com.fox.ysmu.client.texture.OuterFileTexture;
import com.fox.ysmu.client.texture.PbrComponentTexture;
import com.fox.ysmu.ysmu;

/** Optional exact-class host loader, mirroring upstream IrisCompat:154-199. No Angelica linkage. */
public final class AngelicaPbrCompat {

    /**
     * The host's {@code PBRTextureManager} singleton, or {@code null} when no host is present.
     * <p>
     * {@code volatile} because {@link #isAvailable()} and {@link #isConsumingPbr()} are read from the model loader
     * thread (the PBR component decode gate in {@code ClientModelManager#buildModel}) while {@link #init()} writes it
     * on the client thread. The loader task submission already gives the write a happens-before edge, but the field is
     * cheap to publish properly and this keeps the answer correct for any future off-thread reader.
     */
    private static volatile Object manager;
    private static Method delete;
    /**
     * The host's Iris API ({@code net.irisshaders.iris.api.v0.IrisApi}), or {@code null} when it is not shipped.
     * <p>
     * This answers "is a shader pack consuming the PBR components right now", which is a different question from "is a
     * PBR host present" ({@link #isAvailable()}). It is loaded in its own {@link #loadShaderPackState()} step so an
     * older Angelica without this API leaves only the shader answer unknown - never the host itself.
     */
    @Nullable
    private static volatile Object irisApi;
    /** {@code IrisApi#isShaderPackInUse()} on {@link #irisApi}, or {@code null} when the API is unavailable. */
    @Nullable
    private static volatile Method isShaderPackInUse;
    /**
     * Test override for the shader answer, consulted before the reflective call. {@code null} means "ask the host".
     * Only written by {@link #installShaderPackInUseForTest(Boolean)}; production never sets it.
     */
    @Nullable
    private static volatile Boolean shaderPackInUseForTest;
    private static boolean attempted;

    private AngelicaPbrCompat() {}

    public static void init() {
        if (attempted) return;
        attempted = true;
        try {
            Class<?> loader = Class.forName("net.coderbot.iris.texture.pbr.loader.PBRTextureLoader");
            Class<?> registry = Class.forName("net.coderbot.iris.texture.pbr.loader.PBRTextureLoaderRegistry");
            Class<?> consumer = Class
                .forName("net.coderbot.iris.texture.pbr.loader.PBRTextureLoader$PBRTextureConsumer");
            Class<?> hostManager = Class.forName("net.coderbot.iris.texture.pbr.PBRTextureManager");
            manager = hostManager.getField("INSTANCE")
                .get(null);
            delete = hostManager.getMethod("onDeleteTexture", int.class);
            Method normal = consumer
                .getMethod("acceptNormalTexture", net.minecraft.client.renderer.texture.AbstractTexture.class);
            Method specular = consumer
                .getMethod("acceptSpecularTexture", net.minecraft.client.renderer.texture.AbstractTexture.class);
            Object proxy = Proxy
                .newProxyInstance(loader.getClassLoader(), new Class<?>[] { loader }, (self, method, args) -> {
                    if (method.getName()
                        .equals("load")) {
                        OuterFileTexture base = (OuterFileTexture) args[0];
                        Map<Integer, PbrComponentTexture> components = base
                            .preparePbr((net.minecraft.client.resources.IResourceManager) args[1]);
                        PbrPublication.publish(components, (role, component) -> {
                            (role == 1 ? normal : specular).invoke(args[2], component);
                            base.trackPbr(role, component);
                        });
                        return null;
                    }
                    if (method.getName()
                        .equals("toString")) return "YSMU PBR loader";
                    if (method.getName()
                        .equals("hashCode")) return System.identityHashCode(self);
                    if (method.getName()
                        .equals("equals")) return self == args[0];
                    return null;
                });
            Object registryInstance = registry.getField("INSTANCE")
                .get(null);
            Object existing = registry.getMethod("getLoader", Class.class)
                .invoke(registryInstance, OuterFileTexture.class);
            if (existing == null) {
                registry.getMethod("register", Class.class, loader)
                    .invoke(registryInstance, OuterFileTexture.class, proxy);
            } else {
                ysmu.LOG.warn("OuterFileTexture already has a PBR loader; leaving host registration unchanged");
            }
        } catch (ClassNotFoundException absent) {
            manager = null;
            delete = null;
        } catch (ReflectiveOperationException | LinkageError failure) {
            manager = null;
            delete = null;
            ysmu.LOG.warn("Optional Angelica PBR loader unavailable: {}", failure.toString());
        }
        // Deliberately outside the host try/catch: a missing Iris API must only leave the shader answer unknown (the
        // safe eager fallback), not clear the manager and disable the loader above.
        loadShaderPackState();
    }

    /**
     * Links the host's public Iris API, which tells {@link #isConsumingPbr()} whether a shader pack is actually using
     * the normal/specular components.
     * <p>
     * Kept in its own try/catch and called after the host-loader block. An older Angelica without
     * {@code net.irisshaders.iris.api.v0.IrisApi}, a host that throws while resolving it, or one whose API has a
     * different shape all leave {@link #irisApi}/{@link #isShaderPackInUse} null; {@link #isConsumingPbr()} then
     * answers true, i.e. keeps the eager decode this gate is replacing. That fallback is the point: an unknown shader
     * state must never move the 147-188 ms decode onto the render thread.
     */
    private static void loadShaderPackState() {
        try {
            Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            Object instance = api.getMethod("getInstance")
                .invoke(null);
            Method inUse = api.getMethod("isShaderPackInUse");
            irisApi = instance;
            isShaderPackInUse = inUse;
        } catch (ClassNotFoundException absent) {
            irisApi = null;
            isShaderPackInUse = null;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            irisApi = null;
            isShaderPackInUse = null;
            ysmu.LOG.debug(
                "Iris shader state unavailable ({}); PBR components stay eagerly decoded",
                unavailable.toString());
        }
    }

    public static void invalidate(int oldBaseId) {
        if (manager == null) return;
        try {
            delete.invoke(manager, oldBaseId);
        } catch (ReflectiveOperationException failure) {
            ysmu.LOG.warn("Could not invalidate Angelica PBR holder {}: {}", oldBaseId, failure.toString());
        }
    }

    /**
     * Whether this client has a host that will consume an {@link OuterFileTexture}'s PBR components, i.e. whether the
     * loader registered above can ever be called.
     * <p>
     * This only answers "is a host present". Whether decoding the components is worth doing also depends on
     * {@link #isConsumingPbr()}: a host whose shader pack is off never asks for them.
     * <p>
     * The components (normal/specular images) are decoded on the model loader thread and retained by the published
     * texture, and their <b>only</b> consumer is {@link OuterFileTexture#preparePbr}, which is called from the proxy
     * loader this class registers with the host's {@code PBRTextureLoaderRegistry} (see {@link #init()}). Without a
     * host there is no caller, so decoding them would retain two extra {@code w·h·4} pixel buffers per PBR texture for
     * nothing - the payload's compressed bytes are dropped when the model is published, so nothing could use them
     * later either.
     * <p>
     * {@code init()} is called once from {@code ClientProxy#init} ({@code ClientProxy.java:43}), before any model is
     * loaded (the built-in default is materialised after the first {@code TextureStitchEvent.Post}, server models
     * after login), so this answer is fixed before the first decode and can be read from the loader thread. A host
     * that only becomes available after mod init is not supported - the field is only written by {@code init()}.
     */
    public static boolean isAvailable() {
        return manager != null;
    }

    /**
     * Whether PBR components are consumed by this client right now, i.e. whether decoding them eagerly in
     * {@code ClientModelManager#buildModel} can be observed.
     * <p>
     * Angelica only routes an {@link OuterFileTexture} through the registered PBR loader while a shader pack is in use;
     * with shaders off it renders fixed-function and never asks for normal/specular maps. The compressed component
     * bytes still travel with the texture, so enabling a shader pack later decodes them on demand in
     * {@link OuterFileTexture#preparePbr} instead of losing them.
     * <p>
     * Answers, in order:
     * <ul>
     * <li>no host at all - {@code false};</li>
     * <li>a test override (see {@link #installShaderPackInUseForTest(Boolean)}) - that value;</li>
     * <li>a host that cannot answer (old Angelica without {@code IrisApi}, or a reflective failure) - {@code true},
     * the safe eager fallback;</li>
     * <li>otherwise the host's own {@code isShaderPackInUse()}.</li>
     * </ul>
     */
    public static boolean isConsumingPbr() {
        boolean hostAvailable = manager != null;
        // Do not even ask the host when it is absent: the loader cannot exist, so the answer is already false.
        return consumesPbr(hostAvailable, hostAvailable ? shaderPackInUse() : null);
    }

    /**
     * The pure part of {@link #isConsumingPbr()}, package-visible so the headless fixture can pin the table without an
     * Angelica installation.
     *
     * @param hostAvailable   whether the host's PBR loader is registered
     * @param shaderPackInUse the host's answer, or {@code null} when it could not be obtained
     */
    static boolean consumesPbr(boolean hostAvailable, @Nullable Boolean shaderPackInUse) {
        if (!hostAvailable) {
            return false;
        }
        return shaderPackInUse == null || shaderPackInUse;
    }

    /**
     * The shader-pack answer, or {@code null} when it is unknown. The test override wins so a fixture can exercise the
     * gate without the host; an unknown answer stays eager because guessing "off" would move the decode onto the
     * render thread.
     */
    @Nullable
    static Boolean shaderPackInUse() {
        Boolean override = shaderPackInUseForTest;
        if (override != null) {
            return override;
        }
        Object api = irisApi;
        Method method = isShaderPackInUse;
        if (api == null || method == null) {
            return null;
        }
        try {
            Object answer = method.invoke(api);
            return answer instanceof Boolean ? (Boolean) answer : null;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return null;
        }
    }

    /** Test seam: forces the shader answer; {@code null} restores the reflective host call. */
    static void installShaderPackInUseForTest(@Nullable Boolean value) {
        shaderPackInUseForTest = value;
    }
}
