package com.fox.ysmu.client.texture;

import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.IntBuffer;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.annotation.Nullable;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureUtil;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.compat.AngelicaPbrCompat;
import com.fox.ysmu.client.compat.PbrInvalidation;
import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.TextureTrace;
import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.nativebridge.NativeFaces;
import com.fox.ysmu.nativebridge.NativeImages;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.util.ResourceDiagnostics;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.geo.material.BakedFace;
import software.bernie.geckolib3.geo.material.MaterialBake;
import software.bernie.geckolib3.geo.material.MaterialSource;
import software.bernie.geckolib3.geo.render.built.GeoCube;

public class OuterFileTexture extends ResourceTexture implements MaterialSource {

    private final Map<Integer, BufferedImage> componentImages = new LinkedHashMap<>();
    private final Map<Integer, byte[]> componentData = new LinkedHashMap<>();
    private final Map<GeoCube, List<BakedFace>> materialCache = new IdentityHashMap<>();
    private final Map<GeoCube, List<BakedFace>> forcedMaterialCache = new IdentityHashMap<>();
    private BufferedImage materialImage;
    private NativeFaces.Pixels nativeMaterial;

    @Override
    public NativeFaces.Pixels nativeMaterial() {
        if (nativeMaterial == null && materialImage != null && NativeLoader.isAvailable())
            nativeMaterial = new NativeFaces.Pixels(materialImage);
        return nativeMaterial;
    }

    private final TextureGpuAccounting accounting = new TextureGpuAccounting(
        ModelTextureRegistry::onTextureGpuBytesChanged);

    public OuterFileTexture(BufferedImage image, Map<Integer, BufferedImage> components) {
        this(image);
        this.componentImages.putAll(components);
    }

    public OuterFileTexture(byte[] data, Map<Integer, byte[]> components) {
        this(data);
        this.componentData.putAll(components);
    }

    /**
     * Attaches compressed PBR component bytes to a texture built from an already-decoded base image.
     * <p>
     * The image constructor's {@code Map} overload takes <em>decoded</em> components, and a second overload taking
     * compressed ones would erase to the same signature. The loader's "decoded base + compressed components" case
     * therefore attaches them here: that is the path when no PBR host exists, so the component pixels were deliberately
     * not decoded ({@code ClientModelManager#buildModel}), and it is also the path when one component failed to decode.
     * Keeping the map non-empty matters beyond memory accounting: {@link #uploadImage} skips the
     * {@code TEXTURE_TARGET_SIZE} downscale while either component map is non-empty, so a PBR texture is treated the
     * same whether its components arrived decoded or compressed, and {@link #preparePbr} can still decode them if a
     * host asks.
     * <p>
     * Must be called before the texture is registered (the client thread does this inside
     * {@code ClientModelManager.uploadTextures}); the map is not synchronised.
     */
    public void setComponentData(Map<Integer, byte[]> components) {
        if (components != null && !components.isEmpty()) {
            this.componentData.putAll(components);
        }
    }

    public Map<Integer, PbrComponentTexture> preparePbr(IResourceManager manager) throws IOException {
        Map<Integer, PbrComponentTexture> result = new LinkedHashMap<>();
        try {
            for (int role = 1; role <= 2; role++) {
                BufferedImage pixels = componentImages.get(role);
                if (pixels == null && !componentData.containsKey(role)) continue;
                var componentIdentity = new ComponentIdentity(identity, role);
                if (pixels == null) {
                    try {
                        pixels = decode(componentData.get(role));
                        TextureTrace.RELOAD_DECODE.report(trace, componentIdentity);
                    } catch (IOException | RuntimeException | Error failure) {
                        TextureTrace.decodeFailed(trace, componentIdentity, failure);
                        throw failure;
                    }
                }
                if (pixels != null) {
                    PbrComponentTexture component = new PbrComponentTexture(pixels, this, componentIdentity);
                    result.put(role, component);
                    component.loadTexture(manager);
                }
            }
            return result;
        } catch (Exception failure) {
            for (PbrComponentTexture component : result.values()) component.close();
            throw new IOException("Could not prepare PBR components", failure);
        }
    }

    private record ComponentIdentity(Object base, int role) {

        @Override
        public String toString() {
            return base + (role == 1 ? " / normal" : " / specular");
        }
    }

    /** IrisCompat.java:153-165. Reading the existing name avoids a lazy upload or an LRU touch. */
    public void trackPbr(int role, PbrComponentTexture component) {
        component.report(TextureTrace.REGISTERED);
        ResourceDiagnostics.track(
            ResourceDiagnostics.Kind.TEXTURE,
            component,
            (role == 1 ? "pbr normal parent=" : "pbr specular parent=") + glTextureId);
    }

