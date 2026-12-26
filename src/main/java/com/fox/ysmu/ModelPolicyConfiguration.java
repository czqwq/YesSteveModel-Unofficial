package com.fox.ysmu;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

import com.fox.ysmu.model.catalog.RestrictedModelPolicy;

/**
 * ServerConfigSpec.java:47-71,89-109 validates the raw candidate before Forge can correct it.
 * Forge 1.7 Configuration.java:93-121 calls load() from its constructor and renames a file if that
 * call throws. Keep parse failures on the candidate and let the existing file stay in place.
 */
final class ModelPolicyConfiguration extends Configuration {

    private static final String CATEGORY = "ysm_sync";
    private static final String KEY = "RestrictedModelList";
    private static final Pattern LIST = Pattern.compile("^\\s*(?:\\w:)?\"?RestrictedModelList\"?\\s*<\\s*$");
    private RuntimeException failure;

    ModelPolicyConfiguration(File file) {
        super(file);
    }

    @Override
    public void load() {
        try {
            super.load();
        } catch (RuntimeException invalid) {
            failure = invalid;
        }
    }

    Config.ModelAccess validateAccess() throws IOException {
        if (failure != null) throw failure;
        var prop = getCategory(CATEGORY).get(KEY);
        if (prop != null && (!prop.isList() || prop.getType() != Property.Type.STRING))
            throw new IllegalArgumentException(KEY + " must be a string list");
        if (!isChild) {
            var file = getConfigFile().toPath();
            if (!Files.isRegularFile(file) || !Files.isReadable(file)) throw new IOException("Cannot read " + file);
            // Forge 1.7 Configuration.java:958-990,1017-1027 silently loses a list truncated before '>'.
            // Do not turn a declared but incomplete policy into an absent (public) default.
            if (prop == null) {
                try (var in = new BufferedReader(
                    new UnicodeInputStreamReader(Files.newInputStream(file), defaultEncoding))) {
                    for (String line; (line = in.readLine()) != null;) {
                        if (LIST.matcher(line)
                            .matches()) throw new IllegalArgumentException("Unresolved " + KEY + " list in " + file);
                    }
                }
            }
        }
        var policy = RestrictedModelPolicy.parse(prop == null ? List.of() : Arrays.asList(prop.getStringList()));
        get(
            CATEGORY,
            KEY,
            new String[0],
            "User models requiring a grant. Case-sensitive path:<glob> or id:<glob>, e.g. path:local:private/* or id:Author/*. The legacy auth folder also requires grants. Apply changes with /ysm model reload.");
        var gate = getCategory(CATEGORY).get("RestrictedAuth");
        return new Config.ModelAccess(policy, gate != null && gate.getBoolean(false));
    }
}
