package com.fox.ysmu.nativebridge;

import java.lang.ref.Cleaner;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.ModelOriginVersion;
import com.fox.ysmu.model.resource.SupportedAudioProbe;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimation;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawGeometry;

/**
 * Shared native decoded resource owner. Upstream NativeLegacyImportResult.java:17-57 owns payload views;
 * AnimationStore.java:139-228 binds one record by name. Java keeps the host metadata and lazy views here,
 * never a second resident raw geometry/keyframe graph. Native absence keeps the existing Java decoder.
 */
public final class NativeModel {

    private static final String MODULE = "model";
    private static final Cleaner CLEANER = Cleaner.create();
    private final long handle;
    @SuppressWarnings("unused")
    private final Cleaner.Cleanable cleanup;

    private NativeModel(long handle) {
        this.handle = handle;
        this.cleanup = CLEANER.register(this, new Release(handle));
    }

    /** null means native module unavailable; malformed content throws and must never silently retry. */
    public static RawYsmModel decode(byte[] bytes, int syncFormat) {
        if (!NativeLoader.moduleUsable(MODULE)) return null;
        long handle;
        try {
            handle = decodeNative(bytes, syncFormat);
        } catch (IllegalArgumentException malformed) {
            throw malformed;
        } catch (LinkageError unavailable) {
            NativeLoader.onModuleFailure(MODULE, unavailable);
            return null;
        }
        if (handle == 0) throw new IllegalStateException("Native model decoder returned no owner");
        NativeModel owner;
        // NativeObject.adopt:49-62 returns ownership even when Java adoption fails (including OOM).
        try {
            owner = new NativeModel(handle);
        } catch (RuntimeException | Error failure) {
            freeNative(handle);
            throw failure;
        }
        try {
            RawYsmModel raw = owner.read("", RawYsmModel.class, true);
            raw.nativeOwner = owner;
            Object index = owner.value("/properties/originIndex", false);
            if (index instanceof Number n) raw.properties.originVer = ModelOriginVersion.toModVersion(n.intValue());
            validateImages(raw);
            // Audio admission remains the upstream host codec probe (decoder.cc:775-844). Native retains
            // the encoded bytes; rejected unknown files are omitted, corrupt declared Ogg rejects content.
            Iterator<Map.Entry<String, RawYsmModel.RawDataFile>> sounds = raw.soundFiles.entrySet()
                .iterator();
            while (sounds.hasNext()) {
                RawYsmModel.RawDataFile sound = sounds.next()
                    .getValue();
                SupportedAudioProbe.Inspection inspection = SupportedAudioProbe.inspect(ByteBuffer.wrap(sound.data));
                if (inspection.disposition() == SupportedAudioProbe.Disposition.CORRUPT_SUPPORTED)
                    throw new IllegalArgumentException("Corrupt supported Ogg: " + inspection.diagnostic());
                if (!inspection.playable()) sounds.remove();
            }
            return raw;
        } catch (RuntimeException | Error failure) {
            owner.cleanup.clean();
            throw failure;
        }
    }

    private static void validateImages(RawYsmModel raw) {
        validateTextures(raw.mainEntity.textures);
        for (RawYsmModel.RawSubEntity sub : raw.vehicles.values()) validateTextures(sub.textures);
        for (RawYsmModel.RawSubEntity sub : raw.projectiles.values()) validateTextures(sub.textures);
        for (RawYsmModel.RawMetadata.Author author : raw.metadata.authors)
            if (author.avatarImage != null) validateImage(author.avatarImage);
        for (RawYsmModel.RawImage image : raw.metadata.extraAvatars) validateImage(image);
        for (RawYsmModel.RawImage image : raw.properties.backgroundImages) validateImage(image);
    }

    private static void validateTextures(Map<String, RawYsmModel.RawTexture> textures) {
        for (RawYsmModel.RawTexture texture : textures.values()) {
            ModelImageConverter.validateHistoricalImage(
                texture.data,
                texture.width,
                texture.height,
                texture.imageFormat,
                texture.unknownFlag);
            for (RawYsmModel.RawTexture.SubTexture sub : texture.subTextures) ModelImageConverter
                .validateHistoricalImage(sub.data, sub.width, sub.height, sub.imageFormat, sub.unknownFlag);
        }
    }

    private static void validateImage(RawYsmModel.RawImage image) {
        ModelImageConverter
            .validateHistoricalImage(image.data, image.width, image.height, image.format, image.unknownFlag);
    }

    private record Release(long handle) implements Runnable {

        @Override
        public void run() {
            freeNative(handle);
        }
    }

    private Object value(String path, boolean metadata) {
        return valueNative(handle, path, metadata ? 0 : 1);
    }

    @SuppressWarnings("unchecked")
    private <T> T read(String path, Class<T> type, boolean metadata) {
        return (T) convert(value(path, metadata), type, path, metadata);
    }

