package com.fox.ysmu.mixin;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.fox.ysmu.client.audio.YSMSoundManager;
import com.fox.ysmu.client.gui.debug.DebugOverlay;
import com.fox.ysmu.client.model.AnimationInputCache;
import com.fox.ysmu.model.resource.mxc.PhysicsDebug;

@Mixin(value = Minecraft.class, priority = 900)
public abstract class MixinMinecraft {

    @Inject(method = "shutdownMinecraftApplet", at = @At("HEAD"))
    private void ysmu$closePhysicsRecording(CallbackInfo ci) {
        AnimationInputCache.shutdown();
        YSMSoundManager.shutdownAudioRuntime();
        PhysicsDebug.close();
    }

    /**
     * 搜索模式下按 Esc 只退出搜索，不打开暂停菜单（与 GUI 行为一致）。
     * 原版在 runTick 的键盘循环里直接检查 key==1 并调用 displayInGameMenu，
     * 该检查发生在 InputEvent.KeyInputEvent 之前，事件处理器来不及拦截，
     * 因此在这里取消暂停菜单的打开。
     * <p>
     * {@code DebugOverlay.isSearching()} 只在 overlay 真的打开时可能为 true，
     * 而 overlay 挂在默认关闭的 {@code Config.DEBUG_MOLANG_OVERLAY} 之后，所以默认配置下这个注入是空操作。
     */
    @Inject(method = "displayInGameMenu", at = @At("HEAD"), cancellable = true)
    private void ysmu$blockPauseMenuWhileSearching(CallbackInfo ci) {
        if (DebugOverlay.isSearching()) {
            ci.cancel();
        }
    }
}