    void componentBytesChanged(long delta) {
        accounting.components(delta);
    }

    @Override
    public boolean materialAvailable() {
        return materialImage != null;
    }

    @Override
    public List<BakedFace> materialFaces(GeoCube cube, boolean forceCulling) {
        Map<GeoCube, List<BakedFace>> cache = forceCulling ? forcedMaterialCache : materialCache;
        // Explicit get/put instead of computeIfAbsent: the mapping function captured the key and the flag, so the
        // lambda was allocated on every call, and this method is called once per cube per frame for a classified
        // model. The render thread is the only caller.
        List<BakedFace> baked = cache.get(cube);
        if (baked == null) {
            baked = MaterialBake.bake(cube.quads, materialImage, forceCulling);
            cache.put(cube, baked);
        }
        return baked;
    }

    @Override
    public void deleteGlTexture() {
        if (nativeMaterial != null) {
            nativeMaterial.close();
            nativeMaterial = null;
        }
        PbrInvalidation.delete(this.glTextureId, AngelicaPbrCompat::invalidate, this::deleteBaseGlTexture);
        this.uploaded = false;
        if (this.gpuBytes != 0) {
            accounting.base(0);
            this.gpuBytes = 0;
        }
    }

    private void deleteBaseGlTexture() {
        super.deleteGlTexture();
    }

    /** 单个贴图负载的字节上限（第一道防线：解码前先拦掉超大/伪装成 PNG 的数据）。 */
    private static final int MAX_DATA_BYTES = 8 * 1024 * 1024;
    /**
     * 单边像素上限（R-07）。1.7.10 的 {@link TextureUtil} 对尺寸没有任何检查：
     * {@code allocateTextureImpl} 直接按 w×h×4 申请 GL_RGBA 显存，
     * {@code uploadTextureImageSubImpl} 还会额外分配 {@code int[4194304 / w * w]} 缓冲。
     */
    private static final int MAX_DIMENSION = 4096;

    /** The payload to decode here, for a texture that could not be decoded earlier; see {@link #decode}. */
    @Nullable
    private final byte[] data;
    /** A payload already decoded, which only has to be uploaded here. */
    @Nullable
    private final BufferedImage image;

    /**
     * The id this texture is registered under, set by {@link ModelTextureRegistry#register} just before the platform
     * registration; {@code null} for a texture that was never handed to that registry.
     * <p>
     * The reference branch's {@code OuterFileTexture} takes this id as a constructor parameter (reference
     * {@code client/texture/OuterFileTexture.java:21}, set at {@code :55-58}) because its loader creates the object
     * with the id already in hand. This port's loader is {@code ClientModelManager.registerTexture(id, image)} - a
     * file this task may not edit - so the id is attached from the registry side instead. Nothing else about the
     * texture depends on it: it exists so a GPU-touch can name the texture it touched, exactly as the reference's
     * {@code ClientModelManager.touchTextureUsed(this.id)} call does (reference {@code :85}).
     * <p>
     * The field doubles as the registry's <b>ownership</b> marker: {@code null} means "no registry owns this texture
     * any more", and the lazy re-upload path belongs to ownership (see {@link #getGlTextureId()} and
     * {@link #forgetGpuAccounting()}). The two meanings coincide because the id is only ever set at registration and
     * only ever cleared when a newer object takes over the same id.
     */
    @Nullable
    private volatile ResourceLocation registryId;

    /**
     * Whether the pixel data is currently on the GPU. Tracked explicitly instead of reading
     * {@code glTextureId != -1}: {@link AbstractTexture#getGlTextureId()} lazily allocates a new GL name on first
     * call, so after {@link #freeGlTexture()} the id would look valid again and a lazy re-upload would be skipped -
     * which renders an incomplete (black) texture. The reference branch keeps the same flag for the same reason
     * (reference {@code client/texture/OuterFileTexture.java:30-39}).
     */
    private volatile boolean uploaded;
    /** VRAM footprint (bytes) of the uploaded copy: post-downscale {@code w * h * 4} for {@code GL_RGBA} level 0. */
    private volatile long gpuBytes;
    /**
     * Set when a lazy re-upload failed; suppresses a per-frame retry of a broken texture (reference {@code :48-53}).
     */
    private volatile boolean failed;
    private volatile long failedAt;
    /** Cooldown before a failed lazy re-upload is attempted again. */
    private static final long FAILED_RETRY_MS = 2000L;