    private Object convert(Object source, Type type, String path, boolean metadata) {
        if (source == null) return null;
        if (type instanceof ParameterizedType p) {
            Type[] args = p.getActualTypeArguments();
            if (p.getRawType() == List.class) {
                List<Object> result = new ArrayList<>();
                List<?> input = (List<?>) source;
                for (int i = 0; i < input.size(); i++)
                    result.add(convert(input.get(i), args[0], child(path, String.valueOf(i)), metadata));
                return result;
            }
            if (p.getRawType() == Map.class) {
                Map<Object, Object> result = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) source).entrySet()) {
                    Object key = args[0] == Float.class ? Float.valueOf(
                        entry.getKey()
                            .toString())
                        : entry.getKey();
                    result.put(
                        key,
                        convert(
                            entry.getValue(),
                            args[1],
                            child(
                                path,
                                entry.getKey()
                                    .toString()),
                            metadata));
                }
                return result;
            }
        }
        Class<?> klass = (Class<?>) type;
        if (klass == Object.class || klass.isInstance(source) && !(source instanceof Map)) return source;
        if (klass == int.class || klass == Integer.class) return ((Number) source).intValue();
        if (klass == long.class || klass == Long.class) return ((Number) source).longValue();
        if (klass == float.class || klass == Float.class) return ((Number) source).floatValue();
        if (klass == boolean.class || klass == Boolean.class) return source;
        if (klass.isArray()) {
            List<?> values = (List<?>) source;
            Object array = Array.newInstance(klass.getComponentType(), values.size());
            for (int i = 0; i < values.size(); i++) Array.set(
                array,
                i,
                convert(values.get(i), klass.getComponentType(), child(path, String.valueOf(i)), metadata));
            return array;
        }
        try {
            if (klass == RawYsmModel.RawEntry.class) {
                Map<?, ?> entry = (Map<?, ?>) source;
                return new RawYsmModel.RawEntry((String) entry.get("name"), (String) entry.get("value"));
            }
            Object output = klass.getConstructor()
                .newInstance();
            Map<?, ?> fields = (Map<?, ?>) source;
            for (Field field : klass.getFields()) {
                if (!fields.containsKey(field.getName())) continue;
                Object converted = convert(
                    fields.get(field.getName()),
                    field.getGenericType(),
                    child(path, field.getName()),
                    metadata);
                if (converted != null) field.set(output, converted);
            }
            if (metadata && output instanceof RawGeometry geometry) {
                geometry.nativeResource = new Resource(this, path);
                geometry.bones = lazyList(child(path, "bones"), RawYsmModel.RawBone.class);
            }
            if (metadata && output instanceof RawAnimationFile file) {
                file.nativeResource = new Resource(this, path);
                file.animations = lazyAnimations(child(path, "animations"));
            }
            return output;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Invalid native model projection at " + path, failure);
        }
    }

    private <T> List<T> lazyList(String path, Class<T> type) {
        Number size = (Number) valueNative(handle, path, 3);
        return new AbstractList<>() {

            @Override
            public int size() {
                return size.intValue();
            }

            @Override
            public T get(int index) {
                if (index < 0 || index >= size()) throw new IndexOutOfBoundsException(index);
                return read(child(path, String.valueOf(index)), type, false);
            }
        };
    }

    @SuppressWarnings("unchecked")
    private Map<String, RawAnimation> lazyAnimations(String path) {
        List<String> keys = (List<String>) valueNative(handle, path, 2);
        Set<String> names = Collections.unmodifiableSet(new LinkedHashSet<>(keys));
        return new AbstractMap<>() {

            @Override
            public Set<String> keySet() {
                return names;
            }

            @Override
            public int size() {
                return names.size();
            }

            @Override
            public boolean containsKey(Object name) {
                return names.contains(name);
            }

            @Override
            public RawAnimation get(Object name) {
                return names.contains(name) ? read(child(path, (String) name), RawAnimation.class, false) : null;
            }

            @Override
            public Set<Entry<String, RawAnimation>> entrySet() {
                return new AbstractSet<>() {

                    @Override
                    public int size() {
                        return names.size();
                    }

                    @Override
                    public Iterator<Entry<String, RawAnimation>> iterator() {
                        Iterator<String> iterator = names.iterator();
                        return new Iterator<>() {

                            @Override
                            public boolean hasNext() {
                                return iterator.hasNext();
                            }

                            @Override
                            public Entry<String, RawAnimation> next() {
                                String key = iterator.next();
                                return new SimpleImmutableEntry<>(key, get(key));
                            }
                        };
                    }
                };
            }
        };
    }

    public static String child(String path, String key) {
        return path + "/"
            + key.replace("~", "~0")
                .replace("/", "~1");
    }

    /** Resource views keep their native owner reachable for pending builds and lazy animation binds. */
    public record Resource(NativeModel owner, String path) {

        @SuppressWarnings("unchecked")
        public Map<String, String> animationScanTexts() {
            return (Map<String, String>) owner.valueNative(owner.handle, path, 5);
        }

        public int faceCount() {
            return ((Number) owner.valueNative(owner.handle, path, 4)).intValue();
        }

        public long bake(boolean includeModelInfo) {
            return NativeGeometry.adopt(owner.bakeNative(owner.handle, path, includeModelInfo ? 1 : 0));
        }
    }

    private static native long decodeNative(byte[] bytes, int syncFormat);

    // NativeObject.java:11-15 requires retaining the owner through each synchronous JNI borrow.
    // The instance receiver is a JNI local reference, including on the Java 8 target.
    private native Object valueNative(long handle, String path, int mode);

    private native long bakeNative(long handle, String path, int includeModelInfo);

    private static native void freeNative(long handle);
}
