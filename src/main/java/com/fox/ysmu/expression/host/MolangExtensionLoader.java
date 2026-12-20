package com.fox.ysmu.expression.host;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Predicate;

import com.fox.ysmu.api.annotation.YsmEntityComponent;
import com.fox.ysmu.api.internal.CompatibilityQualification;
import com.fox.ysmu.api.internal.ExtensionScan;
import com.fox.ysmu.api.internal.MolangDeclarationBootstrap;
import com.fox.ysmu.api.molang.DeclarationSchema;
import com.fox.ysmu.expression.host.MolangExtensions.DeclarationRef;
import com.fox.ysmu.expression.host.MolangExtensions.Source;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.discovery.ASMDataTable;

/** MolangExtensionLoader.java:31-89. FML 1.7 supplies scan facts through the pre-initialization ASM table. */
public final class MolangExtensionLoader {

    private static volatile ExpressionHost host;

    private MolangExtensionLoader() {}

    public static ExpressionHost host() {
        return host;
    }

    public static void start(ASMDataTable scan) {
        // Loader.java:490-495,617-620,728-730,770-772. The indexed table still contains disabled mods.
        var versions = new LinkedHashMap<String, String>();
        for (var mod : Loader.instance()
            .getActiveModList()) {
            String id = mod.getModId();
            if (id == null || id.isBlank()) continue;
            String version = mod.getVersion();
            versions.put(id, version == null ? "" : version);
        }
        start(
            HostAvailability.detect(versions::containsKey, versions),
            discover(scan, MolangExtensionLoader.class.getClassLoader(), versions::containsKey));
    }

    static MolangExtensions.Admission start(HostAvailability availability, List<Source> sources) {
        return start(availability, sources, new MolangExtensions.Qualification() {

            @Override
            public boolean dependency(String modId, String range) {
                var version = availability.versions()
                    .get(modId);
                return version != null
                    && (range.isEmpty() || !version.isEmpty() && MolangExtensions.versionMatches(version, range));
            }

            @Override
            public boolean checker(Source source, DeclarationSchema schema) {
                if (schema.manual()) return true;
                try {
                    var result = CompatibilityQualification.check(schema.owner(), source.loader());
                    result.issues()
                        .forEach(issue -> ysmu.LOG.warn("Molang checker: {}", issue));
                    return result.compatible();
                } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                    throw new IllegalArgumentException("Cannot qualify generated checker", failure);
                }
            }
        });
    }

    static MolangExtensions.Admission start(HostAvailability availability, List<Source> sources,
        MolangExtensions.Qualification qualification) {
        var admission = MolangDeclarationBootstrap.freeze(availability, sources, qualification);
        admission.diagnostics()
            .forEach(message -> ysmu.LOG.error("Molang extension admission: {}", message));
        host = admission.host();
        return admission;
    }

    static List<Source> discover(ASMDataTable scan, ClassLoader loader, Predicate<String> active) {
        var result = new ArrayList<Source>();
        for (var file : ExtensionScan.files(scan, YsmEntityComponent.class.getName(), active)) {
            var refs = new ArrayList<DeclarationRef>();
            for (var fact : file.types()) {
                var values = fact.getAnnotationInfo();
                if (values == null || !(values.get("value") instanceof String namespace)) {
                    ysmu.LOG.error("Missing Molang declaration metadata for {}", fact.getClassName());
                    continue;
                }
                String mod = String.valueOf(values.getOrDefault("modId", ""));
                if (!mod.isEmpty() && file.owners()
                    .contains(mod) && !active.test(mod)) continue;
                refs.add(new DeclarationRef(fact.getClassName(), namespace, mod));
            }
            if (!refs.isEmpty()) {
                var unique = refs.stream()
                    .distinct()
                    .sorted(Comparator.comparing(DeclarationRef::className))
                    .toList();
                result.add(
                    new Source(
                        file.path()
                            .toString(),
                        file.owners(),
                        unique,
                        loader,
                        file.path()));
            }
        }
        return List.copyOf(result);
    }
}
