package com.fox.ysmu.model.resource;

import java.awt.image.BufferedImage;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.lang.ref.Cleaner;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import javax.vecmath.Matrix3f;
import javax.vecmath.Matrix4f;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.store.StructuredAnimationBinder;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.keyframe.KeyFrame;
import com.eliotlash.mclib.math.IValue;
import software.bernie.geckolib3.core.ConstantValue;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.nativebridge.NativeFaces;
import com.fox.ysmu.nativebridge.NativeGeometry;
import com.fox.ysmu.nativebridge.NativeGeometryReader;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.nativebridge.NativeModel;
import rip.ysm.security.YsmCrypt;
import software.bernie.geckolib3.geo.material.BakedFace;
import software.bernie.geckolib3.geo.material.MaterialBake;
import software.bernie.geckolib3.geo.material.MaterialFacing;
import software.bernie.geckolib3.geo.material.MaterialPartition;
import software.bernie.geckolib3.geo.raw.pojo.RawGeoModel;
import software.bernie.geckolib3.geo.raw.tree.RawGeometryTree;
import software.bernie.geckolib3.geo.render.GeoBuilder;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoCube;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.geo.render.built.GeoQuad;

/** Differential historical/sync decode, native ownership and material vertex parity. No game/GL needed. */
public final class NativeModelCheck {
    private static long checks;
    private static int models;
    private static int geometries;
    private static final Matrix4f MODEL = new Matrix4f();
    private static final Matrix3f NORMAL = new Matrix3f();
    private static final Matrix4f CLIP = new Matrix4f();
    static { MODEL.setIdentity(); NORMAL.setIdentity(); CLIP.setIdentity(); }

    private static void materialPolicy() {
        require(MaterialPartition.forceCutoutMaterial(true, 0), "initial all_cutout partition");
        require(MaterialPartition.forceCutoutMaterial(true, 17), "pre-18 all_cutout partition");
        require(!MaterialPartition.forceCutoutMaterial(true, 18), "v18 enables sorting");
        require(!MaterialPartition.forceCutoutMaterial(true, null), "unversioned uses current partition");
        require(!MaterialPartition.forceCutoutMaterial(false, 17), "unforced pre-18 allows translucent");
        near(0.75F, MaterialPartition.alpha(false, 0.75F, 0), "opaque preserves model opacity");
        near(0.0F, MaterialPartition.alpha(true, 0.75F, 0), "translucent zero opacity");
        near(0.75F, MaterialPartition.alpha(true, 0.75F, 255), "translucent full opacity");
        near(1.0F / 255, MaterialPartition.alpha(true, 1.0F / 255, 128), "nearest byte rounds up");
        near(0.0F, MaterialPartition.alpha(true, 1.0F / 255, 127), "nearest byte rounds down");
    }