    public OuterFileTexture(byte[] data) {
        this.data = data;
        this.image = null;
    }

    /**
     * A texture whose image was decoded earlier, on the loader thread.
     * <p>
     * This is the port's half of upstream's split: upstream decodes a texture on a worker
     * ({@code PreparedTextureSet.prepare}) and only the GPU upload is asserted onto the render thread
     * ({@code HostTexturePublisher.publish}, which asserts the render thread). Everything below {@code loadTexture} is
     * CPU work - reading the header, checking the limits, decoding - and only the last call touches GL, so decoding
     * where the payload is already being parsed keeps a tick from paying for every texture of the models it installs.
     */
    public OuterFileTexture(BufferedImage image) {
        this.data = null;
        this.image = image;
    }

    @Override
    public void loadTexture(IResourceManager resourceManager) throws IOException {
        // 1. 在上传新纹理前，先删除旧的OpenGL纹理ID（如果存在）
        this.deleteGlTexture();
        this.uploaded = false;

        // 2. 上传。图已经解好的话就只做这一步；只有在这一步之前没解成功（或者走的是同步的 eager 路径）才在这里解码。
        // 解码失败仍然抛 IOException（本仓原行为）：TextureManager.loadTexture 会捕获它、把该 id 指向全局
        // missing texture，于是表现为可见的缺失贴图。不要在这里吞掉异常改用「留空纹理」，那样绑定的是一张
        // 不完整纹理（全黑），比缺失贴图更难诊断。
        BufferedImage bufferedImage = this.image != null ? this.image
            : decodeImage(this.data, TextureTrace.COLD_DECODE);
        uploadImage(bufferedImage);
    }

    /**
     * 绑定/查询 GL 纹理名时的入口，同时也是 LRU 的「使用过」打点处与 VRAM 预算回收后的重上传点。
     *
     * <p>
     * 1.7.10 的 {@code TextureManager.bindTexture} 每次绑定都会调用
     * {@code ((ITextureObject) object).getGlTextureId()}（{@code build/rfg/minecraft-src/java/net/minecraft/client/
     * renderer/texture/TextureManager.java:38-49}），模型的每一条绑定路径（世界/预览 GUI/第一人称手/骨骼贴图
     * 覆盖 IGeoRenderer:193）都经由它，所以这里既是本仓唯一免费拿到的「纹理正在被使用」信号，也是
     * {@link #freeGlTexture()} 之后唯一必须补上重上传的关口——否则 {@code AbstractTexture.getGlTextureId()}
     * 只会懒分配一个新的空 GL 名，模型变纯黑。
     *
     * <p>
     * 参考分支把同一件事做成 `upload()`（deferred upload）并在其中 touch
     * （参考 {@code OuterFileTexture.java:70-85}）；本仓的上传路径是注册期 eager（见 {@link #loadTexture}），
     * 所以打点只放在真正的绑定处，不放在上传处，理由见 {@link ModelTextureRegistry#touch}。
     */
    @Override
    public int getGlTextureId() {
        ModelTextureRegistry.touch(this.registryId);
        // The re-upload belongs to ownership. A texture this registry replaced for the same id is still the platform
        // map's entry for one more call - CustomTextureManager.MinecraftHost.register asks it for its GL name in order
        // to delete the old copy - and re-uploading a texture that is about to be discarded would both waste a decode
        // and re-enter the budget counter for an object nothing can ever free again.
        if (!this.uploaded && this.registryId != null) {
            reupload();
        }
        return super.getGlTextureId();
    }

    /**
     * 把 id 交回给纹理自己，供 {@link #getGlTextureId()} 打点使用；由 {@link ModelTextureRegistry#register} 调用。
     */
    void setRegistryId(ResourceLocation registryId) {
        this.registryId = registryId;
        accounting.own();
    }

