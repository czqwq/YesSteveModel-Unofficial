package com.fox.ysmu.model.resource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.google.gson.GsonBuilder;
import rip.ysm.security.YsmCrypt;

/** Local diagnostic export through the production reader; never modifies the source model. */
public final class ModelInspect {
    public static void main(String[] args) throws Exception {
        Path source = Path.of(args[0]);
        Path output = Path.of(args[1]);
        Files.createDirectories(output);
        try (var reader = new YSMBinaryDeserializer(YsmCrypt.decryptYsmFile(Files.readAllBytes(source)))) {
            RawYsmModel raw = reader.deserializeKeepOpen();
            ModelData data = RawYsmModelAdapter.toLegacyModelData(raw, "review_dragon");
            for (var entry : data.getAnimation().entrySet())
                Files.write(output.resolve("animation_" + entry.getKey().replaceAll("[^a-zA-Z0-9._-]", "_") + ".json"), entry.getValue());
            Files.write(output.resolve("main.json"), data.getModel().get("main"));
            Files.writeString(output.resolve("properties.json"), new GsonBuilder().setPrettyPrinting().create().toJson(raw.properties), StandardCharsets.UTF_8);
            System.out.println("MODEL_INSPECT format=" + raw.formatVersion + " origin=" + raw.properties.originVer
                + " animationSets=" + data.getAnimation().keySet() + " output=" + output.toAbsolutePath());
        }
    }
}
