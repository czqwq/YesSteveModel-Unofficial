package com.fox.ysmu.client.model;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.CatalogRoot;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.geo.raw.pojo.Converter;
import software.bernie.geckolib3.geo.raw.pojo.PolyMesh;
import software.bernie.geckolib3.geo.raw.pojo.RawGeoModel;
import software.bernie.geckolib3.geo.raw.tree.RawGeometryTree;
import software.bernie.geckolib3.geo.render.GeoBuilder;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/** GlobalCacheCheck invokes checkGlobal in its isolated child process after opening the actual JNI index. */
public final class GlobalBakeCheck {

    private static final String ID = "global-bake-test:container";
    private static final String FILE = "projectile_#minecraft:arrow";
    private static final String DOCUMENT = """
        {"format_version":"1.12.0","minecraft:geometry":[{
            "description":{"identifier":"geometry.fox","texture_width":64,"texture_height":32,
                "ysm_origin_version":7,"ysm_origin_release":"2.2.0","ysm_individual_extra_player_update":false,
                "ysm_model_id":"owner/fox@2","ysm_all_cutout":true,"ysm_default_texture":"狐狸.png",
                "ysm_extra_info":{"name":"狐","authors":["作者"]}},
            "bones":[{"name":"ysmGlowRoot","mirror":true,"pivot":[1,2,3],"rotation":[15,-30,45],
                      "cubes":[{"origin":[1,2,3],"size":[-4,5,6],"uv":[2,1]}]},
                     {"name":"LeftHandLocator","parent":"ysmGlowRoot"},
                     {"name":"AllHead","parent":"ysmGlowRoot"},
                     {"name":"ViewLocator","parent":"AllHead"}]
        }]}
        """;
    private static int passed;

    private GlobalBakeCheck() {}

    public static void main(String[] args) throws Exception {
        var source = Converter.fromJsonString(DOCUMENT);
        geometry(source);
        inputs(source);
        animations();
        disabled();
        System.out.println("GLOBAL_BAKE_RESULT pass=" + passed + " fail=0");
    }

    private static void disabled() {
        boolean geometry = Config.ENABLE_BAKED_GEOMETRY_CACHE;
        boolean animation = Config.ENABLE_BAKED_ANIMATION_CACHE;
        try {
            Config.ENABLE_BAKED_GEOMETRY_CACHE = false;
            Config.ENABLE_BAKED_ANIMATION_CACHE = false;
            check(BakedGeometryCache.load(ID, FILE, "digest", true) == null, "geometry disabled");
            check(AnimationInputCache.open(ID, FILE, new byte[1]) == null, "animation disabled");
            Config.ENABLE_BAKED_ANIMATION_CACHE = true;
            check(AnimationInputCache.open(null, FILE, new byte[1]) == null, "no local or builtin promotion");
            if (!GlobalCache.enabled())
                check(AnimationInputCache.open(ID, FILE, new byte[1]) == null, "no global index");
        } finally {
            Config.ENABLE_BAKED_GEOMETRY_CACHE = geometry;
            Config.ENABLE_BAKED_ANIMATION_CACHE = animation;
        }
    }

    private static GeoModel bake(RawGeoModel source) throws IOException {
        return new GeoBuilder().constructGeoModel(RawGeometryTree.parseHierarchy(source));
    }

