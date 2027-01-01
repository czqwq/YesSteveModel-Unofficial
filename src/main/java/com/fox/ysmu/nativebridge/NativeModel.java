package com.fox.ysmu.nativebridge;

import java.lang.ref.Cleaner;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.ModelOriginVersion;
import com.fox.ysmu.model.resource.SupportedAudioProbe;
import com.fox.ysmu.model.resource.SyncPlayerUpdates;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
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
    /**
     * Timing of the most recent {@link #decode} on the current thread. The binary deserializer reads it immediately
     * after the call, on the same thread; a thread-local keeps concurrent reload workers from overwriting each other.
     */
    private static final ThreadLocal<DecodeProfile> LAST_DECODE = new ThreadLocal<>();

    private record Member(Field field, Type type) {}

    private record Shape(Constructor<?> constructor, Member[] members) {}

    private static final ClassValue<Shape> SHAPES = new ClassValue<>() {

        @Override
        protected Shape computeValue(Class<?> type) {
            try {
                Field[] fields = type.getFields();
                Member[] members = new Member[fields.length];
                for (int i = 0; i < fields.length; i++) members[i] = new Member(fields[i], fields[i].getGenericType());
                return new Shape(type.getConstructor(), members);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Invalid native model projection class", failure);
            }
        }
    };
    private final long handle;
    private final boolean bulkTransfer;
    @SuppressWarnings("unused")
    private final Cleaner.Cleanable cleanup;

    private NativeModel(long handle) {
        this.handle = handle;
        this.cleanup = CLEANER.register(this, new Release(handle));
        // Additive ABI-3 query: old libraries project the absent path as null. Existing modes and
        // signatures are unchanged, so other platforms retain their native decoder and renderer.
        this.bulkTransfer = Boolean.TRUE.equals(valueNative(handle, "/__ysmu_bulk_transfer__", 9));
    }

    /** null means native module unavailable; malformed content throws and must never silently retry. */
    public static RawYsmModel decode(byte[] bytes, int syncFormat) {
        // The decode/project/validate phases are only consumed by the deserializer's opt-in detail profile. With the
        // switch off this method takes no clock reads and allocates no thread-local profile; callers still get the
        // plain decode, and the deserializer's lightweight summary keeps its own totals.
        boolean detailed = YSMBinaryDeserializer.detailedProfileEnabled();
        long started = detailed ? System.nanoTime() : 0L;
        if (!NativeLoader.moduleUsable(MODULE)) {
            if (detailed) {
                LAST_DECODE.set(new DecodeProfile(System.nanoTime() - started, -1L, -1L, -1L, -1L, -1L, "unavailable"));
            }
            return null;
        }
        long decodeNanos = -1L;
        long projectNanos = -1L;
        long validateNanos = -1L;
        String stage = "decode";
        NativeModel owner = null;
        try {
            long decodeStart = detailed ? System.nanoTime() : 0L;
            long handle;
            int flags = syncFormat == 0 ? 0 : SyncPlayerUpdates.flags(bytes);
            try {
                byte[] payload = flags == 0 ? bytes
                    : Arrays.copyOfRange(bytes, SyncPlayerUpdates.payloadOffset(bytes, flags), bytes.length);
                handle = decodeNative(payload, syncFormat);
            } catch (IllegalArgumentException malformed) {
                if (detailed) {
                    decodeNanos = System.nanoTime() - decodeStart;
                }
                throw malformed;
            } catch (LinkageError unavailable) {
                if (detailed) {
                    decodeNanos = System.nanoTime() - decodeStart;
                }
                NativeLoader.onModuleFailure(MODULE, unavailable);
                if (detailed) {
                    LAST_DECODE.set(
                        new DecodeProfile(System.nanoTime() - started, decodeNanos, -1L, -1L, -1L, -1L, "linkage"));
                }
                return null;
            }
            if (detailed) {
                decodeNanos = System.nanoTime() - decodeStart;
            }
            if (handle == 0) throw new IllegalStateException("Native model decoder returned no owner");

            stage = "project";
            // NativeObject.adopt:49-62 returns ownership even when Java adoption fails (including OOM).
            RawYsmModel raw;
            long projectStart = detailed ? System.nanoTime() : 0L;
            try {
                try {
                    owner = new NativeModel(handle);
                } catch (RuntimeException | Error failure) {
                    freeNative(handle);
                    throw failure;
                }
                raw = owner.read("", RawYsmModel.class, true);
                raw.nativeOwner = owner;
                // ABI 3 validates info.hash but leaves stableModelId empty on the original historical path.
                // Baked sync payloads already carry their own exact logical identity.
                if (syncFormat == 0) raw.properties.stableModelId = ModelId.fromLegacyHash(raw.properties.sha256)
                    .toString();
                SyncPlayerUpdates.apply(raw, flags, bytes);
                Object index = owner.value("/properties/originIndex", false);
                if (index instanceof Number n
                    && !Boolean.TRUE.equals(owner.value("/properties/exactOriginVersion", false)))
                    raw.properties.originVer = ModelOriginVersion.toModVersion(n.intValue());
            } finally {
                if (detailed) {
                    projectNanos = System.nanoTime() - projectStart;
                }
            }

            stage = "validate";
            long validateStart = detailed ? System.nanoTime() : 0L;
            long imageValidateNanos = -1L;
            long audioValidateNanos = -1L;
            try {
                long imageStart = detailed ? System.nanoTime() : 0L;
                try {
                    validateImages(raw);
                } finally {
                    if (detailed) {
                        imageValidateNanos = System.nanoTime() - imageStart;
                    }
                }
                // Audio admission remains the upstream host codec probe (decoder.cc:775-844). Native retains
                // the encoded bytes; rejected unknown files are omitted, corrupt declared Ogg rejects content.
                long audioStart = detailed ? System.nanoTime() : 0L;
                try {
                    Iterator<Map.Entry<String, RawYsmModel.RawDataFile>> sounds = raw.soundFiles.entrySet()
                        .iterator();
                    while (sounds.hasNext()) {
                        RawYsmModel.RawDataFile sound = sounds.next()
                            .getValue();
                        SupportedAudioProbe.Inspection inspection = SupportedAudioProbe
                            .inspect(ByteBuffer.wrap(sound.data));
                        if (inspection.disposition() == SupportedAudioProbe.Disposition.CORRUPT_SUPPORTED)
                            throw new IllegalArgumentException("Corrupt supported Ogg: " + inspection.diagnostic());
                        if (!inspection.playable()) sounds.remove();
                    }
                } finally {
                    if (detailed) {
                        audioValidateNanos = System.nanoTime() - audioStart;
                    }
                }
            } finally {
                if (detailed) {
                    validateNanos = System.nanoTime() - validateStart;
                }
            }
            if (detailed) {
                LAST_DECODE.set(
                    new DecodeProfile(
                        System.nanoTime() - started,
                        decodeNanos,
                        projectNanos,
                        validateNanos,
                        imageValidateNanos,
                        audioValidateNanos,
                        null));
            }
            return raw;
        } catch (RuntimeException | Error failure) {
            if (owner != null) owner.cleanup.clean();
            if (detailed) {
                LAST_DECODE.set(
                    new DecodeProfile(
                        System.nanoTime() - started,
                        decodeNanos,
                        projectNanos,
                        validateNanos,
                        -1L,
                        -1L,
                        stage));
            }
            throw failure;
        }
    }

    /**
     * Takes and clears the timing of the last native decode on this thread; {@code null} outside a call or while the
     * detailed timing switch is off.
     */
    public static DecodeProfile takeDecodeProfile() {
        DecodeProfile profile = LAST_DECODE.get();
        LAST_DECODE.remove();
        return profile;
    }

    /** Timing-only view of one native decode; {@code -1} marks a phase that did not run. */
    public static final class DecodeProfile {

        public final long totalNanos;
        public final long decodeNanos;
        public final long projectNanos;
        public final long validateNanos;
        public final long imageValidateNanos;
        public final long audioValidateNanos;
        public final String failure;

        private DecodeProfile(long totalNanos, long decodeNanos, long projectNanos, long validateNanos,
            long imageValidateNanos, long audioValidateNanos, String failure) {
            this.totalNanos = totalNanos;
            this.decodeNanos = decodeNanos;
            this.projectNanos = projectNanos;
            this.validateNanos = validateNanos;
            this.imageValidateNanos = imageValidateNanos;
            this.audioValidateNanos = audioValidateNanos;
            this.failure = failure;
        }
    }

    private static void validateImages(RawYsmModel raw) {
        NativeImages.ImageDiagnostics.begin(diagnosticModelName(raw));
        try {
            validateTextures("main", raw.mainEntity.textures);
            for (Map.Entry<String, RawYsmModel.RawSubEntity> entry : raw.vehicles.entrySet())
                validateTextures("vehicle:" + entry.getKey(), entry.getValue().textures);
            for (Map.Entry<String, RawYsmModel.RawSubEntity> entry : raw.projectiles.entrySet())
                validateTextures("projectile:" + entry.getKey(), entry.getValue().textures);
            for (RawYsmModel.RawMetadata.Author author : raw.metadata.authors)
                if (author.avatarImage != null) validateImage("avatar:" + author.name, author.avatarImage, false);
            for (RawYsmModel.RawImage image : raw.metadata.extraAvatars)
                validateImage("extraAvatar:" + image.name, image, false);
            for (RawYsmModel.RawImage image : raw.properties.backgroundImages)
                validateImage("background:" + image.name, image, true);
        } finally {
            NativeImages.ImageDiagnostics.end();
        }
    }

    private static void validateTextures(String prefix, Map<String, RawYsmModel.RawTexture> textures) {
        for (RawYsmModel.RawTexture texture : textures.values()) {
            validateTexture(prefix + ":" + texture.name, texture);
            for (RawYsmModel.RawTexture.SubTexture sub : texture.subTextures) {
                validateTexture(prefix + ":" + texture.name + "#sub" + sub.specularType, sub);
            }
        }
    }

    private static void validateTexture(String label, RawYsmModel.RawTexture texture) {
        NativeImages.ImageDiagnostics
            .beginImage(label, texture.data, texture.imageFormat, texture.width, texture.height);
        try {
            texture.convertedPngData = ModelImageConverter.validateHistoricalImage(
                texture.data,
                texture.width,
                texture.height,
                texture.imageFormat,
                texture.unknownFlag);
        } catch (RuntimeException | Error failure) {
            NativeImages.ImageDiagnostics.noteFailure(failure);
            throw failure;
        } finally {
            NativeImages.ImageDiagnostics.endImage();
        }
    }

    private static void validateTexture(String label, RawYsmModel.RawTexture.SubTexture texture) {
        NativeImages.ImageDiagnostics
            .beginImage(label, texture.data, texture.imageFormat, texture.width, texture.height);
        try {
            texture.convertedPngData = ModelImageConverter.validateHistoricalImage(
                texture.data,
                texture.width,
                texture.height,
                texture.imageFormat,
                texture.unknownFlag);
        } catch (RuntimeException | Error failure) {
            NativeImages.ImageDiagnostics.noteFailure(failure);
            throw failure;
        } finally {
            NativeImages.ImageDiagnostics.endImage();
        }
    }

    private static void validateImage(String label, RawYsmModel.RawImage image, boolean convert) {
        NativeImages.ImageDiagnostics.beginImage(label, image.data, image.format, image.width, image.height);
        try {
            byte[] png = ModelImageConverter.validateHistoricalImage(
                image.data,
                image.width,
                image.height,
                image.format,
                image.unknownFlag,
                convert);
            if (convert) {
                image.convertedPngData = png;
            }
        } catch (RuntimeException | Error failure) {
            NativeImages.ImageDiagnostics.noteFailure(failure);
            throw failure;
        } finally {
            NativeImages.ImageDiagnostics.endImage();
        }
    }

    private static String diagnosticModelName(RawYsmModel raw) {
        String name = raw.properties == null ? null : raw.properties.stableModelId;
        if ((name == null || name.isEmpty()) && raw.metadata != null) {
            name = raw.metadata.name;
        }
        if (name == null || name.isEmpty()) {
            name = raw.modelId;
        }
        if (name == null || name.isEmpty()) {
            name = "-";
        }
        return name.replaceAll("\\s+", "_");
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
        // Upstream native projector.cc:1216-1224 exports payloads in bulk. A temporary binary
        // view avoids a JNI object/call per scalar; the resource owner and lazy views stay native.
        Object source = !metadata && bulkTransfer ? unpack(ByteBuffer.wrap((byte[]) valueNative(handle, path, 6)))
            : value(path, metadata);
        return (T) convert(source, type, path, metadata);
    }

    private static Object unpack(ByteBuffer data) {
        return switch (data.get()) {
            case 0 -> null;
            case 1 -> data.get() != 0;
            case 2 -> data.getLong();
            case 3 -> data.getFloat();
            case 4 -> new String(unpackBytes(data), StandardCharsets.UTF_8);
            case 5 -> unpackBytes(data);
            case 6 -> {
                float[] values = new float[data.getInt()];
                for (int i = 0; i < values.length; i++) values[i] = data.getFloat();
                yield values;
            }
            case 7 -> {
                int size = data.getInt();
                List<Object> values = new ArrayList<>(size);
                for (int i = 0; i < size; i++) values.add(unpack(data));
                yield values;
            }
            case 8 -> {
                int size = data.getInt();
                Map<String, Object> values = new LinkedHashMap<>();
                for (int i = 0; i < size; i++) {
                    String key = new String(unpackBytes(data), StandardCharsets.UTF_8);
                    values.put(key, unpack(data));
                }
                yield values;
            }
            default -> throw new IllegalStateException("Invalid native resource transfer");
        };
    }

    private static byte[] unpackBytes(ByteBuffer data) {
        byte[] bytes = new byte[data.getInt()];
        data.get(bytes);
        return bytes;
    }

    private Object convert(Object source, Type type, String path, boolean metadata) {
        if (source == null) return null;
        if (type instanceof ParameterizedType p) {
            Type[] args = p.getActualTypeArguments();
            if (p.getRawType() == List.class) {
                List<Object> result = new ArrayList<>();
                List<?> input = (List<?>) source;
                for (int i = 0; i < input.size(); i++) result
                    .add(convert(input.get(i), args[0], metadata ? child(path, String.valueOf(i)) : "", metadata));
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
                            metadata ? child(
                                path,
                                entry.getKey()
                                    .toString())
                                : "",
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
                convert(
                    values.get(i),
                    klass.getComponentType(),
                    metadata ? child(path, String.valueOf(i)) : "",
                    metadata));
            return array;
        }
        try {
            if (klass == RawYsmModel.RawEntry.class) {
                Map<?, ?> entry = (Map<?, ?>) source;
                return new RawYsmModel.RawEntry((String) entry.get("name"), (String) entry.get("value"));
            }
            Shape shape = SHAPES.get(klass);
            Object output = shape.constructor()
                .newInstance();
            Map<?, ?> fields = (Map<?, ?>) source;
            for (Member member : shape.members()) {
                Field field = member.field();
                if (!fields.containsKey(field.getName())) continue;
                Object converted = convert(
                    fields.get(field.getName()),
                    member.type(),
                    metadata ? child(path, field.getName()) : "",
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

        /** Same sync resource bytes as YSMBinarySerializer, without projecting the resource graph. */
        public byte[] syncBytes(boolean animation) {
            if (!owner.bulkTransfer) return null;
            return (byte[]) owner.valueNative(owner.handle, path, animation ? 8 : 7);
        }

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
