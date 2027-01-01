package review.extension;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import com.fox.ysmu.CommonProxy;
import com.fox.ysmu.Config;
import com.fox.ysmu.api.annotation.YsmEntityComponent;
import com.fox.ysmu.api.annotation.YsmEventHandler;
import com.fox.ysmu.api.internal.CompatibilityQualification;
import com.fox.ysmu.api.internal.event.ExtensionEventHandlerLoader;
import com.fox.ysmu.api.molang.DeclarationSchema;
import com.fox.ysmu.expression.host.HostAvailability;
import com.fox.ysmu.expression.host.LinkedDeclaration;
import com.fox.ysmu.expression.host.MolangExtensionLoader;
import com.fox.ysmu.expression.host.MolangExtensions;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonParser;

import cpw.mods.fml.common.DummyModContainer;
import cpw.mods.fml.common.ModContainer;
import cpw.mods.fml.common.ModMetadata;
import cpw.mods.fml.common.discovery.ASMDataTable;
import cpw.mods.fml.common.discovery.ContainerType;
import cpw.mods.fml.common.discovery.ModCandidate;
import cpw.mods.fml.common.eventhandler.EventBus;

/** Run the generated checker in a separate extension loader, with deterministic FML environment answers. */
public final class CompatibilityProbe {
    private static final String OWNER = "review.extension.OptionalHooks";
    private static final String HANDLER = OWNER + "$Listener";
    private static final String PROVIDER = "review.extension.LegacyProvider";
    private static final String MOD = "com.fox.ysmu.ysmu";
    private static final String API = "com.fox.ysmu.api.EntityModelApi";
    private static final String LOADER = "cpw.mods.fml.common.Loader";
    private static final String SIDE = "cpw.mods.fml.common.FMLCommonHandler";
    private static final String LAUNCH = "net.minecraft.launchwrapper.Launch";
    private static int checks;

    private CompatibilityProbe() {}