    private static void geometry(RawGeoModel source) throws IOException {
        var mesh = bake(source);
        var row = SharedBakeCache.of(GlobalCache.GEOMETRY, GlobalCache.GEOMETRY_VERSION, ID, FILE,
            BakedGeometryCache.geometryDigest(source));
        mesh.nativeHandle = 73;
        var bone = mesh.topLevelBones.get(0);
        bone.setRenderGlow(2);
        byte[] bytes = row.encode(out -> BakedGeometryCodec.write(out, mesh));
        var copy = row.decode(bytes, BakedGeometryCodec::read);
        check(copy != mesh && copy.nativeHandle == 0 && copy.playerPhysics == null, "detached mesh");
        var root = copy.topLevelBones.get(0);
        check(root.getRenderGlow() == 15 && root.getRotationY() == bone.getRotationY()
            && root.rotationPointX == -1, "baked transform and intrinsic glow");
        check(copy.firstPersonViewLocator.parent == copy.firstPersonHead && copy.firstPersonHead.parent == root,
            "tree and view locator");
        check(copy.leftHandBones.size() == 2 && copy.leftHandBones.get(0) == root
            && copy.leftHandBones.get(1).parent == root, "root-first hand chain");
        var p = copy.properties;
        check(p.getOriginVersion() == 7 && "2.2.0".equals(p.getOriginRelease()) && !p.individualExtraPlayerUpdate()
            && p.getForceCulling() && "狐狸.png".equals(p.getDefaultTexture())
            && "作者".equals(p.getExtraInfo().getAuthors()[0]) && "owner/fox@2".equals(p.getStableModelId()),
            "complete host metadata");
        var cube = root.childCubes.get(0);
        check(cube.hasNegSize && cube.quads.length == 6 && cube.quads[0].direction != null, "negative box faces");
        check(Arrays.equals(bytes, row.encode(out -> BakedGeometryCodec.write(out, copy))), "stable geometry payload");
        invalid(() -> row.decode(Arrays.copyOf(bytes, bytes.length - 1), BakedGeometryCodec::read), "truncated mesh");
        invalid(() -> row.decode(row.encode(out -> {
            SharedBakeCache.writeText(out, "{}", 2);
            out.writeShort(1);
        }), BakedGeometryCodec::read), "orphan bone");
        cube.nativeGeometry = 42;
        invalid(() -> row.encode(out -> BakedGeometryCodec.write(out, copy)), "no skeleton-only snapshot");
    }

    private static void inputs(RawGeoModel model) {
        var geometry = model.getMinecraftGeometry()[0];
        var bone = geometry.getBones()[0];
        var cube = bone.getCubes()[0];
        String old = BakedGeometryCache.geometryDigest(model);
        cube.getSize()[0] += 1;
        String shape = BakedGeometryCache.geometryDigest(model);
        check(!shape.equals(old), "cube shape participates");
        cube.getUv().boxUVCoords[1] += 1;
        String uv = BakedGeometryCache.geometryDigest(model);
        check(!shape.equals(uv), "UV participates");
        PolyMesh negative = new PolyMesh();
        negative.setPositions(new double[] { 1, 2, 3 });
        bone.setYsmNegMesh(negative);
        String mesh = BakedGeometryCache.geometryDigest(model);
        check(!uv.equals(mesh), "negative mesh participates");
        geometry.getProperties().setIndividualExtraPlayerUpdate(null);
        check(!mesh.equals(BakedGeometryCache.geometryDigest(model)), "nullable metadata participates");
    }

    private static Map<String, String> clips() {
        Map<String, String> clips = new LinkedHashMap<>();
        clips.put("z", "{\"timeline\":{\"0\":\"v.foo=1;\"}}");
        clips.put("动作", "{\"note\":\"" + "哈".repeat(30000) + "\"}");
        clips.put("a", "{}");
        return clips;
    }