    public static void main(String[] args) throws Exception {
        materialPolicy();
        // Exercise the same architecture selection and same-version byte comparison as a real launch.
        Config.ENABLE_RUST_NATIVE = true;
        String override = System.getProperty("ysmu.check.library");
        if (override != null) {
            Path source = Path.of(override);
            Path scratch = Files.createTempDirectory("native-model-check-").resolve(source.getFileName());
            Files.copy(source, scratch, StandardCopyOption.REPLACE_EXISTING);
            System.load(scratch.toAbsolutePath().toString());
            for (String field : List.of("available", "attempted")) {
                Field f = NativeLoader.class.getDeclaredField(field);
                f.setAccessible(true);
                f.setBoolean(null, true);
            }
        }
        require(NativeLoader.moduleUsable("model"), "Native decoder enabled: " + NativeLoader.status());
        Method version = NativeLoader.class.getDeclaredMethod("nVersion"); version.setAccessible(true);
        require((Integer) version.invoke(null) == NativeLoader.ABI_VERSION, "current Native ABI");
        if (args.length > 0 && (args[0].equals("--legacy-groups") || args[0].equals("--groups"))) {
            faceGroups(args[0].equals("--legacy-groups"));
            System.out.println("NATIVE_GROUP_RESULT checks=" + checks + " fail=0 " + args[0]);
            return;
        }
        if (args.length > 0 && args[0].equals("--projection")) {
            projection();
            System.out.println("NATIVE_PROJECTION_RESULT checks="+checks+" fail=0"); return;
        }
        Method fixture = HistoricalBinaryCheck.class.getDeclaredMethod("fixture", int.class, boolean.class, boolean.class, boolean.class);
        fixture.setAccessible(true);
        if (args.length > 0 && args[0].equals("--lifecycle")) {
            byte[] bytes=(byte[])fixture.invoke(null,32,true,false,false);
            metadataNames(bytes); syncDomains(bytes); folderSync(); lifecycle(bytes); previewBlob();
            System.out.println("NATIVE_LIFECYCLE_RESULT checks="+checks+" fail=0"); return;
        }
        for (int v=1; v<=32; v++) for (boolean export : List.of(false,true)) {
            compareModel((byte[]) fixture.invoke(null,v,export,false,false), "fixture-"+v+"-"+export, false);
        }
        Path root=Path.of("run/client/config/ysmu/custom");
        if (Files.isDirectory(root)) try (Stream<Path> files=Files.walk(root)) {
            for (Path file : files.filter(p->p.toString().endsWith(".ysm")).toList())
                compareModel(YsmCrypt.decryptYsmFile(Files.readAllBytes(file)), file.getFileName().toString(), true);
        }
        byte[] lifecycleFixture=(byte[]) fixture.invoke(null,32,true,false,false);
        metadataNames(lifecycleFixture);
        syncDomains(lifecycleFixture);
        folderSync();
        lifecycle(lifecycleFixture);
        HistoricalBinaryCheck.main(new String[0]);
        System.out.println("NATIVE_MODEL_RESULT checks="+checks+" models="+models+" geometries="+geometries+" fail=0");
    }

    private static void projection() throws Exception {
        Path root=Path.of("run/client/config/ysmu/custom");
        for(String name:List.of("LaPluma2.5.3.ysm","芙宁娜v3.14中文配音.ysm")) {
            byte[] bytes=YsmCrypt.decryptYsmFile(Files.readAllBytes(root.resolve(name)));
            RawYsmModel java=decodeJava(bytes,0);
            long start=System.nanoTime();
            RawYsmModel nativeModel=NativeModel.decode(bytes,0);
            long decoded=System.nanoTime();
            var expected=RawYsmModelAdapter.toLegacyModelData(java,"projection");
            long legacyStart=System.nanoTime();
            var actual=RawYsmModelAdapter.toLegacyModelData(nativeModel,"projection");
            long legacyEnd=System.nanoTime();
            equal(expected.getModel(),actual.getModel(),name+" legacy geometry export");
            equal(expected.getAnimation(),actual.getAnimation(),name+" legacy animation export");
            byte[] javaWire;
            try(var wire=YSMBinarySerializer.serialize(java,32,true)){javaWire=wire.toArray();}
            long syncStart=System.nanoTime();
            try(var wire=YSMBinarySerializer.serialize(nativeModel,32,true)) {
                require(Arrays.equals(javaWire,wire.toArray()),name+" native sync serialization bytes");
            }
            long syncEnd=System.nanoTime();
            System.out.println("NATIVE_PROJECTION_TIME model="+name+" decodeMs="+(decoded-start)/1_000_000
                +" legacyExportMs="+(legacyEnd-legacyStart)/1_000_000+" syncExportMs="+(syncEnd-syncStart)/1_000_000);
        }
    }