    /**
     * 真正的一次上传：降采样（{@link Config#TEXTURE_TARGET_SIZE}，0 = 关闭，关闭时原图直传）→
     * {@code TextureUtil} 上传 → 记账 → 触发 VRAM 预算检查。
     *
     * <p>
     * 这里用 {@code super.getGlTextureId()} 而不是 {@code this.getGlTextureId()}：后者会走
     * {@link #getGlTextureId()} 的重上传分支，形成递归。
     */
    private void uploadImage(BufferedImage source) {
        // PBR upstream uploads original packed component pixels; keep base matching without invented resampling.
        BufferedImage toUpload = componentImages.isEmpty() && componentData.isEmpty() ? downscale(source) : source;
        this.materialImage = toUpload;
        this.materialCache.clear();
        this.forcedMaterialCache.clear();
        boolean blur = false; // 是否使用模糊/线性过滤
        // clamp = true，即 GL_CLAMP / 边缘拉伸，这也是上游所依赖的平台默认：它的纹理经由 1.20 的 TextureManager
        // 上传，采样器默认 CLAMP_TO_EDGE。
        //
        // 为什么必须 clamp：包用"把不想要的面的 uv_size 写 0"来表示"这面没有图案"，上游照样建面
        // （GeoBuilder:186-193 只跳过 uv 数据缺失的面），而这类面的四个 uv 全部相同。法阵
        // ysmGlowdamofazhen3 的 south 面就是 uv=(256,0)/uv_size=(0,0) → 归一化后四个顶点都是 u=1.0。
        // 在 clamp 下 u=1.0 取的是该行最后一个纹素，实测 magic.png (255,0) 是全透明的 A0 → 这个面不可见，
        // 正是上游的表现；在 REPEAT 下 u=1.0 绕回第 0 列，实测 (0,0) 是 A255 的不透明灰 (57,51,67) →
        // 整片 60×60 被铺成一块不透明的灰色方片，盖住法阵并与它 z-fighting 出噪点。
        boolean clamp = true; // 是否使用边缘拉伸
        uploadPixels(toUpload, blur, clamp);
        this.uploaded = true;
        this.failed = false;
        // Only textures this registry owns are accounted for. The budget's own javadoc scopes it to "YSM model
        // textures", and only such a texture can ever be freed by ModelTextureRegistry.enforceVramBudget, so counting
        // anything else would either make the budget unreachable (a footprint nothing can free) or leak: the pack
        // icons (ClientPackRegistry) and author avatars (ClientModelMetadataRegistry) also upload OuterFileTextures,
        // but they are owned by CustomTextureManager directly rather than by ModelTextureRegistry, so this object never
        // gets a registry id and is released through that manager's own delayed release instead. The reference counts
        // every OuterFileTexture because its counter lives in a class that has no notion of "a model texture"; here the
        // registry id supplies that notion for free.
        if (this.registryId == null) {
            return;
        }
        // 上传是按 TextureUtil.allocateTextureImpl 的 GL_RGBA、level 0 分配（无 mipmap：blur=false），
        // 所以帧存就是 w×h×4——与参考分支的算法一致（参考 ClientModelManager.java 的
        // onTextureGpuBytesChanged 由 OuterFileTexture:132-133 以 toUpload 的尺寸喂入）。
        long bytes = (long) toUpload.getWidth() * toUpload.getHeight() * 4L;
        accounting.base(bytes);
        this.gpuBytes = bytes;
        ModelTextureRegistry.enforceVramBudget();
    }

    /** 4 MiB of ints per upload chunk; a 2048x2048 texture uploads in four chunks. */
    private static final int UPLOAD_CHUNK_INTS = 1 << 20;
    /** Direct scratch buffer for {@link #uploadPreparedImage}; lazily created on the uploading (client) thread. */
    private static IntBuffer UPLOAD_BUFFER;