    private static void animations() throws IOException {
        var row = SharedBakeCache.of(GlobalCache.ANIMATION, GlobalCache.ANIMATION_VERSION, ID, FILE, "digest");
        var clips = clips();
        var bytes = row.encode(out -> AnimationInputCache.write(out, clips));
        var copy = row.decode(bytes, AnimationInputCache::read);
        check(new ArrayList<>(copy.entrySet()).equals(new ArrayList<>(clips.entrySet())), "ordered unbound inputs");
        for (var other : new SharedBakeCache[] {
            SharedBakeCache.of(row.scope(), row.version(), ID, FILE, "other"),
            SharedBakeCache.of(row.scope(), row.version(), ID, "other", "digest"),
            SharedBakeCache.of(row.scope(), row.version(), "other", FILE, "digest"),
            SharedBakeCache.of(row.scope(), "stale", ID, FILE, "digest"),
            SharedBakeCache.of(GlobalCache.GEOMETRY, row.version(), ID, FILE, "digest") }) {
            check(!row.key().equals(other.key()), "different index keys");
            invalid(() -> other.decode(bytes, AnimationInputCache::read), "mismatched animation identity");
        }
        invalid(() -> row.decode(Arrays.copyOf(bytes, bytes.length + 1), AnimationInputCache::read), "trailing bytes");
        invalid(() -> row.decode(new byte[] { (byte) 0xac, (byte) 0xed, 0, 5 }, AnimationInputCache::read),
            "Java stream header");
        invalid(() -> row.decode(row.encode(out -> out.writeInt(Integer.MAX_VALUE)), AnimationInputCache::read),
            "impossible count");
        invalid(() -> row.decode(row.encode(out -> {
            out.writeInt(2);
            for (int i = 0; i < 2; i++) {
                SharedBakeCache.writeText(out, "same", 4);
                SharedBakeCache.writeText(out, "{}", 2);
            }
        }), AnimationInputCache::read), "duplicate names");
    }

    public static void checkGlobal() throws Exception {
        check(GlobalCache.enabled(), "isolated global index open");
        disabled();
        boolean geometry = Config.ENABLE_BAKED_GEOMETRY_CACHE;
        boolean animation = Config.ENABLE_BAKED_ANIMATION_CACHE;
        try {
            Config.ENABLE_BAKED_GEOMETRY_CACHE = true;
            Config.ENABLE_BAKED_ANIMATION_CACHE = true;
            routes();
            var source = Converter.fromJsonString(DOCUMENT);
            String digest = BakedGeometryCache.geometryDigest(source);
            var mesh = bake(source);
            check(BakedGeometryCache.load(ID, FILE, digest, true) == null, "geometry cold");
            BakedGeometryCache.store(ID, FILE, digest, mesh, true);
            mesh.topLevelBones.get(0).setRotationX(9);
            var cached = await(() -> BakedGeometryCache.load(ID, FILE, digest, true));
            check(cached.topLevelBones.get(0).getRotationX() != 9, "publication snapshots mutable geometry");
            check(BakedGeometryCache.load(ID, FILE, "other", true) == null, "new geometry misses");
            byte[] data = "prepared inputs".getBytes(StandardCharsets.UTF_8);
            var input = AnimationInputCache.open(ID, FILE, data);
            check(input != null && input.load() == null, "animation cold");
            var original = clips();
            input.store(original);
            original.clear();
            check(await(input::load).equals(clips()), "SQLite ordered animation input reuse");
            check(AnimationInputCache.open(ID, FILE, new byte[1]).load() == null, "changed animation misses");
            var row = SharedBakeCache.of(GlobalCache.GEOMETRY, GlobalCache.GEOMETRY_VERSION, ID, FILE, digest);
            check(GlobalCache.publishBytes(Role.BAKE, row.scope(), row.key(), row.version(), new byte[] { 1, 2, 3 }),
                "inject invalid payload behind a valid SQLite row");
            check(BakedGeometryCache.load(ID, FILE, digest, true) == null, "invalid row returns cold miss");
            BakedGeometryCache.store(ID, FILE, digest, bake(source), true);
            check(await(() -> BakedGeometryCache.load(ID, FILE, digest, true)).firstPersonHead != null,
                "replace corrupt data on next successful bake");
            System.out.println("GLOBAL_BAKE_SQLITE_RESULT pass=" + passed + " fail=0");
        } finally {
            Config.ENABLE_BAKED_ANIMATION_CACHE = animation;
            Config.ENABLE_BAKED_GEOMETRY_CACHE = geometry;
        }
    }