    private static void compareModel(byte[] bytes,String label,boolean render) throws Exception {
        RawYsmModel java = decodeJava(bytes,0);
        RawYsmModel nativeModel = NativeModel.decode(bytes,0);
        require(nativeModel != null && nativeModel.nativeOwner != null,label+" Native owner");
        equal(java,nativeModel,label);
        boolean syncWritable = java.projectiles.values().stream().allMatch(s -> s.model != null && !s.textures.isEmpty())
            && java.vehicles.values().stream().allMatch(s -> s.model != null && !s.textures.isEmpty());
        if (syncWritable) try (var wire=YSMBinarySerializer.serialize(java,32,true)) {
            byte[] sync=wire.toArray();
            for (int format = 27; format <= 32; format++) {
                try (var expected = YSMBinarySerializer.serialize(java, format, true);
                    var actual = YSMBinarySerializer.serialize(nativeModel, format, true)) {
                    byte[] expectedBytes = expected.toArray(), actualBytes = actual.toArray();
                    if (!Arrays.equals(expectedBytes, actualBytes)) {
                        Files.write(Path.of("tmp/native-model-migration/export-expected.bin"), expectedBytes);
                        Files.write(Path.of("tmp/native-model-migration/export-actual.bin"), actualBytes);
                        int first = 0;
                        while (first < Math.min(expectedBytes.length, actualBytes.length)
                            && expectedBytes[first] == actualBytes[first]) first++;
                        throw new AssertionError(label+" native sync export format "+format+" first="+first
                            +" expectedLength="+expectedBytes.length+" actualLength="+actualBytes.length);
                    }
                    require(true, label+" native sync export format "+format);
                }
            }
            RawYsmModel nativeSync=NativeModel.decode(sync,32);
            equal(decodeJava(sync,32),nativeSync,label+" sync");
            require(nativeSync.nativeOwner!=null,label+" sync Native owner");
        }
        if (render) {
            animations(java, nativeModel, label);
            geometry(java,nativeModel,java.mainEntity.mainModel,nativeModel.mainEntity.mainModel,label+" main",true);
            geometry(java,nativeModel,java.mainEntity.armModel,nativeModel.mainEntity.armModel,label+" arm",false);
            for (Map.Entry<String, RawYsmModel.RawSubEntity> entry : java.projectiles.entrySet()) {
                RawYsmModel.RawSubEntity nativeSub = nativeModel.projectiles.get(entry.getKey());
                if (nativeSub != null) geometry(java, nativeModel, entry.getValue().model, nativeSub.model,
                    label + " projectile " + entry.getKey(), false);
            }
            for (Map.Entry<String, RawYsmModel.RawSubEntity> entry : java.vehicles.entrySet()) {
                RawYsmModel.RawSubEntity nativeSub = nativeModel.vehicles.get(entry.getKey());
                if (nativeSub != null) geometry(java, nativeModel, entry.getValue().model, nativeSub.model,
                    label + " vehicle " + entry.getKey(), false);
            }
        }
        models++;
        System.out.println("NATIVE_MODEL_PASS "+label);
    }

    private static RawYsmModel decodeJava(byte[] bytes,int sync) throws Exception {
        Config.ENABLE_RUST_NATIVE=false;
        try (var parser=sync==0?new YSMBinaryDeserializer(bytes):new YSMBinaryDeserializer(bytes,sync)) {
            RawYsmModel raw=parser.deserializeKeepOpen();parser.parseYSMFooter(raw);return raw;
        } finally {Config.ENABLE_RUST_NATIVE=true;}
    }