    public static void main(String[] args) throws Exception {
        var compiled = Path.of(CompatibilityProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var platform = Path.of(args[0]);
        verifyManifest(compiled);
        verifyDiscovery(compiled);
        verifyMultiRelease(compiled);
        verifyDedicatedServer(compiled, platform);
        verifyJavaFallback(compiled, platform);
        try (var loader = new ExtensionLoader(compiled, platform)) {
            require(loader.status("checkFeature").startsWith("COMPATIBLE"), "generated overloaded feature check");
            require(loader.status("checkIntegratedServer").startsWith("COMPATIBLE"),
                "integrated server check remains applicable on a physical client");
            require(CompatibilityQualification.check(OWNER + "$WholeClass", loader).compatible(),
                "class-level compatibility check");
            var result = CompatibilityQualification.check(HANDLER, loader);
            require(result.status().equals("COMPATIBLE_WITH_WARNINGS") && !result.coverageComplete()
                && result.issues().stream().anyMatch(issue -> issue.contains("DYNAMIC_DISPATCH_UNKNOWN")),
                "owned virtual calls produce coverage warnings");
            require(result.compatible() && !loader.requested.contains(HANDLER),
                "checking never loads the handler class");
            loader.set(SIDE, "side", "SERVER");
            require(CompatibilityQualification.check(HANDLER, loader).status().equals("NOT_APPLICABLE"),
                "physical server skips client handler");
            loader.set(SIDE, "side", "CLIENT");
            loader.set(LOADER, "loaded", false);
            require(loader.status("checkFeature").equals("YSM_NOT_LOADED"), "loader reports missing mod");
            loader.set(LOADER, "loaded", true);
            loader.set(MOD, "available", false);
            require(loader.status("checkFeature").equals("YSM_UNAVAILABLE"), "unavailable host");
            loader.set(MOD, "available", true);
            loader.production();
            require(loader.status("checkFeature").equals("CHECK_FAILED"), "production rejects unmapped probe");
        }
        try (var loader = new ExtensionLoader(compiled, platform)) {
            loader.mismatchedApi = true;
            require(loader.status("checkFeature").equals("INCOMPATIBLE"), "changed API method descriptor rejected");
        }
        try (var loader = new ExtensionLoader(compiled, platform)) {
            loader.hidden.add(LOADER);
            loader.hidden.add(MOD);
            require(loader.status("checkFeature").equals("YSM_NOT_LOADED"), "checker works without Forge or YSMU");
        }
        try (var loader = new ExtensionLoader(compiled, platform)) {
            loader.missingManifest = true;
            require(loader.status("checkFeature").equals("CHECK_FAILED"), "missing manifest fails closed");
        }
        verifyRegistration(compiled, platform);
        System.out.println("EXTENSION_COMPATIBILITY_RESULT checks=" + checks + " fail=0");
    }

    private static void verifyManifest(Path compiled) throws Exception {
        Path manifests = compiled.resolve("META-INF/ysm-compat/review/extension");
        var json = Files.readString(manifests.resolve("OptionalHooks.json"), StandardCharsets.UTF_8);
        var root = new JsonParser().parse(json).getAsJsonObject();
        var groups = root.getAsJsonObject("groups");
        require(groups.entrySet().size() == 2 && groups.has("feature") && groups.has("integratedServer"),
            "overloads share one compatibility group");
        var features = groups.getAsJsonObject("feature").toString();
        require(features.contains("hasEntityModel") && features.contains("VEHICLE"),
            "lambda body and field reference captured");
        require(!features.contains("OWNED_CODE_UNAVAILABLE") && features.contains("__TypeProbe_"),
            "Minecraft descriptor probe emitted");
        String canary = root.get("canaryProbe").getAsString();
        require(!canary.isEmpty() && Files.isRegularFile(compiled.resolve(canary.replace('.', '/') + ".class")),
            "1.7.10 reobfuscation probe present");
        require(Files.isRegularFile(manifests.resolve("OptionalHooks$Listener.json"))
            && CompatibilityQualification.checkerName(HANDLER).equals(OWNER + "_ListenerCompatibilityChecker"),
            "nested class binary name and checker name");
        Path fingerprint = compiled.resolve("com/fox/ysmu/compatibility/fingerprint");
        try (var entries = Files.list(fingerprint)) {
            var name = entries.map(path -> path.getFileName().toString()).filter(file -> file.startsWith("Module_"))
                .findFirst().orElseThrow();
            var module = Class.forName("com.fox.ysmu.compatibility.fingerprint." + name.substring(0, name.length() - 6));
            require(module.getField("BODY_HASH").get(null).toString().matches("[0-9a-f]{64}"),
                "module body fingerprint emitted");
        }
    }

    private static ModCandidate file(Path root, String... ids) {
        List<ModContainer> containers = new ArrayList<>();
        for (String id : ids) {
            var metadata = new ModMetadata();
            metadata.modId = id;
            metadata.version = "1.0";
            containers.add(new DummyModContainer(metadata));
        }
        return new ModCandidate(root.toFile(), root.toFile(), ContainerType.DIR) {
            @Override
            public List<ModContainer> getContainedMods() {
                return containers;
            }
        };
    }

    private static void verifyDiscovery(Path compiled) throws Exception {
        var data = new ASMDataTable();
        String marker = YsmEventHandler.class.getName();
        var source = file(compiled, "Legacy-Mod");
        for (String name : List.of(HANDLER, OWNER + "$Broken", HANDLER)) {
            data.addASMData(source, marker, name, name, Map.of());
        }
        data.addASMData(source, marker, "ignored.Method", "notAClass", Map.of());
        data.addASMData(source, Deprecated.class.getName(), "ignored.Other", "ignored.Other", Map.of());
        data.addASMData(file(compiled.resolve("disabled"), "disabled"), marker, "ignored.Off", "ignored.Off", Map.of());
        data.addASMData(null, marker, "ignored.NoOwner", "ignored.NoOwner", Map.of());
        Method discover = ExtensionEventHandlerLoader.class.getDeclaredMethod("discoverHandlerNames", ASMDataTable.class,
            Predicate.class);
        discover.setAccessible(true);
        Predicate<String> active = "Legacy-Mod"::equals;
        require(discover.invoke(null, data, active).equals(List.of(OWNER + "$Broken", HANDLER)),
            "ASM discovery selects active type annotations, deduplicates and sorts");
    }

    private static void verifyMultiRelease(Path compiled) throws Exception {
        String logical = PROVIDER.replace('.', '/') + ".class";
        byte[] current = Files.readAllBytes(compiled.resolve(logical));
        Path file = Files.createTempFile("ysmu-extension", ".jar");
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
        try {
            // A runtime-specific provider is visible only in the Java 17 view.
            try (var jar = new JarOutputStream(Files.newOutputStream(file), manifest)) {
                jar.putNextEntry(new JarEntry(DeclarationSchema.RESOURCE_ROOT + PROVIDER + ".bin"));
                jar.write(1);
                jar.closeEntry();
                jar.putNextEntry(new JarEntry("META-INF/versions/11/" + logical));
                jar.write(current);
                jar.closeEntry();
                jar.putNextEntry(new JarEntry("META-INF/versions/17/" + logical));
                jar.write(current);
                jar.closeEntry();
            }
            try (var isolated = new URLClassLoader(new URL[] { file.toUri().toURL() }, null)) {
                URL origin = isolated.getResource(logical);
                require(origin != null, "class loader selects versioned provider entry");
                String schema = DeclarationSchema.RESOURCE_ROOT + PROVIDER + ".bin";
                URL resource = isolated.getResource(schema);
                String root = resource.toExternalForm().substring(0, resource.toExternalForm().length() - schema.length());
                var sameSource = LinkedDeclaration.class.getDeclaredMethod("sameSource", String.class, String.class, URL.class);
                sameSource.setAccessible(true);
                require((boolean) sameSource.invoke(null, root, logical, origin),
                    "versioned implementation and base declaration share a source");
                require(!(boolean) sameSource.invoke(null, root, logical, isolated.getResource("META-INF/versions/11/" + logical)),
                    "non-selected version rejected even with identical bytes");
                require(!(boolean) sameSource.invoke(null, root, "review/extension/OptionalHooks.class", origin),
                    "different class cannot impersonate the requested path");
                require(!(boolean) sameSource.invoke(null, "jar:file:/other.jar!/", logical, origin),
                    "versioned class from another archive rejected");
                var source = new MolangExtensions.Source(file.toString(), Set.of("Legacy-Mod"), List.of(), isolated, file);
                var read = MolangExtensions.Source.class.getDeclaredMethod("read", String.class, URL.class);
                read.setAccessible(true);
                require(Arrays.equals(current, (byte[]) read.invoke(source, logical, origin)),
                    "origin verification selects the runtime view of the same JAR");
                try {
                    read.invoke(source, logical, compiled.resolve("review/extension/OptionalHooks.class").toUri().toURL());
                    throw new AssertionError("unrelated class bytes accepted");
                } catch (InvocationTargetException rejected) {
                    require(rejected.getCause() instanceof IOException, "different source bytes still rejected");
                }
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void verifyDedicatedServer(Path compiled, Path platform) throws Exception {
        try (var loader = new ExtensionLoader(compiled, platform)) {
            loader.set(SIDE, "side", "SERVER");
            loader.hidden.add("com.fox.ysmu.api.rendering.event.RenderModelEvent");
            loader.hidden.add(HANDLER);
            loader.hidden.add(PROVIDER);
            require(CompatibilityQualification.check(HANDLER, loader).status().equals("NOT_APPLICABLE")
                && CompatibilityQualification.check(PROVIDER, loader).status().equals("NOT_APPLICABLE"),
                "dedicated server skips both client-only checker kinds");
            require(loader.hidden.stream().noneMatch(loader.requested::contains),
                "client API and provider classes remain untouched on the dedicated server");
        }
    }

    @SuppressWarnings("unchecked")
    private static void verifyJavaFallback(Path compiled, Path platform) throws Exception {
        CommonProxy previous = ysmu.proxy;
        boolean nativeEnabled = Config.ENABLE_RUST_NATIVE;
        try (var loader = new ExtensionLoader(compiled, platform)) {
            loader.realMod = true;
            Config.ENABLE_RUST_NATIVE = false;
            require(!NativeLoader.isAvailable(), "test uses the actual Java-only path");
            ysmu.proxy = null;
            require(!ysmu.isAvailable(), "no host before FML proxy injection");
            ysmu.proxy = new CommonProxy();
            require(ysmu.isAvailable() && CompatibilityQualification.check(HANDLER, loader).compatible(),
                "Java renderer and generated event checker stay available without JNI");
            ysmu.proxy.loadComplete(null, new ASMDataTable());
            require(MolangExtensionLoader.host() == null, "common proxy has no client expression lifecycle");

            var table = new ASMDataTable();
            String marker = YsmEntityComponent.class.getName();
            var source = file(compiled, "Legacy-Mod", "disabled");
            var facts = Map.<String, Object>of("value", "legacysample", "modId", "Legacy-Mod");
            table.addASMData(source, marker, PROVIDER, PROVIDER, facts);
            table.addASMData(source, marker, PROVIDER, PROVIDER, facts);
            table.addASMData(source, marker, PROVIDER, "bad()V", facts);
            table.addASMData(null, marker, "ignored.NoOwner", "ignored.NoOwner", facts);
            table.addASMData(source, marker, "ignored.Disabled", "ignored.Disabled",
                Map.of("value", "disabled", "modId", "disabled"));
            var discover = MolangExtensionLoader.class.getDeclaredMethod("discover", ASMDataTable.class,
                ClassLoader.class, Predicate.class);
            discover.setAccessible(true);
            Predicate<String> active = "Legacy-Mod"::equals;
            var sources = (List<MolangExtensions.Source>) discover.invoke(null, table, loader, active);
            require(sources.size() == 1 && sources.get(0).declarations().size() == 1
                && sources.get(0).modIds().equals(Set.of("Legacy-Mod", "disabled")),
                "rescan retains source ownership and excludes methods and disabled declarations");
            try (var stream = loader.getResourceAsStream(DeclarationSchema.RESOURCE_ROOT + PROVIDER + ".bin")) {
                var generated = DeclarationSchema.decode(stream);
                try {
                    new DeclarationSchema(generated.owner(), generated.helper(), "Bad-Namespace", generated.modId(),
                        generated.builtin(), generated.manual(), generated.componentSubject(),
                        generated.dependencies(), generated.members());
                    throw new AssertionError("Molang namespace accepted an FML-only spelling");
                } catch (IllegalArgumentException expected) {
                    require(expected.getMessage().contains("identity"), "Molang namespaces remain restricted");
                }
            }
            var missing = MolangExtensions.admit(new HostAvailability(Set.of(), Map.of("someapi", "1.0")), sources);
            require(missing.rejectedMods().equals(List.of("Legacy-Mod")) && !loader.requested.contains(PROVIDER),
                "case-mismatched dependency rejected before loading the provider");
            var ambiguous = new MolangExtensions.Source("ambiguous", Set.of("Legacy-Mod", "sampleext"),
                List.of(new MolangExtensions.DeclarationRef(PROVIDER + "$Implicit", "implicitowner", "")),
                loader, compiled);
            var unclaimed = MolangExtensions.admit(HostAvailability.none(), List.of(ambiguous));
            require(unclaimed.diagnostics().stream().anyMatch(value -> value.contains("ownership is ambiguous"))
                && !loader.requested.contains(PROVIDER + "$Implicit"), "mixed-case owners do not conceal ambiguity");
            var start = MolangExtensionLoader.class.getDeclaredMethod("start", HostAvailability.class, List.class);
            start.setAccessible(true);
            var admitted = (MolangExtensions.Admission) start.invoke(null,
                new HostAvailability(Set.of(), Map.of("SomeAPI", "1.0", "Legacy-Mod", "1.0")), sources);
            require(admitted.diagnostics().isEmpty() && admitted.host() == MolangExtensionLoader.host()
                && admitted.host().declarations().stream().anyMatch(d -> d.verifiedModId().equals("Legacy-Mod")),
                "Java-only automatic provider uses the exact FML owner and dependency " + admitted.diagnostics());
        } finally {
            ysmu.proxy = previous;
            Config.ENABLE_RUST_NATIVE = nativeEnabled;
        }
    }

    private static void verifyRegistration(Path compiled, Path platform) throws Exception {
        var register = ExtensionEventHandlerLoader.class.getDeclaredMethod("registerOne", EventBus.class,
            String.class, ClassLoader.class);
        register.setAccessible(true);
        var bus = new RegistrationBus();
        try (var loader = new ExtensionLoader(compiled, platform)) {
            loader.hidden.add("com.fox.ysmu.api.model.ModelKind");
            register.invoke(null, bus, OWNER + "$Unavailable", loader);
            require(bus.installed.isEmpty() && !loader.requested.contains(OWNER + "$Unavailable"),
                "incompatible handler never loaded");
            register.invoke(null, bus, "review.extension.MissingChecker", loader);
            require(!loader.requested.contains("review.extension.MissingChecker"),
                "missing checker prevents handler loading");
            register.invoke(null, bus, OWNER + "$Broken", loader);
            require(bus.installed.isEmpty(), "throwing constructor isolated");
            bus.fail = true;
            register.invoke(null, bus, HANDLER, loader);
            require(bus.installed.isEmpty() && bus.rolledBack != null && bus.rolledBack == bus.attempted,
                "registration failure unregisters the exact handler");
            bus.failRollback = true;
            register.invoke(null, bus, HANDLER, loader);
            require(bus.registrationFailure.getSuppressed().length == 1
                && bus.registrationFailure.getSuppressed()[0] == bus.rollbackFailure,
                "rollback failure retained with the original exception");
            bus.fail = false;
            register.invoke(null, bus, HANDLER, loader);
            require(bus.installed.size() == 1 && bus.installed.get(0).getClass().getName().equals(HANDLER),
                "healthy handler registers after earlier failures");
        }
    }

    private static void require(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }

    /** Test-only seam for the live bus, whose real register() requires an active FML mod container. */
    private static final class RegistrationBus extends EventBus {
        final List<Object> installed = new ArrayList<>();
        boolean fail;
        boolean failRollback;
        RuntimeException registrationFailure;
        LinkageError rollbackFailure;
        Object attempted;
        Object rolledBack;

        @Override
        public void register(Object handler) {
            attempted = handler;
            installed.add(handler);
            if (fail) {
                registrationFailure = new IllegalStateException("intentional registration failure");
                throw registrationFailure;
            }
        }

        @Override
        public void unregister(Object handler) {
            rolledBack = handler;
            installed.remove(handler);
            if (failRollback) {
                rollbackFailure = new LinkageError("intentional rollback failure");
                throw rollbackFailure;
            }
        }
    }

    private static final class ExtensionLoader extends URLClassLoader {
        final Set<String> hidden = new HashSet<>();
        final Set<String> requested = new HashSet<>();
        boolean realMod;
        boolean mismatchedApi;
        boolean missingManifest;

        ExtensionLoader(Path compiled, Path platform) throws Exception {
            super(new URL[] { compiled.toUri().toURL(), platform.toUri().toURL() },
                CompatibilityProbe.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            requested.add(name);
            if (hidden.contains(name)) throw new ClassNotFoundException(name);
            // The real FML path exposes both the provider and generated binding to the host loader.
            // An isolated child definition would correctly fail LinkedDeclaration's exact identity check.
            // The generated checker uses its own defining loader for FML side and environment queries.
            // Keep it with the simulated platform, even when the real host owns the binding classes.
            if (name.startsWith(OWNER) || (!realMod && name.startsWith(PROVIDER))
                || name.startsWith(CompatibilityQualification.checkerName(PROVIDER))
                || name.startsWith(CompatibilityQualification.checkerName(PROVIDER + "$Implicit"))
                || name.startsWith("review.extension.__ysmcompat.")
                || (!realMod && name.equals(MOD)) || name.equals(LOADER) || name.equals(SIDE) || name.equals(LAUNCH)
                || mismatchedApi && name.equals(API)) {
                Class<?> value = findLoadedClass(name);
                if (value == null) value = findClass(name);
                if (resolve) resolveClass(value);
                return value;
            }
            return super.loadClass(name, resolve);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            if (missingManifest && name.startsWith("META-INF/ysm-compat/")) return null;
            return super.getResourceAsStream(name);
        }

        String status(String methodName) throws Exception {
            Class<?> checker = loadClass(CompatibilityQualification.checkerName(OWNER));
            Object outcome = checker.getMethod(methodName).invoke(null);
            return outcome.getClass().getMethod("status").invoke(outcome).toString();
        }

        void set(String owner, String field, Object value) throws Exception {
            loadClass(owner).getField(field).set(null, value);
        }

        @SuppressWarnings("unchecked")
        void production() throws Exception {
            var blackboard = (Map<String, Object>) loadClass(LAUNCH).getField("blackboard").get(null);
            blackboard.put("fml.deobfuscatedEnvironment", false);
        }
    }
}