    @SuppressWarnings("unchecked")
    private static void routes() throws Exception {
        String identity = "o:11:22";
        String name = "global_bake_route_check";
        var id = new ResourceLocation("ysmu", name);
        var main = ModelIdUtil.getMainId(id);
        byte[] clips = "{\"animations\":{\"idle\":{},\"walk\":{\"loop\":true}}}".getBytes(StandardCharsets.UTF_8);
        byte[] controller = "{\"animation_controllers\":{}}".getBytes(StandardCharsets.UTF_8);
        var data = new ModelData(name, Type.FOLDER, Map.of(), Map.of("skin.png", new byte[1]),
            Map.of("main", clips, "__ysm_controller__main", clips, "vehicle_ctrl_cart", clips,
                "projectile_ctrl_arrow", clips, "embedded", controller));
        var route = ClientModelManager.class.getDeclaredMethod("sharedBakeIdentity", ResourceLocation.class, String.class);
        route.setAccessible(true);
        for (var root : new CatalogRoot[] { CatalogRoot.BUILTIN, CatalogRoot.LOCAL, CatalogRoot.GLOBAL }) {
            ClientModelManager.registerAll(data, identity, false, false, new CatalogLocation(root, name));
            Object result = route.invoke(null, id, identity);
            check(root == CatalogRoot.GLOBAL ? identity.equals(result) : result == null, "route " + root);
        }
        ClientModelManager.registerAll(data, identity, false, true, new CatalogLocation(CatalogRoot.LOCAL, name));
        check(identity.equals(route.invoke(null, id, identity)), "remote registration overrides local name");
        ClientModelManager.rememberOpenYsmModelCache(id, "0/fixture", false);
        check(identity.equals(route.invoke(null, id, "l:0/fixture")), "reload uses advertised identity");
        check(route.invoke(null, id, "l:0/obsolete") == null, "stale file cannot use new registration");
        var pendingField = ClientModelManager.class.getDeclaredField("PENDING_ANIMATIONS");
        var preparedField = ClientModelManager.class.getDeclaredField("PREPARED_ANIMATIONS");
        pendingField.setAccessible(true);
        preparedField.setAccessible(true);
        var pending = (Map<ResourceLocation, AnimationPayload>) pendingField.get(null);
        var prepared = (Map<ResourceLocation, PreparedAnimations>) preparedField.get(null);
        var prepare = ClientModelManager.class.getDeclaredMethod("prepareAnimations", ResourceLocation.class,
            AnimationPayload.class);
        prepare.setAccessible(true);
        var payload = AnimationPayload.of(data);
        pending.put(main, payload);
        try {
            prepare.invoke(null, main, payload);
            var ready = prepared.remove(main);
            check(ready != null && ready.payload() == payload && ready.clips("main").size() == 2,
                "worker prepares isolated clip inputs");
            for (String key : new String[] { "__ysm_controller__main", "vehicle_ctrl_cart", "projectile_ctrl_arrow",
                "embedded" }) {
                check(ready.isControllerFile(key) && ready.clips(key) == null, "controller excluded " + key);
            }
            var input = AnimationInputCache.open(identity, "main", clips);
            check(await(input::load).equals(ready.clips("main")), "worker publishes actual clip inputs");
            prepare.invoke(null, main, payload);
            check(prepared.get(main).clips("main").equals(ready.clips("main")), "repeat preparation preserves clips");
        } finally {
            pending.remove(main);
            prepared.remove(main);
        }
    }

    private static <T> T await(Supplier<T> read) throws InterruptedException {
        long start = System.nanoTime();
        do {
            T value = read.get();
            if (value != null) return value;
            Thread.sleep(10);
        } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
        throw new AssertionError("Bake write did not publish");
    }

    private static void invalid(Attempt attempt, String message) {
        try {
            attempt.run();
            throw new AssertionError("Accepted " + message);
        } catch (IOException expected) {
            passed++;
        }
    }

    private interface Attempt {
        void run() throws IOException;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        passed++;
    }
}
