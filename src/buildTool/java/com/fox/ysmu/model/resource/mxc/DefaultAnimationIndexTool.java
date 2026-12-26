package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.fox.ysmu.Config;

/** Build-only entry point matching gradle/builtin-index.gradle:43-65. */
public final class DefaultAnimationIndexTool {

    private DefaultAnimationIndexTool() {}

    public static void main(String[] args) throws IOException {
        if (args.length != 1) throw new IllegalArgumentException("Expected output file");
        // processResources consumes this index. The platform DLL is not on the generator's classpath.
        Config.ENABLE_RUST_NATIVE = false;
        var index = DefaultAnimationProfile.materialize();
        var output = Path.of(args[0])
            .toAbsolutePath()
            .normalize();
        Files.createDirectories(output.getParent());
        try (var writer = Files.newBufferedWriter(output, StandardCharsets.UTF_8)) {
            index.writeIndex(writer);
        }
    }
}