    private static void geometry(RawYsmModel java,RawYsmModel nativeModel,RawYsmModel.RawGeometry source,
        RawYsmModel.RawGeometry resource,String label,boolean info) throws Exception {
        if (source==null) return;
        Method pojo=RawYsmModelAdapter.class.getDeclaredMethod("createGeometryPojo",RawYsmModel.class,RawYsmModel.RawGeometry.class,boolean.class);
        pojo.setAccessible(true);
        RawGeoModel raw=(RawGeoModel)pojo.invoke(null,java,source,info);
        GeoModel expected=new GeoBuilder().constructGeoModel(RawGeometryTree.parseHierarchy(raw));
        long handle=resource.nativeResource.bake(info);
        try {
            require(handle!=0,label+" baked handle");
            require(NativeGeometry.blob(handle)==null,label+" no full materialization blob");
            GeoModel actual;
            try {
                actual=NativeGeometryReader.readSkeleton(handle);
            } catch (IllegalStateException failure) {
                throw new IllegalStateException(label+" native skeleton decode failed",failure);
            }
            List<GeoBone> a=new ArrayList<>(),b=new ArrayList<>();flatten(expected.topLevelBones,a);flatten(actual.topLevelBones,b);
            require(a.size()==b.size(),label+" skeleton size");
            BoneAdapterCheck.nativeGeometry(expected,actual,label);
            BufferedImage image=new BufferedImage(4,4,BufferedImage.TYPE_INT_ARGB);
            for (int y=0;y<4;y++) for(int x=0;x<4;x++) image.setRGB(x,y,((x+y)%3==0?0:(x+y)%3==1?128:255)<<24);
            try (NativeFaces.Pixels pixels=new NativeFaces.Pixels(image)) {
                for (int i=0;i<a.size();i++) {
                    GeoBone left=a.get(i),right=b.get(i);
                    require(Objects.equals(left.name,right.name),label+" bone name");
                    near(left.rotationPointX,right.rotationPointX,label+" pivot x");near(left.rotationPointY,right.rotationPointY,label+" pivot y");near(left.rotationPointZ,right.rotationPointZ,label+" pivot z");
                    near(left.getRotationX(),right.getRotationX(),label+" rotation x");near(left.getRotationY(),right.getRotationY(),label+" rotation y");near(left.getRotationZ(),right.getRotationZ(),label+" rotation z");
                    require(left.childCubes.size()==right.childCubes.size(),label+" cubes");
                    for (int c=0;c<left.childCubes.size();c++) {
                        GeoCube lc=left.childCubes.get(c),rc=right.childCubes.get(c);
                        require(rc.quads.length==0 && rc.nativeGeometry==handle,label+" Native vertices only");
                        NativeFaces.Stream stream=NativeFaces.transform(rc,MODEL,NORMAL,null,null,false,null,false);
                        int q=0;for (GeoQuad quad:lc.quads) if(quad!=null) {
                            for(int v=0;v<4;v++) {near(quad.vertices[v].position.x,stream.get(q,v*3),label+" position x");near(quad.vertices[v].position.y,stream.get(q,v*3+1),label+" position y");near(quad.vertices[v].position.z,stream.get(q,v*3+2),label+" position z");near(quad.vertices[v].textureU,stream.get(q,12+v*2),label+" u");near(quad.vertices[v].textureV,stream.get(q,13+v*2),label+" v");}q++;
                        }
                        require(q==stream.count(),label+" faces");
                        for(boolean posed:List.of(false,true)) for(boolean force:List.of(false,true)) for(boolean mirror:List.of(false,true)) {
                            MODEL.setIdentity(); NORMAL.setIdentity(); CLIP.setIdentity();
                            if(posed) {
                                MODEL.rotY(0.37f); MODEL.m00*=1.3f; MODEL.m11=0.7f; MODEL.m22*=1.6f;
                                MODEL.m03=0.31f; MODEL.m13=-0.22f; MODEL.m23=0.43f;
                                MODEL.getRotationScale(NORMAL); NORMAL.invert(); NORMAL.transpose();
                                CLIP.set(MODEL); CLIP.m32=-0.15f; CLIP.m33=1.7f;
                            }
                            List<BakedFace> baked=MaterialBake.bake(lc.quads,image,force);
                            float[] coefficient=MaterialFacing.coefficient(CLIP);
                            stream=NativeFaces.transform(rc,MODEL,NORMAL,CLIP,coefficient,mirror,pixels,force);
                            q=0;float[] normal=new float[3], vertices=new float[NativeFaces.VERTEX_FLOATS];
                            for(BakedFace face:baked) if(!MaterialFacing.culled(face,coefficient,mirror)) {
                                stream.copyVertices(q,vertices);
                                for(int j=0;j<vertices.length;j++) if(Float.floatToRawIntBits(vertices[j])!=Float.floatToRawIntBits(stream.get(q,j)))
                                    throw new AssertionError(label+" vertex stream mismatch at "+q+"/"+j);
                                MaterialFacing.normal(face,NORMAL,!mirror && MaterialFacing.backFace(face,coefficient),normal);
                                for(int v=0;v<4;v++) for(int axis=0;axis<2;axis++) near(face.uv(v,axis),stream.get(q,12+v*2+axis),label+" material uv");
                                for(int v=0;v<4;v++) for(int axis=0;axis<3;axis++) {
                                    float expectedPosition=MODEL.getElement(axis,0)*face.position(v,0)+MODEL.getElement(axis,1)*face.position(v,1)+MODEL.getElement(axis,2)*face.position(v,2)+MODEL.getElement(axis,3);
                                    near(expectedPosition,stream.get(q,v*3+axis),label+" transformed position");
                                }
                                if(face.partition.translucent) near(MaterialFacing.depth(face,CLIP),stream.get(q,23),label+" depth");
                                for(int axis=0;axis<3;axis++) near(normal[axis],stream.get(q,20+axis),label+" material normal");
                                near(face.partition.translucent?1:0,stream.get(q,24),label+" partition");q++;
                            }
                            require(q==stream.count(),label+" material count");
                        }
                        MODEL.setIdentity(); NORMAL.setIdentity(); CLIP.setIdentity();
                    }
                }
            }
            geometries++;
        } finally {NativeGeometry.release(handle);}
    }

