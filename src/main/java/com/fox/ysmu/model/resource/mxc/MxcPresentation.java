package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawImage;

/** ClientAssetRepository.java:207-242,523-555,842-882. Resolve a selector before acquiring its one chunk. */
public final class MxcPresentation {

    public enum Kind {
        MODEL_ICON,
        GUI_FOREGROUND,
        GUI_BACKGROUND,
        AUTHOR_AVATAR
    }

    private record Image(String name, @Nullable ModelManifestLookup.Image descriptor) {}

    private MxcPresentation() {}

    /** Lookup uses only the verified metadata prefix. An undeclared selector has no chunk. */
    public static @Nullable Chunk find(MxcContainer metadata, Kind kind, int index) throws IOException {
        var image = resolve(metadata, kind, index);
        if (image == null) return null;
        return metadata.chunkInfo(
            image.descriptor() == null ? image.name()
                : MxcContainer.blobName(
                    image.descriptor()
                        .blobId()));
    }

    /** ServerAssetTransfers.java:887-933. The button thumbnail uses its own PREVIEW request. */
    public static boolean declared(MxcContainer metadata, String name) throws IOException {
        return name != null && metadata.has(name) && declarations(metadata).contains(name);
    }

    /** One manifest parse per model in a batch. The returned names retain no container or decoded data. */
    public static Set<String> declarations(MxcContainer metadata) throws IOException {
        return metadata.manifestView()
            .presentationNames(metadata);
    }

    /** Read one prepared image. The 1.7 GUI converts the result via ModelImageConverter.presentationPng. */
    public static RawImage read(MxcContainer prepared, Kind kind, int index) throws IOException {
        var image = resolve(prepared, kind, index);
        if (image == null) throw new IOException("Missing MXC presentation " + kind + " at " + index);
        if (image.descriptor() != null) return MxcModelReader.image(prepared, image.name(), image.descriptor());
        // ModelFileView.java:356-365. Named images carry dimensions in the chunk table.
        var chunk = prepared.chunkInfo(image.name());
        var icon = new RawImage();
        icon.name = image.name();
        icon.data = MxcModelReader.namedImage(prepared, icon.name);
        icon.width = chunk.decoded() >>> 16;
        icon.height = chunk.decoded() & 65535;
        icon.format = YSMFolderDeserializer.detectFormat(icon.data);
        icon.isPng = icon.format == ModelImageConverter.FORMAT_PNG;
        return icon;
    }

    private static @Nullable Image resolve(MxcContainer metadata, Kind kind, int index) throws IOException {
        // ModelAssetSelector.java:57-63 and CatalogCardImages.java:31-34. Only an author is indexed.
        if (index < 0 || kind != Kind.AUTHOR_AVATAR && index != 0)
            throw new IllegalArgumentException("Invalid MXC presentation index");
        var view = metadata.manifestView();
        return switch (kind) {
            case MODEL_ICON -> metadata.has("thumb-icon") ? new Image("thumb-icon", null) : null;
            case GUI_FOREGROUND -> view.foreground == null ? null : new Image("gui_foreground", view.foreground);
            case GUI_BACKGROUND -> view.background == null ? null : new Image("gui_background", view.background);
            case AUTHOR_AVATAR -> {
                if (index >= view.authors.size()) yield null;
                var author = view.authors.get(index);
                yield author.avatar() == null ? null : new Image(author.name(), author.avatar());
            }
        };
    }
}
