package com.fox.ysmu.client.gui;

import java.util.ArrayList;
import java.util.List;

import javax.annotation.Nullable;

import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;

import com.fox.ysmu.client.ClientModelMetadataRegistry.Metadata;

import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/** CatalogModelTooltipFormatter.java:30-56,73-129. Keep text components so 1.7.10 translates at display time. */
public final class CatalogModelTooltipFormatter {

    private static final String MODEL = "gui.yes_steve_model.model.";

    private CatalogModelTooltipFormatter() {}

    public static void metadata(List<IChatComponent> lines, @Nullable Metadata info, String locale, boolean detailed,
        String path, @Nullable String identity) {
        if (info != null) {
            String name = info.localizedOr("metadata.name", locale, info.name);
            if (!name.isBlank()) lines.add(colored(new ChatComponentText(name), EnumChatFormatting.GOLD));
            String tips = info.localizedOr("metadata.tips", locale, info.tips);
            if (!tips.isBlank()) {
                for (String line : tips.replace("\r", "")
                    .split("\n")) {
                    lines.add(colored(new ChatComponentText(line), EnumChatFormatting.GRAY));
                }
            }
            if (!info.authors.isEmpty() || !info.license.isBlank()) lines.add(new ChatComponentText(" "));
            if (!info.authors.isEmpty()) {
                var authors = new ArrayList<String>(info.authors.size());
                for (int i = 0; i < info.authors.size(); i++) {
                    var author = info.authors.get(i);
                    // CatalogModelTooltipFormatter.java:43-48 uses the author's unfiltered manifest position.
                    String authorName = info.localizedOr(author.key(i, "name"), locale, author.name);
                    authors.add(
                        author.role.isEmpty() ? authorName
                            : info.localizedOr(author.key(i, "role"), locale, author.role) + ": " + authorName);
                }
                lines.add(detail("authors", String.join("丨", authors)));
            }
            if (!info.license.isBlank()) lines.add(detail("license", info.license));
        }
        if (detailed) {
            lines.add(detail("file", path));
            if (identity != null) lines.add(detail("hash", identity));
        }
    }

    // The legacy channel carries no manifest stats. Count the published main geometry only, without
    // requesting a load or counting unused UV slots (GeoBuilder.java:41-47,123-136).
    public static void stats(List<IChatComponent> lines, @Nullable GeoModel main, int textures) {
        lines.add(new ChatComponentText(" "));
        if (main != null) {
            int[] counts = new int[3];
            count(main.topLevelBones, counts);
            lines.add(
                colored(
                    new ChatComponentTranslation(MODEL + "main_model_info", counts[0], counts[1], counts[2]),
                    EnumChatFormatting.GRAY));
        }
        lines.add(colored(new ChatComponentTranslation(MODEL + "texture_info", textures), EnumChatFormatting.GRAY));
    }

    private static void count(List<GeoBone> bones, int[] counts) {
        for (int b = 0; b < bones.size(); b++) {
            var bone = bones.get(b);
            counts[0]++;
            for (int c = 0; c < bone.childCubes.size(); c++) {
                var cube = bone.childCubes.get(c);
                if (cube == null) continue;
                counts[1]++;
                if (cube.nativeGeometry != 0) {
                    counts[2] += cube.nativeQuadCount;
                } else {
                    for (var quad : cube.quads) {
                        if (quad != null) counts[2]++;
                    }
                }
            }
            count(bone.childBones, counts);
        }
    }

    private static IChatComponent detail(String key, String value) {
        return new ChatComponentTranslation(
            MODEL + key,
            colored(new ChatComponentText(value), EnumChatFormatting.DARK_GRAY));
    }

    private static IChatComponent colored(IChatComponent line, EnumChatFormatting color) {
        line.getChatStyle()
            .setColor(color);
        return line;
    }
}
