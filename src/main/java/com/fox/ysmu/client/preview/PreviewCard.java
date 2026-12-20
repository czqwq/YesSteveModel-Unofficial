package com.fox.ysmu.client.preview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.ResourceLocation;

import org.lwjgl.opengl.GL11;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ModelTargetRetention;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.network.message.PreviewPacket.Assembly;
import com.fox.ysmu.network.message.PreviewPacket.Frame;
import com.fox.ysmu.network.message.PreviewPacket.Kind;
import com.fox.ysmu.network.message.PreviewPacket.Status;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;

/** CatalogModelCardState.java:76-99 and ClientDemandCoordinator.java:418-427. One card owns its texture. */
public final class PreviewCard implements AutoCloseable {

    private static final long HOVER_MILLIS = 300; // ContinuousDemand.java:8

    private enum State {
        NEW,
        CACHE,
        FETCH,
        RENDER,
        DECODE,
        IMAGE,
        ABSENT,
        FAILED
    }

    private final ModelTargetRetention.Binding binding = new ModelTargetRetention.Binding();
    private State state = State.NEW;
    private volatile PreviewKey key;
    private boolean remote;
    private boolean administrator;
    private long id;
    private long hover = -1;
    private long touched;
    private DynamicTexture texture;
    private Assembly assembly;
    private CompletableFuture<BufferedImage> result;

    public boolean usePreview(ResourceLocation model, boolean hovered) {
        if (Config.MODEL_SCREEN_EAGER_LOADING) {
            if (key != null) close();
            binding.bind(model);
            return false;
        }
        String identity = ClientModelManager.previewContentKey(model);
        boolean fromConnection = ClientModelManager.isModelRegisteredByConnection(model);
        if (key == null || !key.signature()
            .equals(identity) || remote != fromConnection) {
            close();
            if (identity == null) {
                binding.bind(model);
                return false;
            }
            try {
                key = new PreviewKey(model.getResourcePath(), identity);
            } catch (IllegalArgumentException noBakedIdentity) {
                binding.bind(model);
                return false;
            }
            remote = fromConnection;
            ClientPreviews.INSTANCE.register(this);
        }
        long now = Minecraft.getSystemTime();
        if (!hovered) hover = -1;
        else if (hover < 0) hover = now;
        if (hover < 0 || now - hover < HOVER_MILLIS) {
            if (state != State.RENDER) binding.close();
            return true;
        }
        binding.bind(model);
        ClientModelManager.ensureGeometry(model);
        return !ClientModelManager.isModelPublished(model);
    }

    boolean pending() {
        return key != null && state != State.IMAGE && state != State.ABSENT && state != State.FAILED;
    }

    boolean waiting() {
        return state == State.FETCH;
    }

    long id() {
        return id;
    }

    void repaired(PreviewKey available) {
        if (available.equals(key) && (state == State.ABSENT || state == State.FAILED)) state = State.NEW;
    }

    void receive(Frame frame) {
        if (state != State.FETCH) return;
        touched = System.nanoTime();
        if (frame.kind() == Kind.ABSENT) {
            state = State.ABSENT;
            administrator = frame.status() == Status.OK;
        } else if (frame.kind() == Kind.IMAGE) {
            if (assembly == null) assembly = new Assembly(frame.total());
            if (!assembly.accept(frame)) {
                state = State.FAILED;
                assembly = null;
                ClientPreviews.INSTANCE.send(new Frame(Kind.CANCEL, id));
                return;
            }
            byte[] data = assembly.completed();
            if (data != null) {
                assembly = null;
                decode(key, data, null);
            }
        } else if (frame.kind() == Kind.RESULT) {
            assembly = null;
            state = State.FAILED;
        }
    }

