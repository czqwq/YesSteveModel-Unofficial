package com.fox.ysmu.model.resource;

import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import cpw.mods.fml.common.versioning.DefaultArtifactVersion;

/**
 * Upstream format/schema/model/ModelOriginVersion.java:10-57, with the host's existing Maven version comparator
 * (FML's DefaultArtifactVersion/ComparableVersion) instead of a second bundled copy of Maven/fastutil.
 */
public final class ModelOriginVersion {

    public static final String CURRENT_RELEASE = "3.0.0";
    private static final List<String> RELEASES = List.of(
        "0.0.0",
        "1.2.0",
        "2.2.1-snapshot",
        "2.2.1-snapshot-3",
        "2.2.1",
        "2.2.2-snapshot-3",
        "2.2.2-snapshot-11",
        "2.2.2-snapshot-14",
        "2.2.2-snapshot-19",
        "2.2.2",
        "2.2.3-snapshot",
        "2.2.3-snapshot-6",
        "2.2.3-snapshot-8",
        "2.2.3-snapshot-11",
        "2.2.3-snapshot-28",
        "2.3.0",
        "2.4.2-snapshot-1",
        "2.4.2-snapshot-5",
        "2.4.2-snapshot-21",
        "2.4.2-snapshot-32",
        "2.4.2-snapshot-35",
        "2.4.2-snapshot-37",
        "2.4.2-snapshot-39",
        "2.4.2-snapshot-40",
        "2.4.2-snapshot-41",
        "2.4.2-snapshot-45",
        "2.5.0",
        "2.5.2-snapshot-2",
        "2.5.2",
        "2.5.4-snapshot-2",
        "2.5.4-snapshot-3",
        "2.6.0",
        "2.7.0",
        CURRENT_RELEASE);
    private static final List<DefaultArtifactVersion> RELEASE_VERSIONS = RELEASES.stream()
        .map(DefaultArtifactVersion::new)
        .collect(Collectors.toList());

    public static final int LEGACY = 0;
    public static final int CURRENT = RELEASES.size() - 1;
    public static final int FILE_HAND_LOOP = 19;

    private static final Pattern RELEASE_TEXT = Pattern
        .compile("[0-9]+(?:\\.[0-9]+)*(?:-[A-Za-z0-9._-]+)?(?:\\+[A-Za-z0-9._-]+)?");

    private ModelOriginVersion() {}

    /** Upstream ModelOriginVersion.java:40-55: do not round a source major through the historic table. */
    public static boolean usesDivZeroFallback(String version) {
        return hasMajorVersionBelow3(version);
    }

    public static boolean hasMajorVersionBelow3(String version) {
        if (version == null || !numericRelease(version) && !RELEASE_TEXT.matcher(version)
            .matches()) return false;
        int end = 0;
        while (end < version.length() && version.charAt(end) >= '0' && version.charAt(end) <= '9') end++;
        int significant = 0;
        while (significant < end && version.charAt(significant) == '0') significant++;
        return significant == end || end - significant == 1 && version.charAt(significant) < '3';
    }

    // ModelOriginVersion.java:32-33,40-55. The 1.7 shared renderer evaluates these options per
    // draw. Match just the numeric part without allocating a matcher. Qualifiers use the full rule.
    private static boolean numericRelease(String version) {
        boolean digit = false;
        for (int i = 0; i < version.length(); i++) {
            char c = version.charAt(i);
            if (c >= '0' && c <= '9') digit = true;
            else if (digit && c == '.') digit = false;
            else return false;
        }
        return digit;
    }

    public static boolean usesFileHandLoop(int originVer, boolean copiedFromDefault) {
        return originVer >= FILE_HAND_LOOP || copiedFromDefault;
    }

    public static String toModVersion(int originVer) {
        if (originVer < 0) throw new IllegalArgumentException("Unknown historical format version: " + originVer);
        return originVer >= RELEASES.size() ? CURRENT_RELEASE : RELEASES.get(originVer);
    }

    public static int fromModVersion(String version) {
        if (version.isBlank()) return CURRENT;
        int exact = RELEASES.indexOf(version);
        if (exact >= 0) return exact;
        int index = Collections.binarySearch(RELEASE_VERSIONS, new DefaultArtifactVersion(version.split("\\+", 2)[0]));
        return index >= 0 ? index : Math.max(LEGACY, -index - 2);
    }
}