    private static void animations(RawYsmModel java,RawYsmModel nativeModel,String label) throws Exception {
        for(String file:java.mainEntity.animationFiles.keySet()) {
            StructuredAnimationBinder expected=new StructuredAnimationBinder(file,java.mainEntity.animationFiles.get(file),new MolangParser());
            StructuredAnimationBinder actual=new StructuredAnimationBinder(file,nativeModel.mainEntity.animationFiles.get(file),new MolangParser());
            require(expected.names().equals(actual.names()),label+" animation names");
            int sampled=0;
            for(String name:expected.names()) {
                Object left=null,right=null; Exception leftFailure=null,rightFailure=null;
                try {left=expected.bind(name);} catch(Exception failure){leftFailure=failure;}
                try {right=actual.bind(name);} catch(Exception failure){rightFailure=failure;}
                require((leftFailure==null)==(rightFailure==null),label+" animation bind outcome "+name);
                if(leftFailure==null) equal(left,right,label+" compiled animation "+name);
                else require(leftFailure.getClass()==rightFailure.getClass(),label+" animation error type");
                if(++sampled==8)break;
            }
        }
    }

    private static void metadataNames(byte[] bytes) throws Exception {
        RawYsmModel raw=decodeJava(bytes,0);
        RawYsmModel.RawLanguageFile language=new RawYsmModel.RawLanguageFile();
        language.data.put("bones","keep translated bones");
        language.data.put("fileHash","user translation");
        language.data.put("animations","keep translated animations");
        raw.languageFiles.put("bones",language);
        try(var wire=YSMBinarySerializer.serialize(raw,32,true)) {
            byte[] sync=wire.toArray();
            equal(decodeJava(sync,32),NativeModel.decode(sync,32),"metadata resource names");
        }
    }

    private static void syncDomains(byte[] bytes) throws Exception {
        require(YSMFolderDeserializer.getAnimTypeFromKey("swem")==8,"upstream SWEM domain number");
        require(YSMFolderDeserializer.getAnimKeyFromType(8).equals("swem"),"upstream SWEM domain name");
        for(int kind:new int[]{0,5,8,99}) {
            RawYsmModel raw=decodeJava(bytes,0);
            RawYsmModel.RawAnimationFile file=raw.mainEntity.animationFiles.values().iterator().next();
            raw.mainEntity.animationFiles.clear();file.animType=kind;raw.mainEntity.animationFiles.put("domain",file);
            try(var wire=YSMBinarySerializer.serialize(raw,32,true)) {
                byte[] sync=wire.toArray();
                equal(decodeJava(sync,32),NativeModel.decode(sync,32),"sync domain "+kind);
            }
        }
    }

