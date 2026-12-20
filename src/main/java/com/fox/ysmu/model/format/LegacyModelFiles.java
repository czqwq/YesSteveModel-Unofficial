package com.fox.ysmu.model.format;

import static com.fox.ysmu.model.ServerModelManager.ARM_ANIMATION_FILE_NAME;
import static com.fox.ysmu.model.ServerModelManager.ARM_MODEL_FILE_NAME;
import static com.fox.ysmu.model.ServerModelManager.EXTRA_ANIMATION_FILE_NAME;
import static com.fox.ysmu.model.ServerModelManager.MAIN_ANIMATION_FILE_NAME;
import static com.fox.ysmu.model.ServerModelManager.MAIN_MODEL_FILE_NAME;
import static com.fox.ysmu.model.ServerModelManager.PACK_ICON_FILE_NAME;
import static com.fox.ysmu.model.ServerModelManager.defaultAnimationFile;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.TreeSet;

import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.resource.LegacyArrow;
import com.fox.ysmu.model.resource.LegacyInfo;
import com.fox.ysmu.model.resource.ModelHashCanonicalizer;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;

/**
 * LegacyManifestBuilder.java:25-78. A directory, staged archive and old file-list container have the same
 * raw-source identity. The port's outer readers keep their existing geometry validators and transport types.
 */
final class LegacyModelFiles {

    private LegacyModelFiles() {}

    @FunctionalInterface
    interface Source {

        byte[] read(String member) throws IOException;
    }

    static ModelData assemble(String modelId, Type type, ModelHashCanonicalizer sources, Collection<String> names,
        Source source) throws IOException {
        var model = new LinkedHashMap<String, byte[]>();
        var texture = new LinkedHashMap<String, byte[]>();
        var animation = new LinkedHashMap<String, byte[]>();
        byte[] main = source.read(MAIN_MODEL_FILE_NAME);
        byte[] arm = source.read(ARM_MODEL_FILE_NAME);
        byte[] info = source.read(LegacyInfo.FILE_NAME);
        sources.add("model", MAIN_MODEL_FILE_NAME, main);
        sources.add("model", ARM_MODEL_FILE_NAME, arm);
        if (info != null) sources.add("info", LegacyInfo.FILE_NAME, info);
        model.put("main", LegacyInfo.mergeIntoGeometry(main, LegacyInfo.parse(info)));
        model.put("arm", arm);

        for (String name : new TreeSet<>(names)) {
            if (name.contains("/") || !name.toLowerCase(Locale.ROOT)
                .endsWith(".png") || LegacyArrow.TEXTURE_FILE.equals(name)) continue;
            byte[] image = source.read(name);
            sources.add("texture", name, image);
            // The pack cover remains distinct from the skins in the 1.7 selection UI.
            if (!PACK_ICON_FILE_NAME.equals(name)) texture.put(name, image);
        }

        for (String domain : YSMFolderDeserializer.PLAYER_MAIN_ANIMATION_TYPES) {
            String name = domain + ".animation.json";
            byte[] data = source.read(name);
            if (data != null) {
                sources.add("animation", name, data);
                animation.put(domain, data);
            } else if (MAIN_ANIMATION_FILE_NAME.equals(name) || ARM_ANIMATION_FILE_NAME.equals(name)
                || EXTRA_ANIMATION_FILE_NAME.equals(name)) {
                    // These legacy payloads still expect the three files. Borrowed defaults never enter the identity.
                    animation.put(domain, Files.readAllBytes(defaultAnimationFile(name)));
                }
        }

        byte[] arrow = source.read(LegacyArrow.MODEL_FILE);
        byte[] arrowTexture = source.read(LegacyArrow.TEXTURE_FILE);
        byte[] arrowAnimation = arrow == null ? null : source.read(LegacyArrow.ANIMATION_FILE);
        LegacyArrow.append(model, texture, animation, arrow, arrowTexture, arrowAnimation);
        if (arrow != null) {
            sources.add("model", LegacyArrow.MODEL_FILE, arrow);
            sources.add("texture", LegacyArrow.TEXTURE_FILE, arrowTexture);
            if (arrowAnimation != null) sources.add("animation", LegacyArrow.ANIMATION_FILE, arrowAnimation);
        }
        var declarations = new WheelDeclarations.Values();
        declarations.stableModelId = sources.modelId();
        return new ModelData(modelId, type, model, texture, animation, null, WheelDeclarations.snapshot(declarations));
    }
}
