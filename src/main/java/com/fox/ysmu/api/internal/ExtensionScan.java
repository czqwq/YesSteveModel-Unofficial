package com.fox.ysmu.api.internal;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

import cpw.mods.fml.common.discovery.ASMDataTable;
import cpw.mods.fml.common.discovery.ASMDataTable.ASMData;

/**
 * The 1.20 loaders iterate the active ModList files and type annotations. 1.7 scans before disabling mods,
 * may parse one candidate twice (ModCandidate.java:68-77), and records methods and fields in the same table.
 */
public final class ExtensionScan {

    private ExtensionScan() {}

    public record Source(Path path, Set<String> owners, List<ASMData> types) {}

    public static List<Source> files(ASMDataTable scan, String marker, Predicate<String> active) {
        Map<Path, Set<String>> owners = new LinkedHashMap<>();
        Map<Path, List<ASMData>> types = new LinkedHashMap<>();
        for (var fact : scan.getAll(marker)) {
            // ASMModParser.java:69-84,143-148,181-183 uses the binary class name in both slots for TYPE.
            String name = fact.getClassName();
            if (name == null || name.isBlank()
                || !name.equals(fact.getObjectName())
                || !marker.equals(fact.getAnnotationName())) continue;
            var candidate = fact.getCandidate();
            if (candidate == null || candidate.getModContainer() == null || candidate.getContainedMods() == null)
                continue;
            Path path = candidate.getModContainer()
                .toPath()
                .toAbsolutePath()
                .normalize();
            var ids = owners.computeIfAbsent(path, ignored -> new TreeSet<>());
            for (var mod : candidate.getContainedMods()) {
                String id = mod.getModId();
                if (id != null && !id.isBlank()) ids.add(id);
            }
            types.computeIfAbsent(path, ignored -> new ArrayList<>())
                .add(fact);
        }
        var result = new ArrayList<Source>();
        owners.forEach((path, ids) -> {
            // Keep every physical owner for ambiguity checks, even when only one mod in the jar is enabled.
            if (ids.stream()
                .anyMatch(active)) result.add(new Source(path, Set.copyOf(ids), List.copyOf(types.get(path))));
        });
        return List.copyOf(result);
    }
}