    /**
     * Uploads one decoded texture like 1.7.10's {@code TextureUtil} does, but sources the pixels from the image's
     * raster instead of calling {@code BufferedImage.getRGB}.
     * <p>
     * The generic 1.7.10 upload converts every image with a per-pixel {@code getRGB} (see {@link #decode}'s javadoc);
     * upstream 1.20 hands a {@code NativeImage} straight to GL, so this is the port's equivalent of that split: for
     * {@code TYPE_INT_ARGB} the raster's {@code int[]} is exactly the array {@code getRGB} would produce, and
     * vanilla's own {@code int[]} upload path already feeds such an array as
     * {@code GL_BGRA}/{@code GL_UNSIGNED_INT_8_8_8_8_REV} through a direct {@code IntBuffer}
     * ({@code TextureUtil.uploadTextureSub}). Allocation, filters, wrap mode and the GL call stay the same; only the
     * generic conversion is skipped.
     * <p>
     * Falls back to {@link TextureUtil#uploadTextureImageAllocate} when the fast path does not apply: a non-ARGB
     * image, anaglyph mode (vanilla's {@code int[]} path colour-converts there), or a raster that is not one
     * contiguous {@code int[]} starting at offset 0.
     */
    static void uploadPreparedImage(int glTextureId, BufferedImage image, boolean blur, boolean clamp) {
        if (!supportsDirectArgb(image)) {
            TextureUtil.uploadTextureImageAllocate(glTextureId, image, blur, clamp);
            return;
        }
        int width = image.getWidth();
        int height = image.getHeight();
        TextureUtil.allocateTexture(glTextureId, width, height);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTextureId);
        applyTextureParameters(blur, clamp);
        int[] pixels = ((DataBufferInt) image.getRaster()
            .getDataBuffer()).getData();
        IntBuffer buffer = uploadBuffer();
        int rowsPerChunk = Math.max(1, UPLOAD_CHUNK_INTS / width);
        for (int y = 0; y < height; y += rowsPerChunk) {
            int rows = Math.min(rowsPerChunk, height - y);
            int count = rows * width;
            buffer.clear();
            buffer.put(pixels, y * width, count);
            buffer.position(0)
                .limit(count);
            GL11.glTexSubImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                0,
                y,
                width,
                rows,
                GL12.GL_BGRA,
                GL12.GL_UNSIGNED_INT_8_8_8_8_REV,
                buffer);
        }
    }

    private static IntBuffer uploadBuffer() {
        IntBuffer buffer = UPLOAD_BUFFER;
        if (buffer == null) {
            buffer = GLAllocation.createDirectIntBuffer(UPLOAD_CHUNK_INTS);
            UPLOAD_BUFFER = buffer;
        }
        return buffer;
    }

    private static boolean supportsDirectArgb(BufferedImage image) {
        if (image.getType() != BufferedImage.TYPE_INT_ARGB || Minecraft.getMinecraft().gameSettings.anaglyph) {
            return false;
        }
        if (!(image.getRaster()
            .getDataBuffer() instanceof DataBufferInt buffer)) {
            return false;
        }
        return buffer.getNumBanks() == 1 && buffer.getOffset() == 0
            && buffer.getData().length >= image.getWidth() * image.getHeight();
    }

    /** Vanilla's {@code func_147954_b(blur, false)} + {@code setTextureClamped}, for the direct upload path. */
    private static void applyTextureParameters(boolean blur, boolean clamp) {
        int filter = blur ? GL11.GL_LINEAR : GL11.GL_NEAREST;
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
        int wrap = clamp ? GL11.GL_CLAMP : GL11.GL_REPEAT;
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, wrap);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, wrap);
    }

    /**
     * {@link #freeGlTexture()} 之后的重上传。字节仍在堆里（{@code image} 或 {@code data} 都是 final 字段），
     * 所以这是一次纯 CPU 解码（正常情况下不需要解码，图已解好）+ GPU 上传，不依赖加密客户端缓存的恢复路径。
     */
    private void reupload() {
        long now = System.currentTimeMillis();
        if (this.failed && now - this.failedAt < FAILED_RETRY_MS) {
            return;
        }
        try {
            BufferedImage source = this.image != null ? this.image : decodeImage(this.data, TextureTrace.RELOAD_DECODE);
            if (this.image != null) report(TextureTrace.PIXELS_REUSED);
            if (source != null) {
                uploadImage(source);
                return;
            }
        } catch (Exception failure) {
            // 这里不能抛：调用方是渲染期的绑定路径（含 IGeoRenderer 的骨骼贴图覆盖分支），
            // 抛出去会变成一次渲染失败甚至崩客户端。按参考分支的做法节流重试（参考 :89-92, :136-142）。
            ysmu.LOG.warn("YSM texture {} could not be re-uploaded: {}", this.registryId, failure.toString());
        }
        this.failed = true;
        this.failedAt = now;
    }

    /**
     * 可选地把已解码的贴图按 {@link Config#TEXTURE_TARGET_SIZE} 降采样（0 = 关闭）以限制大模型库的显存占用。
     *
     * <p>
     * 降采样倍率永远是 2 的幂（1/2、1/4……），所以结果落在 [target, 2*target)：target=512 时
     * 1024×1024 → 512×512、768×768 原样、1280×1280 → 640×640。YSM 贴图用 GL_NEAREST 采样，非整数倍率会让
     * 双线性重采样把相邻面的像素糊过面边界（像素画游戏里非常明显）；2 的幂倍率下每个输出像素正好对应
     * 2×2/4×4 的源像素块，nearest 采样下边缘保持干净。绝不放大。
     *
     * <p>
     * 为什么对 UV 是安全的：GeckoLib 按模型自己声明的 texture_width/height 归一化 UV，每个 quad 都用
     * [0,1] 相对坐标采样，等比缩放后这些坐标仍指向同一内容，只是分辨率下降。即使模型声明的尺寸与 PNG 实际
     * 尺寸不一致也成立——我们只改分辨率，不改映射。
     *
     * <p>
     * 用精确的 box 平均（每个输出纹素 = 其 divisor×divisor 源块的均值）而不是 Graphics2D 双线性缩放：
     * {@code drawImage} 的 BILINEAR 是像素中心采样，会引入半个纹素的偏移，降采样后的纹素栅格不再与源对齐，
     * GL_NEAREST 采样就会落到邻居像素上，表现为「许多小 UV 面的模型上随机出现白色/偏色斑块」。box 平均让
     * 每个输出纹素严格对齐其源块，nearest 采样 1:1 正确。
     *
     * <p>
     * 算法逐行取自参考分支 {@code client/texture/OuterFileTexture.java:175-251}，并逐条读过错：
     * divisor 循环退出时 {@code maxDim/divisor ∈ [target, 2*target)}（上一轮 ≥ 2*target，本轮 < 2*target，
     * 且整数除法下界是 target）；{@code divisor} 每轮翻倍必然终止，不会死循环；
     * {@code totalCount ≥ 1} 且 {@code opaqueCount == 0} 有分支保护，没有除零。
     *
     * <p>
     * 包内可见而不是 private：这是纯 {@link BufferedImage} 进出的降采样（没有 GL、没有平台对象），
     * 是按 {@link Config#TEXTURE_TARGET_SIZE} 决定"上多少显存"的唯一一处决策，也是唯一能在单测里
     * 逐像素验证的部分（见 {@code OuterFileTextureDownscaleTest}）。放宽可见性不改行为。
     */
    BufferedImage downscale(BufferedImage src) {
        int target = Config.TEXTURE_TARGET_SIZE;
        if (target <= 0) {
            return src;
        }
        int w = src.getWidth();
        int h = src.getHeight();
        int maxDim = Math.max(w, h);
        if (maxDim <= target) {
            return src;
        }
        int divisor = 1;
        while (maxDim / divisor >= 2 * target) {
            divisor <<= 1;
        }
        int newW = Math.max(1, w / divisor);
        int newH = Math.max(1, h / divisor);
        if (newW == w && newH == h) {
            return src;
        }
        BufferedImage scaled = new BufferedImage(newW, newH, BufferedImage.TYPE_INT_ARGB);
        // 精确 box 平均：out[ox,oy] = src[ox*div..(ox+1)*div-1, oy*div..(oy+1)*div-1] 的均值。
        // 用 long/int 累加避免精度漂移，并处理右/下边缘不满一个 divisor 块的源块（w 或 h 不是 divisor 的整数倍）。
        //
        // 全透明像素带着垃圾 RGB（blockbench 贴图通常是 (0,0,0,0)）；把它们朴素地平均进去会让边缘纹素既半透明
        // 又发黑发浑，在小 UV 面多的模型上表现为白色/偏色斑块。所以 RGB 只对不透明源像素求平均，alpha 则取
        // 不透明覆盖率——边缘纹素颜色正确，只是按覆盖率淡出。
        int[] srcPixels = src.getRGB(0, 0, w, h, null, 0, w);
        int[] outPixels = new int[newW * newH];
        for (int oy = 0; oy < newH; oy++) {
            int y0 = oy * divisor;
            int y1 = Math.min(y0 + divisor, h);
            for (int ox = 0; ox < newW; ox++) {
                int x0 = ox * divisor;
                int x1 = Math.min(x0 + divisor, w);
                long r = 0;
                long g = 0;
                long b = 0;
                long a = 0;
                int opaqueCount = 0;
                int totalCount = 0;
                for (int y = y0; y < y1; y++) {
                    int rowBase = y * w;
                    for (int x = x0; x < x1; x++) {
                        int argb = srcPixels[rowBase + x];
                        int alpha = (argb >>> 24) & 0xFF;
                        a += alpha;
                        if (alpha > 0) {
                            r += (argb >>> 16) & 0xFF;
                            g += (argb >>> 8) & 0xFF;
                            b += argb & 0xFF;
                            opaqueCount++;
                        }
                        totalCount++;
                    }
                }
                int outA = (int) (a / totalCount);
                int outR;
                int outG;
                int outB;
                if (opaqueCount > 0) {
                    outR = (int) (r / opaqueCount);
                    outG = (int) (g / opaqueCount);
                    outB = (int) (b / opaqueCount);
                } else {
                    outR = outG = outB = 0;
                }
                outPixels[oy * newW + ox] = (outA << 24) | (outR << 16) | (outG << 8) | outB;
            }
        }
        scaled.setRGB(0, 0, newW, newH, outPixels, 0, newW);
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_PARSE) {
            ysmu.LOG.info(
                "[YSMU-TEX] upload({}): downscaled {}x{} -> {}x{} (target {}, divisor {})",
                this.registryId,
                w,
                h,
                newW,
                newH,
                target,
                divisor);
        }
        return scaled;
    }

    /**
     * 释放 GPU 拷贝，保留本对象与堆内字节：注册仍然存活、平台贴图表项仍在，所以下次绑定会由
     * {@link #getGlTextureId()} 直接重上传，既不会白模，也不需要重解密（参考 {@code :253-261}）。
     */
    public void freeGlTexture() {
        this.deleteGlTexture();
        this.uploaded = false;
        // deleteGlTexture invalidates host components and clears the base accounting exactly once.
    }

    /** Whether the pixel data is currently on the GPU. */
    public boolean isUploaded() {
        return this.uploaded;
    }

    /**
     * Drops this texture's contribution to the VRAM counter and its registry ownership, for an object
     * {@link ModelTextureRegistry#register} replaced with a fresh one for the same id.
     *
     * <p>
     * {@code uploaded} deliberately stays as it is: the replaced object is still the platform map's entry until
     * the re-registration replaces it, and {@code CustomTextureManager.MinecraftHost.register} asks that entry for
     * its GL name in order to delete it. Clearing {@link #registryId} is what stops that read from re-uploading a
     * texture that is about to be thrown away (see {@link #getGlTextureId()}). The GL name itself is deleted by that
     * same platform call, not by this method.
     */
    void forgetGpuAccounting() {
        this.registryId = null;
        accounting.forget();
    }

    /** VRAM footprint (bytes) of the uploaded copy; 0 while it is not uploaded. */
    public long getGpuBytes() {
        return accounting.total();
    }

    /** PreparedTextureSet.java:102-111. Keep the CPU decode on the existing model worker. */
    public static BufferedImage decodePrepared(ResourceLocation model, String name, int component, byte[] data)
        throws IOException {
        var trace = ResourceTrace.client();
        try {
            var pixels = decode(data);
            if (trace.enabled(TraceCategory.RESOURCE))
                TextureTrace.COLD_DECODE.report(trace, preparedIdentity(model, name, component));
            return pixels;
        } catch (IOException | RuntimeException | Error failure) {
            if (trace.enabled(TraceCategory.RESOURCE))
                TextureTrace.decodeFailed(trace, preparedIdentity(model, name, component), failure);
            throw failure;
        }
    }

    private static Object preparedIdentity(ResourceLocation model, String name, int component) {
        String base = model + " / " + name;
        return component == 0 ? base : new ComponentIdentity(base, component);
    }

    /**
     * 预检并解码贴图。纯 CPU，没有 GL 调用，所以可以在 loader 线程上做（见 {@link #OuterFileTexture(BufferedImage)}）。
     * <p>
     * PNG 先走 Rust image 模块（{@link NativeImages#decodePng}）：它已完成与 {@code ImageIO.read} +
     * {@link #toIntArgb} 相同的归一化，并直接给出本类上传器要的 {@code TYPE_INT_ARGB} 像素数组（见
     * {@link #decodeNative}）。native 拒绝的输入（非 PNG、数据损坏、超限，或库不可用）原样落回下面的
     * ImageIO 路径，日志与异常都由那条路径给出，行为与 native 层引入前一致。
     * <p>
     * 违规时抛 {@link IOException}：
     * {@code TextureManager.loadTexture} 会捕获它、记录 "Failed to load texture" 并改用全局 missing
     * texture，因此表现为可见的缺失贴图，而不是 OOM / 客户端崩溃——调用方
     * {@code ClientModelManager.registerTexture} 只捕获 {@code Exception}，而 {@code OutOfMemoryError}
     * 是 {@code Error}，捕获不到。
     */
    public static BufferedImage decode(@Nullable byte[] data) throws IOException {
        if (data == null || data.length == 0) {
            throw new IOException("empty YSM texture data");
        }
        if (data.length > MAX_DATA_BYTES) {
            ysmu.LOG.warn("YSM texture rejected: {} bytes exceeds the {} byte limit", data.length, MAX_DATA_BYTES);
            throw new IOException("YSM texture data too large (" + data.length + " bytes)");
        }

        BufferedImage decodedPng = decodeNative(data);
        if (decodedPng != null) {
            return decodedPng;
        }

        try (ImageInputStream imageInput = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            if (imageInput == null) {
                throw new IOException("cannot create an image input stream for YSM texture data");
            }

            Iterator<ImageReader> readers = ImageIO.getImageReaders(imageInput);
            if (!readers.hasNext()) {
                ysmu.LOG.warn("YSM texture rejected: no image reader accepts the {} byte payload", data.length);
                throw new IOException("no image reader for YSM texture data");
            }

            ImageReader reader = readers.next();
            try {
                // 只读 header，不做完整解码
                reader.setInput(imageInput, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
                    ysmu.LOG.warn(
                        "YSM texture rejected: {}x{} exceeds the {} pixel per-axis limit",
                        width,
                        height,
                        MAX_DIMENSION);
                    throw new IOException("YSM texture is too large (" + width + "x" + height + ")");
                }

                BufferedImage decoded = reader.read(0);
                if (decoded == null) {
                    throw new IOException("image reader returned no image for YSM texture data");
                }
                return toIntArgb(decoded);
            } finally {
                reader.dispose();
            }
        }
    }

    /**
     * 用 Rust image 模块把 PNG 解成上传器要的 {@link BufferedImage#TYPE_INT_ARGB}；不可用时返回 {@code null}
     * 让调用方继续走 ImageIO。
     * <p>
     * 解码结果与 {@code ImageIO.read} + {@link #toIntArgb} 逐像素一致（M2 parity harness 在内置贴图语料上
     * 验证过全部 colour type / bit depth），所以这里只剩一次数组拷贝：不逐像素 {@code setRGB}，上传器的
     * {@code DataBufferInt} 直传路径（{@link #supportsDirectArgb}）照常命中。
     * <p>
     * native 返回 {@code null} 不是错误：调用方走 ImageIO 路径，由它照旧报告损坏贴图。超限尺寸同样在这里
     * 静默拒绝，理由相同——"too large" 的日志与 {@link IOException} 属于 ImageIO 路径，行为不变。
     */
    @Nullable
    private static BufferedImage decodeNative(byte[] data) {
        int[] decoded = NativeImages.decodePng(data);
        if (decoded == null || decoded.length < 3) {
            return null;
        }
        int width = decoded[0];
        int height = decoded[1];
        if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
            return null;
        }
        if (decoded.length != 2 + width * height) {
            return null;
        }
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        if (image.getRaster()
            .getDataBuffer() instanceof DataBufferInt buffer && buffer.getNumBanks() == 1
            && buffer.getOffset() == 0) {
            System.arraycopy(decoded, 2, buffer.getData(), 0, width * height);
        } else {
            image.setRGB(0, 0, width, height, decoded, 2, width);
        }
        return image;
    }

    /**
     * Normalises a decoded texture to {@link BufferedImage#TYPE_INT_ARGB}.
     *
     * <p>
     * <b>Why this is not cosmetic.</b> 1.7.10's generic upload
     * ({@code TextureUtil.uploadTextureImageSubImpl:236-253}) converts the image with
     * {@code BufferedImage.getRGB(...)}. Every non-direct-colour-model image - and an RGBA PNG decodes as
     * {@code TYPE_4BYTE_ABGR}, a {@code ComponentColorModel} - pays a per-pixel {@code ColorModel.getRGB}
     * conversion there. A spark profile of the model-selection screen measured that conversion at ~5.3 s (about 38 %
     * of the whole profile) while it uploaded textures on the first view of each model. {@code TYPE_INT_ARGB} is a
     * {@code DirectColorModel} whose bulk {@code getRGB} is the cheap sample-model path, so converting once here
     * removes the per-pixel work from the client thread's upload.
     *
     * <p>
     * The conversion happens on the loader thread: {@code ClientModelManager#buildModel} already decodes texture
     * images off the render thread and only uploads them when the model publishes (upstream's
     * "worker prepares the images, render thread publishes them" split, see the constructor javadoc). Drawing the
     * source into an ARGB canvas keeps the conversion loop inside the JDK's blit instead of a per-pixel Java call;
     * {@link AlphaComposite#Src} (not the default SrcOver) is required for it to be exact - SrcOver blends the source
     * over the transparent canvas through premultiplied alpha and drifts a semi-transparent pixel's colour channels by
     * up to one unit ({@code 0x80112233} came back as {@code 0x80122234}), while Src copies it verbatim.
     * Images that are already {@code TYPE_INT_ARGB} (the binary {@code .ysm} channel builds exactly that type, see
     * {@code RawYsmModelAdapter:569} and {@code YSMBinaryDeserializer:609}) are returned unchanged.
     */
    private static BufferedImage toIntArgb(BufferedImage source) {
        if (source.getType() == BufferedImage.TYPE_INT_ARGB) {
            return source;
        }
        BufferedImage converted = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = converted.createGraphics();
        try {
            graphics.setComposite(AlphaComposite.Src);
            graphics.drawImage(source, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return converted;
    }
}