    private static void folderSync() throws Exception {
        Path root=Path.of("run/client/config/ysmu/builtin");
        for(String name:List.of("default","wine_fox/08_sta","wine_fox/15_kluonoa")) {
            Path path=root.resolve(name);
            if(!Files.isDirectory(path)) throw new AssertionError("missing folder sync fixture "+path);
            try(var folder=new YSMFolderDeserializer(path)) {
                RawYsmModel raw=folder.deserialize();
                try(var wire=YSMBinarySerializer.serialize(raw,32,true)) {
                    byte[] sync=wire.toArray();
                    equal(decodeJava(sync,32),NativeModel.decode(sync,32),"folder sync "+name);
                }
            }
            System.out.println("NATIVE_FOLDER_SYNC_PASS "+name);
        }
    }

    /** Run against an explicit old library with --legacy-groups and -PnativeModelLibrary=<path>. */
    private static void faceGroups(boolean legacy) {
        String source = """
            {"format_version":"1.12.0","minecraft:geometry":[{"description":{
            "identifier":"geometry.groups","texture_width":16,"texture_height":16},
            "bones":[{"name":"b","cubes":[
            {"origin":[0,0,0],"size":[2,2,2],"uv":[0,0]},
            {"origin":[1,1,1],"size":[3,3,3],"uv":[0,0]},
            {"origin":[2,2,2],"size":[1,1,1],"uv":[0,0]}]}]}]}
            """;
        long handle = NativeGeometry.bake(source.getBytes(StandardCharsets.UTF_8), 0);
        require(handle != 0, "group fixture baked");
        var image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < 256; i++) image.setRGB(i % 16, i / 16, i % 5 == 0 ? 0x80FFFFFF : 0xFFFFFFFF);
        try (var pixels = new NativeFaces.Pixels(image)) {
            var cubes = NativeGeometryReader.readSkeleton(handle).topLevelBones.get(0).childCubes;
            var coefficient = MaterialFacing.coefficient(CLIP);
            for (boolean mirror : List.of(false, true)) for (boolean force : List.of(true, false)) {
                int quads = cubes.stream().mapToInt(c -> c.nativeQuadCount).sum();
                var stream = NativeFaces.transformGroup(cubes.get(0), cubes.size(), quads, MODEL, NORMAL, CLIP,
                    coefficient, mirror, pixels, force);
                require(legacy == (stream == null) && NativeFaces.groupsAvailable() != legacy, "group capability");
                int[] actual = new int[legacy ? 0 : stream.count() * NativeFaces.STRIDE];
                for (int i = 0; i < actual.length; i++)
                    actual[i] = Float.floatToRawIntBits(stream.get(i / NativeFaces.STRIDE, i % NativeFaces.STRIDE));
                int cursor = 0;
                for (var cube : cubes) {
                    var one = NativeFaces.transform(cube, MODEL, NORMAL, CLIP, coefficient, mirror, pixels, force);
                    for (int i = 0; i < one.count(); i++) for (int j = 0; j < NativeFaces.STRIDE; j++) {
                        if (!legacy) require(actual[cursor] == Float.floatToRawIntBits(one.get(i, j)), "group component");
                        cursor++;
                    }
                }
                require(cursor > 0 && (legacy || cursor == actual.length), "all single-cube faces preserved");
            }
        } finally {
            NativeGeometry.release(handle);
        }
    }

    private static void previewBlob() throws Exception {
        Path path = Path.of("src/main/resources/assets/ysmu/builtin/misc/4_default_controllers/models/main.json");
        byte[] source = Files.readAllBytes(path);
        long handle = NativeGeometry.bake(source, 0);
        require(handle != 0, "full preview geometry baked");
        try {
            byte[] blob = NativeGeometry.blob(handle);
            GeoModel model = NativeGeometryReader.read(blob);
            require(!model.topLevelBones.isEmpty(), "full preview geometry materialized");
        } finally {
            NativeGeometry.release(handle);
        }
        failedGeometryHandoff(source);
        // Preview conversion produces poly meshes with a component one ULP below 0.5.
        String mesh = """
            {"format_version":"1.12.0","minecraft:geometry":[{"description":{
            "identifier":"geometry.round","texture_width":16,"texture_height":16},
            "bones":[{"name":"b","poly_mesh":{"polys":"quad_list",
            "positions":[0,0,0,1,0,0,1,1,0,0,1,0],"uvs":[0,0,1,0,1,1,0,1],
            "normals":[0.70710677,-0.5,0.49999997]}}]}]}
            """;
        handle = NativeGeometry.bake(mesh.getBytes(StandardCharsets.UTF_8), 0);
        require(handle != 0, "preview mesh baked");
        try {
            GeoModel model = NativeGeometryReader.read(NativeGeometry.blob(handle));
            GeoQuad quad = model.topLevelBones.get(0).childCubes.get(0).quads[0];
            require(quad.normal.getZ() == 0 && quad.normalVector.z == Math.nextDown(0.5f),
                "preview normal preserves precise component and Java rounding");
        } finally {
            NativeGeometry.release(handle);
        }
    }

    private static void failedGeometryHandoff(byte[] source) throws Exception {
        Field field = NativeGeometry.class.getDeclaredField("LIVE_HANDLES");
        field.setAccessible(true);
        Set<?> live = (Set<?>) field.get(null);
        Set<?> before = Set.copyOf(live);
        long[] rejected = {0L};
        AssertionError interrupted = new AssertionError("failure before BuiltGeo handoff");
        // ModelResourceDiagnostics.prepared formats this id inside the constructor, after the native
        // bake and before a preview, worker list or engine cache can own the returned geometry.
        var id = new ResourceLocation("ysmu", "failed_handoff/main") {
            @Override
            public String toString() {
                for (Object value : live) {
                    if (!before.contains(value)) rejected[0] = (Long) value;
                }
                throw interrupted;
            }
        };
        try {
            ClientModelManager.buildPreviewGeometry(id, source);
            throw new AssertionError("failed geometry construction returned a model");
        } catch (AssertionError failure) {
            if (failure != interrupted) throw failure;
        }
        require(rejected[0] != 0L && before.equals(live), "failed JSON bake removed its private handle");
        try {
            NativeFaces.samplesTranslucent(rejected[0], new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB));
            throw new AssertionError("failed JSON bake left native geometry alive");
        } catch (IllegalStateException expected) {
            checks++;
        }
    }

    private static void lifecycle(byte[] bytes) throws Exception {
        RawYsmModel raw=NativeModel.decode(bytes,0);
        NativeModel.Resource resource=raw.mainEntity.mainModel.nativeResource;
        List<RawYsmModel.RawBone> bones=raw.mainEntity.mainModel.bones;
        Map<String,RawYsmModel.RawAnimation> animations=raw.mainEntity.animationFiles.values().iterator().next().animations;
        raw=null; System.gc();
        require(!bones.isEmpty() && !animations.isEmpty(),"detached views retain owner");
        require(bones.get(0)!=null && animations.get(animations.keySet().iterator().next())!=null,"detached lazy projection");
        long handle=resource.bake(true);
        GeoModel model=NativeGeometryReader.readSkeleton(handle);
        model.nativeHandle=handle;
        BoneAdapterCheck.run(model);
        Field cleanup=NativeModel.class.getDeclaredField("cleanup");cleanup.setAccessible(true);
        Cleaner.Cleanable releaser=(Cleaner.Cleanable)cleanup.get(resource.owner());
        releaser.clean();releaser.clean();
        try {resource.faceCount();throw new AssertionError("released owner accepted");}catch(IllegalStateException expected){checks++;}
        List<GeoBone> flat=new ArrayList<>();flatten(model.topLevelBones,flat);
        GeoCube cube=flat.stream().flatMap(b->b.childCubes.stream()).findFirst().orElseThrow();
        require(NativeFaces.transform(cube,MODEL,NORMAL,null,null,false,null,false).count()==cube.nativeQuadCount,"baked geometry survives decoded owner release");
        // ModelRenderTargetCache.java:296-314,504-530. Reproduce the gap between a worker bake
        // and its first alpha sample, before the candidate is present in any engine cache.
        ClientModelManager.beginRemoteCatalog();
        require(model.nativeHandle == handle && NativeGeometry.info(handle).length > 0,
            "catalog replacement preserves the worker's native geometry");
        require(NativeFaces.transform(cube,MODEL,NORMAL,null,null,false,null,false).count()==cube.nativeQuadCount,
            "detached geometry remains drawable across catalog replacement");
        BufferedImage image=new BufferedImage(4,4,BufferedImage.TYPE_INT_ARGB);
        require(NativeFaces.samplesTranslucent(handle,image),"JNI-rooted temporary alpha sampling owner");
        NativeFaces.Pixels pixels=new NativeFaces.Pixels(image);
        NativeFaces.transform(cube,MODEL,NORMAL,CLIP,MaterialFacing.coefficient(CLIP),false,pixels,false);
        pixels.close();pixels.close();
        try {NativeFaces.transform(cube,MODEL,NORMAL,CLIP,MaterialFacing.coefficient(CLIP),false,pixels,false);throw new AssertionError("released texture accepted");}catch(IllegalStateException expected){checks++;}
        ClientModelManager.releaseNativeGeometry(model);
        ClientModelManager.releaseNativeGeometry(model);
        require(model.nativeHandle == 0L, "rejected worker candidate gives up its handle once");
        try {NativeFaces.transform(cube,MODEL,NORMAL,null,null,false,null,false);throw new AssertionError("released geometry accepted");}catch(IllegalStateException expected){checks++;}
    }

    private static void flatten(List<GeoBone> bones,List<GeoBone> result){for(GeoBone b:bones){result.add(b);flatten(b.childBones,result);}}
    private static void near(float a,float b,String path){require(Float.floatToIntBits(a)==Float.floatToIntBits(b) || Math.abs(a-b)<=1e-6f,path+" "+a+" != "+b);}
    private static void equal(Object a,Object b,String path) throws Exception {
        if(a==null || b==null){require(a==b,path+" null mismatch");return;}
        if(a instanceof byte[] bytes){require(b instanceof byte[] && Arrays.equals(bytes,(byte[])b),path+" bytes");return;}
        if(a instanceof ConstantValue value){require(b instanceof ConstantValue && Double.doubleToLongBits(value.get())==Double.doubleToLongBits(((ConstantValue)b).get()),path+" constant");return;}
        if(a instanceof IValue){require(a.getClass()==b.getClass() && a.toString().equals(b.toString()),path+" expression");return;}
        if(a instanceof KeyFrame<?> ka && b instanceof KeyFrame<?> kb){equal(ka.getLength(),kb.getLength(),path+" length");equal(ka.getStartValue(),kb.getStartValue(),path+" start");equal(ka.getEndValue(),kb.getEndValue(),path+" end");equal(ka.easingType,kb.easingType,path+" easing");equal(ka.easingArgs,kb.easingArgs,path+" easingArgs");return;}
        if(a.getClass().isArray()){require(b.getClass().isArray() && Array.getLength(a)==Array.getLength(b),path+" array length");for(int i=0;i<Array.getLength(a);i++)equal(Array.get(a,i),Array.get(b,i),path+"["+i+"]");return;}
        if(a instanceof List<?> list){require(b instanceof List<?> && list.size()==((List<?>)b).size(),path+" list size");for(int i=0;i<list.size();i++)equal(list.get(i),((List<?>)b).get(i),path+"["+i+"]");return;}
        if(a instanceof Map<?,?> map){require(b instanceof Map<?,?> && map.keySet().equals(((Map<?,?>)b).keySet()),path+" map keys "+map.keySet()+" != "+((Map<?,?>)b).keySet());for(Object key:map.keySet())equal(map.get(key),((Map<?,?>)b).get(key),path+"/"+key);return;}
        if(a.getClass().getName().startsWith(RawYsmModel.class.getName()) || a.getClass().getName().startsWith("software.bernie.geckolib3.core.") && !a.getClass().isEnum()){for(Field f:a.getClass().getFields())if(!Modifier.isStatic(f.getModifiers()) && !Modifier.isTransient(f.getModifiers()))equal(f.get(a),f.get(b),path+"."+f.getName());return;}
        require(a.equals(b),path+" "+a+" != "+b);
    }
    private static void require(boolean condition,String label){if(!condition)throw new AssertionError(label);checks++;}
}