    // ClientPreviewGenerator.java:259-306,321-353,393-402. Keep the decoded image when only caching fails.
    private void decode(PreviewKey target, byte[] data, BufferedImage generated) {
        state = State.DECODE;
        result = CompletableFuture.supplyAsync(() -> {
            BufferedImage pixels;
            try {
                pixels = generated == null ? PreviewStore.decode(data) : generated;
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
            try (var staged = PreviewStore.client()
                .stage(target, data == null ? PreviewStore.encode(pixels) : data)) {
                staged.commit(() -> target.equals(key));
            } catch (IOException | RuntimeException failure) {
                ysmu.LOG.warn("Cannot cache preview for {}", target.model(), failure);
            }
            return pixels;
        }, ThreadTools.THREAD_POOL);
    }

    void tick() {
        try {
            if (state == State.NEW) {
                touched = System.nanoTime();
                var target = key;
                boolean local = !remote;
                result = CompletableFuture.supplyAsync(() -> {
                    try {
                        byte[] bytes = local ? PreviewStore.server()
                            .read(target) : null;
                        if (bytes == null) bytes = PreviewStore.client()
                            .read(target);
                        return bytes == null ? null : PreviewStore.decode(bytes);
                    } catch (IOException | RuntimeException invalidCache) {
                        return null;
                    }
                }, ThreadTools.THREAD_POOL);
                state = State.CACHE;
                return;
            }
            if (ClientPreviews.expired(touched)) {
                if (waiting()) ClientPreviews.INSTANCE.send(new Frame(Kind.CANCEL, id));
                throw new IOException("Preview timed out");
            }
            if (state == State.RENDER) {
                binding.bind(new ResourceLocation(ysmu.MODID, key.model()));
                var pixels = PreviewRenderHost.poll(key);
                if (pixels != null) decode(key, null, pixels);
                return;
            }
            if (result == null || !result.isDone()) return;
            BufferedImage image = result.join();
            result = null;
            if (image != null) {
                texture = new DynamicTexture(image);
                image.flush();
                state = State.IMAGE;
            } else if (remote) {
                state = State.FETCH;
                id = ClientPreviews.INSTANCE.nextId();
                ClientPreviews.INSTANCE.send(new Frame(Kind.REQUEST, id, key, Status.OK));
            } else {
                state = State.RENDER;
            }
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.warn("Could not display preview for {}", key.model(), failure);
            assembly = null;
            result = null;
            state = State.FAILED;
        }
    }

    public void draw(Minecraft mc, int x, int y, int width, int height) {
        if (texture == null) {
            String text = state == State.FAILED ? "!"
                : state == State.ABSENT ? "?" : ".".repeat((int) (Minecraft.getSystemTime() / 250L % 4));
            mc.fontRenderer.drawStringWithShadow(
                text,
                x + (width - mc.fontRenderer.getStringWidth(text)) / 2,
                y + (height - 20) / 2,
                state == State.FAILED ? 0xFFFF5555 : 0xFFAAAAAA);
            return;
        }
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_CURRENT_BIT | GL11.GL_TEXTURE_BIT);
        try {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glEnable(GL11.GL_TEXTURE_2D);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColor4f(1, 1, 1, 1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture.getGlTextureId());
            var tess = Tessellator.instance;
            tess.startDrawingQuads();
            tess.addVertexWithUV(x, y + height, 0, 0, 1);
            tess.addVertexWithUV(x + width, y + height, 0, 1, 1);
            tess.addVertexWithUV(x + width, y, 0, 1, 0);
            tess.addVertexWithUV(x, y, 0, 0, 0);
            tess.draw();
        } finally {
            GL11.glPopAttrib();
        }
    }

    public void tooltip(List<IChatComponent> lines) {
        if (state != State.ABSENT) return;
        // CatalogModelTooltipFormatter.java:111-118
        hint(lines, "preview_absent", EnumChatFormatting.GRAY);
        if (administrator) {
            hint(lines, "preview_repair_command", EnumChatFormatting.YELLOW);
            hint(lines, "preview_repair_export", EnumChatFormatting.YELLOW);
        } else {
            hint(lines, "preview_contact_admin", EnumChatFormatting.YELLOW);
        }
    }

    private static void hint(List<IChatComponent> lines, String key, EnumChatFormatting color) {
        var component = new ChatComponentTranslation("gui.yes_steve_model.catalog.tooltip." + key);
        component.getChatStyle()
            .setColor(color);
        lines.add(component);
    }

    @Override
    public void close() {
        binding.close();
        if (key != null) ClientPreviews.INSTANCE.remove(this);
        if (texture != null) texture.deleteGlTexture();
        if (result != null) result.cancel(false);
        texture = null;
        result = null;
        key = null;
        assembly = null;
        hover = -1;
        state = State.NEW;
    }
}
